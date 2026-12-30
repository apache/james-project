/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 *   http://www.apache.org/licenses/LICENSE-2.0                 *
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
import org.apache.james.jmap.core.SetError
import org.apache.james.jmap.core.SetError.SetErrorDescription
import org.apache.james.jmap.delegation.DelegationCreation.{knownProperties, serverSetProperty}
import org.apache.james.jmap.delegation.{DelegateCreationId, DelegateCreationRequest, DelegateCreationResponse, DelegateSetParseException, DelegateSetRequest, DelegationCreation, DelegationId}
import org.apache.james.jmap.json.DelegationSerializer
import org.apache.james.jmap.method.DelegateSetCreatePerformer.{CreationFailure, CreationResult, CreationResults, CreationSuccess}
import org.apache.james.mailbox.exception.UserDoesNotExistException
import org.apache.james.mailbox.{CrossDomainAccess, DelegatedSendAs, MailboxSession}
import org.apache.james.user.api.{DelegationStore, UsersRepository}
import org.apache.james.util.{AuditTrail, ReactorUtils}
import org.slf4j.LoggerFactory
import play.api.libs.json.JsObject
import reactor.core.scala.publisher.{SFlux, SMono}

object DelegateSetCreatePerformer {
  private val LOGGER = LoggerFactory.getLogger(classOf[DelegateSetCreatePerformer])

  def parseCreate(jsObject: JsObject): Either[Exception, DelegateCreationRequest] = for {
    validJsObject <- DelegationCreation.validateProperties(serverSetProperty, knownProperties, jsObject)
    parsedRequest <- DelegationSerializer.deserializeDelegateCreationRequest(validJsObject).asEither
      .left.map(errors => DelegateSetParseException.from(errors))
  } yield {
    parsedRequest
  }

  def delegatesToOwner(request: DelegateCreationRequest, baseUser: Username): Boolean =
    request.username.asString().equalsIgnoreCase(baseUser.asString())

  case class CreationResults(results: Seq[CreationResult]) {
    def created: Option[Map[DelegateCreationId, DelegateCreationResponse]] =
      Option(results.flatMap {
        case result: CreationSuccess => Some((result.delegateCreationId, result.response))
        case _ => None
      }.toMap)
        .filter(_.nonEmpty)

    def notCreated: Option[Map[DelegateCreationId, SetError]] =
      Option(results.flatMap {
        case failure: CreationFailure => Some((failure.delegateCreationId, failure.asMessageSetError))
        case _ => None
      }.toMap)
        .filter(_.nonEmpty)
  }

  trait CreationResult

  case class CreationSuccess(delegateCreationId: DelegateCreationId, response: DelegateCreationResponse) extends CreationResult

  case class CreationFailure(delegateCreationId: DelegateCreationId, e: Throwable) extends CreationResult {
    def asMessageSetError: SetError = e match {
      case e: DelegateSetParseException =>
        LOGGER.info("Error parsing a delegation request", e)
        e.setError
      case e: UserDoesNotExistException =>
        LOGGER.info("Failed to create a delegation as the target user does not exist", e)
        SetError.invalidArguments(SetErrorDescription(e.getMessage))
      case e: IllegalArgumentException =>
        LOGGER.info("Illegal arguments while creating a delegation", e)
        SetError.invalidArguments(SetErrorDescription(e.getMessage))
      case _ =>
        LOGGER.error("Failed to create a delegation", e)
        SetError.serverFail(SetErrorDescription(e.getMessage))
    }
  }
}

class DelegateSetCreatePerformer @Inject()(delegationStore: DelegationStore,
                                           usersRepository: UsersRepository,
                                           delegatedSendAs: DelegatedSendAs) {
  def create(request: DelegateSetRequest, mailboxSession: MailboxSession): SMono[CreationResults] =
    SFlux.fromIterable(request.create.getOrElse(Map()))
      .concatMap {
        case (delegateCreationId, json) => DelegateSetCreatePerformer.parseCreate(json)
          .fold(e => SMono.just[CreationResult](CreationFailure(delegateCreationId, e)),
            creationRequest => create(delegateCreationId, creationRequest, mailboxSession))
      }.collectSeq()
      .map(CreationResults)

  private def create(delegateCreationId: DelegateCreationId, request: DelegateCreationRequest, mailboxSession: MailboxSession): SMono[CreationResult] =
    if (DelegateSetCreatePerformer.delegatesToOwner(request, mailboxSession.getUser)) {
      SMono.just[CreationResult](CreationFailure(delegateCreationId, new IllegalArgumentException("Cannot delegate an account to its owner")))
    } else {
      addDelegation(delegateCreationId, request, mailboxSession)
    }

  private def addDelegation(delegateCreationId: DelegateCreationId, request: DelegateCreationRequest, mailboxSession: MailboxSession): SMono[CreationResult] =
    isDelegated(mailboxSession.getUser, request.username)
      .flatMap(isDelegated =>
        // Delegations to a user of another domain predating the cross-domain check can still be created again.
        // Checked before the existence of the user, which is not told for the other domains
        if (!isDelegated && !CrossDomainAccess.isAllowed(mailboxSession.getUser, request.username)) {
          SMono.just[CreationResult](CreationFailure(delegateCreationId, new IllegalArgumentException("Cannot delegate an account to a user of another domain")))
        } else {
          SMono.fromPublisher(usersRepository.containsReactive(request.username))
            .filter(bool => bool)
            .flatMap(_ => addDelegation(delegateCreationId, request, isDelegated, mailboxSession))
            .switchIfEmpty(SMono.just[CreationResult](CreationFailure(delegateCreationId, new UserDoesNotExistException(request.username))))
        })

  private def addDelegation(delegateCreationId: DelegateCreationId, request: DelegateCreationRequest, isDelegated: Boolean, mailboxSession: MailboxSession): SMono[CreationResult] =
    // The restriction comes first, so that a failure does not grant more than requested
    setSendAs(request, isDelegated, mailboxSession)
      .`then`(SMono.fromPublisher(delegationStore.addAuthorizedUser(mailboxSession.getUser, request.username)))
      .`then`(SMono(ReactorUtils.logAsMono(() => AuditTrail.entry
        .username(() => mailboxSession.getUser.asString())
        .protocol("JMAP")
        .action("DelegateSet/create")
        .parameters(() => ImmutableMap.of("delegator", mailboxSession.getUser.asString(),
          "delegatee", request.username.asString(),
          "sendAs", request.isSendAs.toString))
        .log("Delegation added."))))
      .`then`(SMono.just[CreationResult](CreationSuccess(delegateCreationId, evaluateCreationResponse(request, mailboxSession))))
      .onErrorResume(e => SMono.just[CreationResult](CreationFailure(delegateCreationId, e)))

  private def isDelegated(delegator: Username, delegatee: Username): SMono[Boolean] =
    SFlux(delegationStore.authorizedUsers(delegator))
      .filter(_.equals(delegatee))
      .hasElements

  // Without sendAs, a new delegatee sends as the owner while an existing one keeps what was set
  private def setSendAs(request: DelegateCreationRequest, isDelegated: Boolean, mailboxSession: MailboxSession): SMono[Void] =
    request.sendAs match {
      case Some(sendAs) => SMono(delegatedSendAs.setSendAs(mailboxSession.getUser, request.username, sendAs))
      case None if isDelegated => SMono.empty
      case None => SMono(delegatedSendAs.setSendAs(mailboxSession.getUser, request.username, true))
    }

  private def evaluateCreationResponse(request: DelegateCreationRequest, mailboxSession: MailboxSession): DelegateCreationResponse =
    DelegateCreationResponse(id = DelegationId.from(mailboxSession.getUser, request.username))
}
