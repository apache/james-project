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

import org.apache.james.jmap.core.{ClientId, IdOrCreationReference, ServerId}
import org.apache.james.jmap.mail.{InvalidUpdateException, MailboxGet, MailboxPatchObject, MailboxSetRequest, UnparsedMailboxId}
import org.apache.james.jmap.method.SetTargetResolver.TargetKeys
import org.apache.james.jmap.routes.ProcessingContext
import org.apache.james.mailbox.exception.MailboxNotFoundException
import org.apache.james.mailbox.model.MailboxId
import play.api.libs.json.JsString

object MailboxSetReferenceResolver {
  type TargetResolution[+A] = SetTargetResolver.TargetResolution[UnparsedMailboxId, A]
  val TargetResolution: SetTargetResolver.TargetResolution.type = SetTargetResolver.TargetResolution

  case class ResolvedUpdate(mailboxId: MailboxId, patch: MailboxPatchObject)

  type UnresolvedMailboxReferenceException = SetTargetResolver.UnresolvedReferenceException

  private val mailboxTargets: TargetKeys[UnparsedMailboxId] =
    TargetKeys("mailbox", _.id.value, serverId => UnparsedMailboxId(serverId.value))

  // RFC 8620 section 5.3: an id that can not be found is a notFound set error. An id James can not parse was never issued.
  private def parse(serverId: ServerId, factory: MailboxId.Factory): Either[Throwable, MailboxId] =
    MailboxGet.parseString(factory)(serverId.value.value)
      .toEither
      .left.map(_ => new MailboxNotFoundException(s"${serverId.value.value} can not be found"))

  def patch(patch: MailboxPatchObject, context: ProcessingContext): Either[Exception, MailboxPatchObject] =
    patch.value.get("parentId") match {
      case Some(JsString(value)) if value.startsWith("#") =>
        IdOrCreationReference.validate(value).flatMap(context.resolveId)
          .map(id => MailboxPatchObject(patch.value.updated("parentId", JsString(id.value.value))))
          .left.map(e => InvalidUpdateException("parentId", e.getMessage))
      case _ => Right(patch)
    }

  def validateUpdateTargets(request: MailboxSetRequest, context: ProcessingContext): Either[IllegalArgumentException, Unit] =
    SetTargetResolver.conflictingUpdateTargets(
      targets = request.update.toSeq.flatMap(_.keys),
      localCreationIds = request.create.toSeq.flatMap(_.keys).map(id => ClientId(id.id)).toSet,
      keys = mailboxTargets,
      context = context)

  def updates(request: MailboxSetRequest, context: ProcessingContext, mailboxIdFactory: MailboxId.Factory): Seq[TargetResolution[ResolvedUpdate]] =
    SetTargetResolver.updates(request.update.toSeq.flatMap(_.toSeq), mailboxTargets, context).map { target =>
      TargetResolution(target.errorKey, target.resolution.flatMap { case (serverId, originalPatch) =>
        for {
          mailboxId <- parse(serverId, mailboxIdFactory)
          resolvedPatch <- patch(originalPatch, context)
        } yield ResolvedUpdate(mailboxId, resolvedPatch)
      })
    }

  def deletions(request: MailboxSetRequest, context: ProcessingContext, mailboxIdFactory: MailboxId.Factory): Seq[TargetResolution[MailboxId]] =
    SetTargetResolver.destroys(request.destroy.toSeq.flatten, mailboxTargets, context).map { target =>
      TargetResolution(target.errorKey, target.resolution.flatMap(parse(_, mailboxIdFactory)))
    }
}
