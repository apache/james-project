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

import eu.timepit.refined.auto._
import jakarta.inject.Inject
import org.apache.james.jmap.core.CapabilityIdentifier.JAMES_SHARES
import org.apache.james.jmap.core.SetError.SetErrorDescription
import org.apache.james.jmap.core.{ClientId, Id, IdOrCreationReference, Properties, ServerId, SetError}
import org.apache.james.jmap.json.MailboxSerializer
import org.apache.james.jmap.mail.{InvalidPatchException, InvalidUpdateException, IsSubscribed, MailboxCreationId, MailboxCreationRequest, MailboxCreationResponse, MailboxFactory, MailboxRights, MailboxSetRequest, MayReadItems, Rights, SharedWithValidator, SortOrder, TotalEmails, TotalThreads, UnreadEmails, UnreadThreads, UnparsedMailboxId}
import org.apache.james.jmap.method.MailboxSetCreatePerformer.{MailboxCreationFailure, MailboxCreationResults, MailboxCreationSuccess}
import org.apache.james.jmap.routes.CreateProcessor.{BlockedByCycle, DependencyFailure, FailedCreation}
import org.apache.james.jmap.routes.{CreateProcessor, ProcessingContext, SessionSupplier}
import org.apache.james.jmap.utils.quotas.QuotaLoaderWithPreloadedDefaultFactory
import org.apache.james.mailbox.MailboxSession.isPrimaryAccount
import org.apache.james.mailbox.acl.ACLEntriesLimit
import org.apache.james.mailbox.exception.{DifferentDomainException, InsufficientRightsException, MailboxException, MailboxExistsException, MailboxNameException, MailboxNotFoundException, TooManyMailboxesException}
import org.apache.james.mailbox.model.MailboxACL.{Right => JavaRight}
import org.apache.james.mailbox.model.{MailboxId, MailboxPath}
import org.apache.james.mailbox.{MailboxManager, MailboxSession, SubscriptionManager}
import org.apache.james.metrics.api.MetricFactory
import org.apache.james.util.ReactorUtils
import org.slf4j.LoggerFactory
import play.api.libs.json.{JsError, JsObject, JsPath, JsSuccess, Json, JsonValidationError}
import reactor.core.scala.publisher.SMono

import scala.util.Try

object MailboxSetCreatePerformer {
  private val LOGGER = LoggerFactory.getLogger(classOf[MailboxSetCreatePerformer])
  sealed trait MailboxCreationResult {
    def mailboxCreationId: MailboxCreationId
  }
  case class MailboxCreationSuccess(mailboxCreationId: MailboxCreationId, mailboxCreationResponse: MailboxCreationResponse) extends MailboxCreationResult
  case class MailboxCreationFailure(mailboxCreationId: MailboxCreationId, exception: Exception) extends MailboxCreationResult {
    def asMailboxSetError: SetError = exception match {
      case e: MailboxNotFoundException =>
        LOGGER.info("Can't create mailbox: Mailbox not found: {}", e.getMessage)
        SetError.invalidProperties(SetErrorDescription(e.getMessage), Some(Properties("parentId")))
      case e: MailboxExistsException =>
        LOGGER.info("Mailbox already exists: {}", e.getMailboxName)
        SetError.invalidArguments(SetErrorDescription(e.getMessage), Some(Properties("name")))
      case e: MailboxNameException =>
        LOGGER.info("Invalid mailbox name: {}", e.getMessage)
        SetError.invalidArguments(SetErrorDescription(e.getMessage), Some(Properties("name")))
      case e: TooManyMailboxesException =>
        LOGGER.info("Can't create mailbox: {}", e.getMessage)
        SetError.overQuota(SetErrorDescription(e.getMessage))
      case e: MailboxCreationParseException =>
        LOGGER.info("Failed to parse mailbox creation request", e)
        e.setError
      case e: DifferentDomainException =>
        LOGGER.info("Can't create mailbox: rights refused across domains", e)
        SetError.invalidProperties(SetErrorDescription("rights can not be granted across domains"), Some(Properties("rights")))
      case e: InsufficientRightsException =>
        LOGGER.info("Insufficient rights to create a mailbox", e)
        SetError.forbidden(SetErrorDescription("Insufficient rights"), Some(Properties("parentId")))
      case e =>
        LOGGER.error("Failed to create mailbox", e)
        SetError.serverFail(SetErrorDescription(exception.getMessage))
    }
  }
  case class MailboxCreationResults(created: Seq[MailboxCreationResult]) {
    def retrieveCreated: Map[MailboxCreationId, MailboxCreationResponse] = created
      .flatMap(result => result match {
        case success: MailboxCreationSuccess => Some(success.mailboxCreationId, success.mailboxCreationResponse)
        case _ => None
      })
      .toMap
      .map(creation => (creation._1, creation._2))

    def retrieveErrors: Map[MailboxCreationId, SetError] = created
      .flatMap(result => result match {
        case failure: MailboxCreationFailure => Some(failure.mailboxCreationId, failure.asMailboxSetError)
        case _ => None
      })
      .toMap
  }
}

class MailboxSetCreatePerformer @Inject()(serializer: MailboxSerializer,
                                          mailboxManager: MailboxManager,
                                          subscriptionManager: SubscriptionManager,
                                          mailboxIdFactory: MailboxId.Factory,
                                          quotaFactory : QuotaLoaderWithPreloadedDefaultFactory,
                                          val metricFactory: MetricFactory,
                                          val sessionSupplier: SessionSupplier) {

  def createMailboxes(mailboxSession: MailboxSession,
                      mailboxSetRequest: MailboxSetRequest,
                      processingContext: ProcessingContext,
                      supportSharedMailbox: Boolean): SMono[(MailboxCreationResults, ProcessingContext)] = {
    val createsByClientId = mailboxSetRequest.create.getOrElse(Map.empty).map { case (id, json) =>
      ClientId(id.id) -> json
    }

    CreateProcessor.process(createsByClientId, processingContext)(
      dependencies = (json: JsObject) => parentReference(json).toSet,
      create = (json: JsObject, context: ProcessingContext) => SMono.fromCallable(() =>
        createMailbox(mailboxSession, json, context, supportSharedMailbox)),
      invalidDependency = invalidCreationDependency)
      .map { case (results, context) => (toMailboxCreationResults(results), context) }
      .subscribeOn(ReactorUtils.BLOCKING_CALL_WRAPPER)
  }

  private def toMailboxCreationResults(results: Map[ClientId, Either[Exception, MailboxCreationResponse]]): MailboxCreationResults = {
    val creations = results.toSeq.map { case (id, result) =>
      val mailboxCreationId = MailboxCreationId(id.value)
      result match {
        case Left(error) => MailboxCreationFailure(mailboxCreationId, error)
        case Right(response) => MailboxCreationSuccess(mailboxCreationId, response)
      }
    }
    MailboxCreationResults(creations)
  }

  private def parentReference(json: JsObject): Option[ClientId] =
    (json \ "parentId").asOpt[IdOrCreationReference]
      .flatMap(_.creationId)

  private def invalidCreationDependency(failure: DependencyFailure): MailboxCreationParseException = failure match {
    case FailedCreation(id) =>
      invalidParentReference(s"parentId references failed mailbox creation '#${id.value.value}'")
    case BlockedByCycle =>
      invalidParentReference("parentId cannot be resolved because this mailbox creation depends on a cycle")
  }

  private def invalidParentReference(description: String): MailboxCreationParseException =
    MailboxCreationParseException(SetError.invalidProperties(SetErrorDescription(description), Some(Properties("parentId"))))

  private def createMailbox(mailboxSession: MailboxSession,
                            jsObject: JsObject,
                            processingContext: ProcessingContext,
                            supportSharedMailbox: Boolean): Either[Exception, (MailboxCreationResponse, ServerId)] =
    for {
      request <- parseCreate(jsObject)
      _ <- validateRights(mailboxSession, request, supportSharedMailbox)
      resolvedRequest <- resolveParent(request, processingContext)
      path <- resolvePath(mailboxSession, resolvedRequest, supportSharedMailbox)
      _ <- assertCanSetRights(mailboxSession, path, resolvedRequest)
      response <- createMailbox(mailboxSession, path, resolvedRequest)
      id <- Id.validate(response.id.serialize())
    } yield (response, ServerId(id))

  private def resolveParent(request: MailboxCreationRequest, context: ProcessingContext): Either[Exception, MailboxCreationRequest] =
    request.parentId.flatMap(_.id.creationId) match {
      case None => Right(request)
      case Some(parentCreationId) =>
        context.retrieveServerId(parentCreationId)
          .toRight(invalidParentReference(s"parentId references unknown mailbox creation '#${parentCreationId.value.value}'"))
          .map(parentId => request.copy(parentId = Some(UnparsedMailboxId(parentId.value))))
    }

  private def parseCreate(jsObject: JsObject): Either[MailboxCreationParseException, MailboxCreationRequest] =
    MailboxCreationRequest.validateProperties(jsObject)
      .flatMap(validJsObject => Json.fromJson(validJsObject)(serializer.mailboxCreationRequest) match {
        case JsSuccess(creationRequest, _) => Right(creationRequest)
        case JsError(errors) => Left(MailboxCreationParseException(mailboxSetError(errors)))
      })

  private def validateRights(mailboxSession: MailboxSession, request: MailboxCreationRequest, supportSharedMailbox: Boolean): Either[MailboxCreationParseException, Unit] =
    request.rights match {
      case None => Right(())
      case Some(_) if !isPrimaryAccount(mailboxSession) =>
        // Like delegation settings, sharing is managed by the account owner only
        Left(MailboxCreationParseException(SetError.forbidden(
          SetErrorDescription("A delegated session can not set the rights of a mailbox"), Some(Properties("rights")))))
      case Some(_) if !supportSharedMailbox =>
        Left(MailboxCreationParseException(SetError.invalidArguments(
          SetErrorDescription(s"Setting rights requires the ${JAMES_SHARES.value} capability"), Some(Properties("rights")))))
      case Some(rights) if ACLEntriesLimit.CONFIGURED.isExceeded(0, rights.rights.size) =>
        Left(invalidRights(s"A mailbox can not have more than ${ACLEntriesLimit.CONFIGURED.maxEntries} ACL entries"))
      case Some(rights) => SharedWithValidator.validate(rights)
        .map(_ => ())
        .left.map {
          case InvalidUpdateException(_, cause) => invalidRights(cause)
          case InvalidPatchException(cause) => invalidRights(cause)
          case e => invalidRights(e.getMessage)
        }
    }

  private def invalidRights(description: String): MailboxCreationParseException =
    MailboxCreationParseException(SetError.invalidProperties(SetErrorDescription(description), Some(Properties("rights"))))

  private def resolvePath(mailboxSession: MailboxSession,
                          mailboxCreationRequest: MailboxCreationRequest,
                          supportSharedMailbox: Boolean): Either[Exception, MailboxPath] = {
    if (mailboxCreationRequest.name.value.contains(mailboxSession.getPathDelimiter)) {
      return Left(new MailboxNameException(s"The mailbox '${mailboxCreationRequest.name.value}' contains an illegal character: '${mailboxSession.getPathDelimiter}'"))
    }
    mailboxCreationRequest.parentId
      .map(maybeParentId => for {
        parentId <- Try(mailboxIdFactory.fromString(maybeParentId.id.value))
          .toEither
          .left
          .map(_ => invalidParentReference(s"parentId '${maybeParentId.id.value}' is not a valid mailbox id"))
        parentPathPreAssert <- retrievePath(parentId, mailboxSession)
        parentPath <- validateCapabilityIfSharedMailbox(mailboxSession, parentId, supportSharedMailbox).apply(parentPathPreAssert)
        path <- Try(parentPath.child(mailboxCreationRequest.name, mailboxSession.getPathDelimiter))
          .toEither
          .left
          // MailboxPath rejects blank child names
          .map(e => new MailboxNameException(e.getMessage))
      } yield path)
      .getOrElse(Right(MailboxPath.forUser(mailboxSession.getUser, mailboxCreationRequest.name)))
  }

  private def retrievePath(mailboxId: MailboxId, mailboxSession: MailboxSession): Either[Exception, MailboxPath] = try {
    Right(mailboxManager.getMailbox(mailboxId, mailboxSession).getMailboxPath)
  } catch {
    case e: Exception => Left(e)
  }

  private def validateCapabilityIfSharedMailbox(mailboxSession: MailboxSession, id: MailboxId, supportSharedMailbox: Boolean): MailboxPath => Either[Exception, MailboxPath] =
    mailboxPath => if (!mailboxPath.belongsTo(mailboxSession) && !supportSharedMailbox) {
      Left(new MailboxNotFoundException(id))
    } else {
      Right(mailboxPath)
    }

  private def mailboxSetError(errors: collection.Seq[(JsPath, collection.Seq[JsonValidationError])]): SetError = standardError(errors)

  /**
   * Setting the rights of the created mailbox requires the Administer right on it, that it inherits from its parent
   * when it is not one of the user's: checked before creating anything.
   */
  private def assertCanSetRights(mailboxSession: MailboxSession, path: MailboxPath, request: MailboxCreationRequest): Either[Exception, Unit] =
    request.rights.filter(_ => !path.belongsTo(mailboxSession))
      .flatMap(_ => request.parentId)
      .map(parentId => Try(mailboxIdFactory.fromString(parentId.id.value))
        .map(id => SMono(mailboxManager.myRights(id, mailboxSession)).block())
        .toEither
        .left.map[Exception] {
          case e: Exception => e
          case e => new RuntimeException(e)
        }
        .flatMap(rights => if (rights.contains(JavaRight.Administer)) {
          Right(())
        } else {
          Left(MailboxCreationParseException(SetError.forbidden(
            SetErrorDescription("Setting the rights of the created mailbox requires the Administer right on its parent"), Some(Properties("rights")))))
        }))
      .getOrElse(Right(()))

  // A creation whose rights are refused must not leave the mailbox behind
  private def setRightsOrDelete(mailboxSession: MailboxSession, path: MailboxPath, mailboxId: MailboxId, rights: Rights): Unit =
    try {
      mailboxManager.setRights(mailboxId, rights.toMailboxAcl.asJava, mailboxSession)
    } catch {
      case e: MailboxException =>
        // The owner can always delete it, the creator may lack the right to
        Try(mailboxManager.deleteMailbox(mailboxId, mailboxManager.createSystemSession(path.getUser)))
          .failed.foreach(deletionError => MailboxSetCreatePerformer.LOGGER.warn("Failed to delete mailbox {} whose rights were refused", mailboxId.serialize(), deletionError))
        throw e
    }

  private def mayReadItems(mailboxSession: MailboxSession, path: MailboxPath, mailboxId: MailboxId): SMono[MayReadItems] =
    if (path.belongsTo(mailboxSession)) {
      SMono.just(MayReadItems(true))
    } else {
      SMono(mailboxManager.myRights(mailboxId, mailboxSession))
        .map(rights => MayReadItems(rights.contains(JavaRight.Read)))
    }

  private def createMailbox(mailboxSession: MailboxSession,
                            path: MailboxPath,
                            mailboxCreationRequest: MailboxCreationRequest): Either[Exception, MailboxCreationResponse] = {
    try {
      //can safely do a get as the Optional is empty only if the mailbox name is empty which is forbidden by the type constraint on MailboxName
      val mailboxId = mailboxManager.createMailbox(path, mailboxSession).get()

      mailboxCreationRequest.rights
        .foreach(rights => setRightsOrDelete(mailboxSession, path, mailboxId, rights))

      val defaultSubscribed = IsSubscribed(true)
      if (mailboxCreationRequest.isSubscribed.getOrElse(defaultSubscribed).value) {
        // The mailbox manager creates INBOX whatever the case of the requested name
        val createdPath = if (path.isInbox) MailboxPath.inbox(mailboxSession) else path
        subscriptionManager.subscribe(mailboxSession, createdPath)
      }

      val quotas = quotaFactory.loadFor(mailboxSession)
        .flatMap(quotaLoader => mayReadItems(mailboxSession, path, mailboxId)
          .flatMap(mayReadItems => MailboxFactory.getQuotas(path, mayReadItems, quotaLoader)))
        .block()

      Right(MailboxCreationResponse(
        id = mailboxId,
        sortOrder = SortOrder.defaultSortOrder,
        role = None,
        totalEmails = TotalEmails(0L),
        unreadEmails = UnreadEmails(0L),
        totalThreads = TotalThreads(0L),
        unreadThreads = UnreadThreads(0L),
        myRights = MailboxRights.FULL,
        quotas = Some(quotas),
        isSubscribed =  if (mailboxCreationRequest.isSubscribed.isEmpty) {
          Some(defaultSubscribed)
        } else {
          None
        }))
    } catch {
      case error: Exception => Left(error)
    }
  }

}
