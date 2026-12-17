/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 * http://www.apache.org/licenses/LICENSE-2.0                   *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 ****************************************************************/

package org.apache.james.jmap.method

import org.apache.james.jmap.core.SetError.SetErrorDescription
import org.apache.james.jmap.core.{ClientId, IdOrCreationReference, ServerId, SetError}
import org.apache.james.jmap.routes.ProcessingContext
import reactor.core.scala.publisher.{SFlux, SMono}

/**
 * Resolves the `update` keys and `destroy` entries of a `/set` call against a processing context.
 *
 * RFC 8620 §5.3 processes creates before updates and destroys: a method passes the context recorded after its
 * creates, so that a `#creationId` target reaches the object created by the same call, or the previous mapping when
 * that creation failed.
 *
 *  - A resolved target is reported under its resolved server id.
 *  - A target that cannot be resolved is reported under its original key with an [[UnresolvedReferenceException]].
 *  - Destroy entries resolving to the same server id are reported once.
 *  - Update keys resolving to the same server id are reported once, as a conflict.
 */
object SetTargetResolver {
  case class TargetResolution[+K, +A](errorKey: K, resolution: Either[Throwable, A])

  case class UnresolvedReferenceException(objectName: String, reference: String, reason: String)
    extends IllegalArgumentException(s"Unable to resolve $objectName reference '$reference': $reason") {
    /** The `invalidArguments` error reported for this target. The key it is reported under is chosen by the caller. */
    def asSetError: SetError = SetError.invalidArguments(SetErrorDescription(getMessage))
  }

  case class ConflictingUpdateTargetsException(message: String) extends IllegalArgumentException(message)

  /**
   * How a method's target keys map to and from their raw string.
   *
   * @param objectName   the object type named in error messages, e.g. `mailbox`
   * @param raw          the key as sent by the client: a server id or `#creationId`
   * @param fromServerId the key reporting a target resolved to this server id
   */
  case class TargetKeys[K](objectName: String, raw: K => String, fromServerId: ServerId => K)

  def updates[K, P](targets: Seq[(K, P)], keys: TargetKeys[K], context: ProcessingContext): Seq[TargetResolution[K, (ServerId, P)]] = {
    val resolutions = targets.map { case (target, patch) => (target, resolve(target, keys, context), patch) }
    val unresolved = resolutions.collect {
      case (target, Left(error), _) => TargetResolution(target, Left(error))
    }
    val updatesByServerId = resolutions.collect {
      case (target, Right(serverId), patch) => serverId -> (target, patch)
    }.groupMap(_._1)(_._2)

    val resolved = updatesByServerId.toSeq.map { case (serverId, updates) =>
      val result = if (updates.size > 1) {
        Left(conflictError(keys, updates.map(update => keys.raw(update._1))))
      } else {
        Right(serverId -> updates.head._2)
      }
      TargetResolution(keys.fromServerId(serverId), result)
    }
    unresolved ++ resolved
  }

  def destroys[K](targets: Seq[K], keys: TargetKeys[K], context: ProcessingContext): Seq[TargetResolution[K, ServerId]] =
    targets.distinct.map { target =>
      resolve(target, keys, context) match {
        case Left(error) => Left(target -> error)
        case Right(serverId) => Right(serverId)
      }
    }.distinct.map {
      case Left((target, error)) => TargetResolution(target, Left(error))
      case Right(serverId) => TargetResolution(keys.fromServerId(serverId), Right(serverId))
    }

  /**
   * Resolves `targets` with [[destroys]], then destroys each resolved server id once.
   *
   * `destroy` is not called for a target that cannot be resolved, and is called once for targets resolving to the same
   * server id. It receives the key the result is reported under: the server id key for a resolved target. `failure`
   * receives the original key of a target that cannot be resolved, or the server id key with an error signalled by
   * the publisher `destroy` returns. An exception thrown while calling `destroy` is not recovered.
   */
  def destroyEach[K, R](targets: Seq[K], keys: TargetKeys[K], context: ProcessingContext, maxConcurrency: Int)
                       (destroy: K => SMono[R], failure: (K, Throwable) => R): SMono[Seq[R]] =
    SFlux.fromIterable(destroys(targets, keys, context))
      .flatMap(target => target.resolution.fold(SMono.error[R], _ => destroy(target.errorKey))
        .onErrorRecover(e => failure(target.errorKey, e)),
        maxConcurrency = maxConcurrency)
      .collectSeq()

  /**
   * Rejects update keys that already resolve to the same server id before the creates run.
   *
   * A key referencing a creation id of `localCreationIds` is skipped: a successful create may still replace its mapping.
   */
  def conflictingUpdateTargets[K](targets: Seq[K], localCreationIds: Set[ClientId], keys: TargetKeys[K],
                                  context: ProcessingContext): Either[IllegalArgumentException, Unit] = {
    val knownTargets = targets.flatMap { target =>
      IdOrCreationReference.validate(keys.raw(target)).toOption.flatMap { reference =>
        val mayBeReplaced = reference.creationId.exists(localCreationIds.contains)
        if (mayBeReplaced) {
          None
        } else {
          context.resolveId(reference).toOption.map(_ -> keys.raw(target))
        }
      }
    }
    val conflictingTargets = knownTargets.groupMap(_._1)(_._2).values.filter(_.size > 1)
    conflictingTargets.minByOption(_.min).map(conflictError(keys, _)).toLeft(())
  }

  private def resolve[K](target: K, keys: TargetKeys[K], context: ProcessingContext): Either[UnresolvedReferenceException, ServerId] = {
    val reference = keys.raw(target)
    IdOrCreationReference.validate(reference).flatMap(context.resolveId)
      .left.map(error => UnresolvedReferenceException(keys.objectName, reference, error.getMessage))
  }

  private def conflictError(keys: TargetKeys[_], originals: Seq[String]): ConflictingUpdateTargetsException = {
    val sampleKeys = originals.sorted.take(2).map(key => s"'$key'").mkString(", ")
    val remainingKeyCount = originals.size - 2
    val additionalKeys = if (remainingKeyCount > 0) s" (and $remainingKeyCount more)" else ""
    ConflictingUpdateTargetsException(s"Multiple update keys resolve to the same ${keys.objectName}: $sampleKeys$additionalKeys")
  }
}
