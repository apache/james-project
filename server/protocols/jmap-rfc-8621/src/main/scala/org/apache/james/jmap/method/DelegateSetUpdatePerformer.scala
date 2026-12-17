/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 *  http://www.apache.org/licenses/LICENSE-2.0                  *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 ****************************************************************/

package org.apache.james.jmap.method

import com.google.common.collect.ImmutableMap
import jakarta.inject.Inject
import org.apache.james.core.Username
import org.apache.james.jmap.core.SetError.SetErrorDescription
import org.apache.james.jmap.core.{ClientId, Id, ServerId, SetError}
import org.apache.james.jmap.delegation.{DelegateSetParseException, DelegateSetRequest, DelegateUpdateRequest, DelegationId, DelegationUpdate, UnparsedDelegateId}
import org.apache.james.jmap.json.DelegationSerializer
import org.apache.james.jmap.method.DelegateSetUpdatePerformer.{DelegateUpdateFailure, DelegateUpdateResult, DelegateUpdateResults, DelegateUpdateSuccess}
import org.apache.james.jmap.method.SetTargetResolver.{ConflictingUpdateTargetsException, UnresolvedReferenceException}
import org.apache.james.jmap.routes.ProcessingContext
import org.apache.james.mailbox.{CrossDomainAccess, DelegatedSendAs, MailboxSession}
import org.apache.james.user.api.DelegationStore
import org.apache.james.util.{AuditTrail, ReactorUtils}
import org.slf4j.LoggerFactory
import play.api.libs.json.JsObject
import reactor.core.scala.publisher.{SFlux, SMono}

object DelegateSetUpdatePerformer {
  private val LOGGER = LoggerFactory.getLogger(classOf[DelegateSetUpdatePerformer])

  sealed trait DelegateUpdateResult

  case class DelegateUpdateSuccess(unparsedDelegateId: UnparsedDelegateId) extends DelegateUpdateResult

  case class DelegateUpdateFailure(unparsedDelegateId: UnparsedDelegateId, exception: Throwable) extends DelegateUpdateResult {
    def asSetError: SetError = exception match {
      case e: DelegateSetParseException =>
        LOGGER.info("Error parsing a delegation update", e)
        e.setError
      case e: DelegateNotFoundException =>
        LOGGER.info("Failed to update an unknown delegation", e)
        SetError.notFound(SetErrorDescription(e.getMessage))
      case e: CrossDomainDelegationException =>
        LOGGER.info("Failed to update a delegation to a user of another domain", e)
        SetError.invalidArguments(SetErrorDescription(e.getMessage))
      case e: UnresolvedReferenceException =>
        LOGGER.info("Delegate/set update failed: {}", e.getMessage)
        e.asSetError
      case e: ConflictingUpdateTargetsException =>
        LOGGER.info("Delegate/set update failed: {}", e.getMessage)
        SetError.invalidArguments(SetErrorDescription(e.getMessage))
      case e: IllegalArgumentException =>
        LOGGER.info("Illegal arguments while updating a delegation", e)
        SetError.invalidArguments(SetErrorDescription(s"${unparsedDelegateId.id} is not a DelegationId: ${e.getMessage}"))
      case _ =>
        LOGGER.error("Failed to update a delegation", exception)
        SetError.serverFail(SetErrorDescription(exception.getMessage))
    }
  }

  case class DelegateUpdateResults(results: Seq[DelegateUpdateResult]) {
    def updated: Map[UnparsedDelegateId, JsObject] =
      results.flatMap {
        case success: DelegateUpdateSuccess => Some(success.unparsedDelegateId -> JsObject.empty)
        case _ => None
      }.toMap

    def notUpdated: Map[UnparsedDelegateId, SetError] =
      results.flatMap {
        case failure: DelegateUpdateFailure => Some(failure.unparsedDelegateId -> failure.asSetError)
        case _ => None
      }.toMap
  }

  case class DelegateNotFoundException(id: UnparsedDelegateId) extends RuntimeException(s"${id.id} is not a delegation of this account")
  case class CrossDomainDelegationException() extends RuntimeException("Cannot update the delegation of an account to a user of another domain")
}

class DelegateSetUpdatePerformer @Inject()(delegationStore: DelegationStore, delegatedSendAs: DelegatedSendAs) {
  import DelegateSetUpdatePerformer.{CrossDomainDelegationException, DelegateNotFoundException}

  def update(request: DelegateSetRequest, mailboxSession: MailboxSession, processingContext: ProcessingContext): SMono[DelegateUpdateResults] =
    SFlux.fromIterable(SetTargetResolver.updates(request.update.getOrElse(Map()).toSeq, DelegateTargets.keys, processingContext))
      .concatMap { target =>
        val unparsedId = target.errorKey
        target.resolution.flatMap { case (_, json) => parseUpdate(json) }
          .fold(e => SMono.just[DelegateUpdateResult](DelegateUpdateFailure(unparsedId, e)),
            updateRequest => update(unparsedId, updateRequest, mailboxSession.getUser)
              .onErrorResume(e => SMono.just[DelegateUpdateResult](DelegateUpdateFailure(unparsedId, e))))
      }
      .collectSeq()
      .map(DelegateUpdateResults)

  private def parseUpdate(jsObject: JsObject): Either[Exception, DelegateUpdateRequest] = for {
    validJsObject <- DelegationUpdate.validateProperties(jsObject)
    parsedRequest <- DelegationSerializer.deserializeDelegateUpdateRequest(validJsObject).asEither
      .left.map(errors => DelegateSetParseException.from(errors))
  } yield parsedRequest

  private def update(unparsedId: UnparsedDelegateId, request: DelegateUpdateRequest, baseUser: Username): SMono[DelegateUpdateResult] =
    unparsedId.parse
      .fold(e => SMono.error(e),
        id => SFlux(delegationStore.authorizedUsers(baseUser))
          .filter(authorizedUser => DelegationId.from(baseUser, authorizedUser).equals(id))
          .next()
          .switchIfEmpty(SMono.error(DelegateNotFoundException(unparsedId)))
          .filter(authorizedUser => CrossDomainAccess.isAllowed(baseUser, authorizedUser))
          .switchIfEmpty(SMono.error(CrossDomainDelegationException()))
          .flatMap(authorizedUser => request.sendAs match {
            case None => SMono.empty[Void]
            case Some(sendAs) => SMono(delegatedSendAs.setSendAs(baseUser, authorizedUser, sendAs))
              .`then`(SMono(ReactorUtils.logAsMono(() => AuditTrail.entry
                .username(() => baseUser.asString())
                .protocol("JMAP")
                .action("DelegateSet/update")
                .parameters(() => ImmutableMap.of("delegator", baseUser.asString(),
                  "delegatee", authorizedUser.asString(),
                  "sendAs", sendAs.toString))
                .log("Delegation updated."))))
          })
          .`then`(SMono.just[DelegateUpdateResult](DelegateUpdateSuccess(unparsedId))))
}

private[method] object DelegateTargets {
  val keys: SetTargetResolver.TargetKeys[UnparsedDelegateId] =
    SetTargetResolver.TargetKeys("delegate", _.id.value, serverId => UnparsedDelegateId(serverId.value))

  /**
   * A delegation id derives from the owner and the delegate: a creation of this call is checked under the id it yields
   * on success. On an account the caller does not own, no creation runs and references to them are skipped, as before.
   */
  def conflictingUpdateTargets(request: DelegateSetRequest, baseUser: Username, creationsMayRun: Boolean,
                               context: ProcessingContext): Either[IllegalArgumentException, Unit] = {
    val targets = request.update.toSeq.flatMap(_.keys)
    if (creationsMayRun) {
      val contextAfterSuccessfulCreates = request.create.toSeq.flatten.foldLeft(context) {
        case (predictedContext, (creationId, json)) => DelegateSetCreatePerformer.parseCreate(json).toOption
          .filterNot(DelegateSetCreatePerformer.delegatesToOwner(_, baseUser))
          .flatMap(creation => Id.validate(DelegationId.from(baseUser, creation.username).serialize).toOption)
          .fold(predictedContext)(id => predictedContext.recordCreatedId(ClientId(creationId.id), ServerId(id)))
      }
      SetTargetResolver.conflictingUpdateTargets(targets, Set.empty, keys, contextAfterSuccessfulCreates)
    } else {
      val declaredCreationIds = request.create.toSeq.flatMap(_.keys).map(id => ClientId(id.id)).toSet
      SetTargetResolver.conflictingUpdateTargets(targets, declaredCreationIds, keys, context)
    }
  }
}
