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

import java.io.InputStream
import java.time.format.{DateTimeFormatter, DateTimeParseException}
import java.time.{Clock, Duration, LocalDateTime, ZoneId, ZonedDateTime}
import java.util

import cats.implicits.toTraverseOps
import com.google.common.collect.ImmutableMap
import eu.timepit.refined.auto._
import jakarta.annotation.PreDestroy
import jakarta.inject.{Inject, Named}
import jakarta.mail.Address
import jakarta.mail.Message.RecipientType
import jakarta.mail.internet.{AddressException, InternetAddress, MimeMessage}
import org.apache.commons.lang3.StringUtils
import org.apache.james.core.{MailAddress, Username}
import org.apache.james.javax.AddressHelper
import org.apache.james.jmap.api.model.Identity
import org.apache.james.jmap.core.CapabilityIdentifier.{CapabilityIdentifier, EMAIL_SUBMISSION, JMAP_CORE}
import org.apache.james.jmap.core.Id.Id
import org.apache.james.jmap.core.Invocation.{Arguments, MethodName}
import org.apache.james.jmap.core.SetError.{SetErrorDescription, SetErrorType}
import org.apache.james.jmap.core.{ClientId, Id, IdOrCreationReference, Invocation, JmapRfc8621Configuration, Properties, ServerId, SessionTranslator, SetError, SubmissionCapabilityFactory, UTCDate, UuidState}
import org.apache.james.jmap.json.EmailSubmissionSetSerializer
import org.apache.james.jmap.mail.{EmailSubmissionAddress, EmailSubmissionCreationId, EmailSubmissionCreationRequest, EmailSubmissionCreationResponse, EmailSubmissionId, EmailSubmissionSetRequest, EmailSubmissionSetResponse, Envelope, ParameterName, ParameterValue, UnparsedEmailSubmissionId, UnparsedIdentityId}
import org.apache.james.jmap.method.EmailSubmissionSetMethod.{CreationFailure, CreationResult, CreationResults, CreationSuccess, LOGGER, NO_DELAY, VALID_PARAMETER_NAME_SET, formatter}
import org.apache.james.jmap.routes.{ProcessingContext, SessionSupplier}
import org.apache.james.lifecycle.api.{LifecycleUtil, Startable}
import org.apache.james.mailbox.model.{FetchGroup, MessageId, MessageResult}
import org.apache.james.mailbox.{DelegatedSendAs, MailboxSession, MessageIdManager}
import org.apache.james.metrics.api.MetricFactory
import org.apache.james.queue.api.MailQueueFactory.SPOOL
import org.apache.james.queue.api.{MailQueue, MailQueueFactory}
import org.apache.james.rrt.api.CanSendFrom
import org.apache.james.server.core.{AddressFields, MailImpl, MimeMessageSource, MimeMessageWrapper, SubmittedHeaderFields}
import org.apache.james.user.api.UsersRepository
import org.apache.james.util.{AuditTrail, ReactorUtils}
import org.apache.mailet.{Attribute, AttributeName, AttributeValue, Mail}
import org.slf4j.{Logger, LoggerFactory}
import play.api.libs.json._
import reactor.core.scala.publisher.{SFlux, SMono}
import reactor.core.scheduler.Schedulers
import reactor.util.concurrent.Queues

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._
import scala.language.postfixOps
import scala.util.{Failure, Success, Try}

object EmailSubmissionSetMethod {
  val LOGGER: Logger = LoggerFactory.getLogger(classOf[EmailSubmissionSetMethod])
  val noRecipients: SetErrorType = "noRecipients"
  val forbiddenFrom: SetErrorType = "forbiddenFrom"
  val forbiddenMailFrom: SetErrorType = "forbiddenMailFrom"
  val invalidEmail: SetErrorType = "invalidEmail"
  val cannotUnsend: SetErrorType = "cannotUnsend"
  val formatter = DateTimeFormatter.ISO_INSTANT.withZone(ZoneId.of("Z"))
  val VALID_PARAMETER_NAME_SET: Set[ParameterName] = Set(ParameterName.holdFor, ParameterName.holdUntil)
  val NO_DELAY: Duration = Duration.ZERO
  val MISSING_IDENTITY_COMPATIBILITY_PROPERTY: String = "james.jmap.email.submission.missing.identity.compatibility"

  def validateFromHeader(mimeMessage: MimeMessage): SMono[MimeMessage] =
    if (mimeMessage.getHeader("From") != null && Option(mimeMessage.getFrom).exists(_.nonEmpty)) {
      SMono.just(mimeMessage)
    } else {
      SMono.error(MissingFromHeaderException())
    }

  // Several From or Sender fields, or a field name read differently by Jakarta Mail and mime4j, could make the
  // checked sender differ from the displayed one
  def validateHeaderFields(mimeMessage: MimeMessage): SMono[MimeMessage] =
    SubmittedHeaderFields.violation(mimeMessage).toScala match {
      case Some(SubmittedHeaderFields.Violation.SEVERAL_FROM) => SMono.error(ForbiddenFromException(Nil, Properties("from")))
      case Some(SubmittedHeaderFields.Violation.SEVERAL_SENDER) => SMono.error(ForbiddenFromException(Nil, Properties("sender")))
      case Some(violation) => SMono.error(new IllegalArgumentException(violation.description()))
      case None => SMono.just(mimeMessage)
    }

  /**
   * Upon delegation, a delegatee restricted to sending on behalf of the delegator (see [[DelegatedSendAs]]) discloses
   * itself in the Sender field (RFC 5322 section 3.6.2). Mail clients being unaware of this restriction, a missing
   * Sender field is added, naming the delegatee. A Sender field naming someone else is refused.
   *
   * The Email the client stored (e.g. in its Sent mailbox) is left as is: it lacks the added Sender field.
   */
  def discloseDelegatee(delegatedSendAs: DelegatedSendAs, usersRepository: UsersRepository, session: MailboxSession)(mimeMessage: MimeMessage): SMono[MimeMessage] =
    session.getLoggedInUser.toScala.filter(loggedInUser => !loggedInUser.equals(session.getUser)) match {
      case None => SMono.just(mimeMessage)
      case Some(delegatee) => SMono(delegatedSendAs.canSendAs(session.getUser, delegatee))
        .flatMap(canSendAs => if (Boolean.unbox(canSendAs)) {
          SMono.just(mimeMessage)
        } else {
          onBehalfOf(usersRepository, delegatee, mimeMessage)
        })
    }

  private def onBehalfOf(usersRepository: UsersRepository, delegatee: Username, mimeMessage: MimeMessage): SMono[MimeMessage] =
    SMono.fromCallable(() => {
      // A blank Sender field stands for a missing one
      val senderField: Option[String] = Option(mimeMessage.getHeader("Sender", null)).filter(field => !field.isBlank)
      val senders: List[String] = senderField.toList
        .flatMap(field => Try(AddressFields.parse(field).asScala.toList)
          .getOrElse(throw ForbiddenFromException(List(field), Properties("sender"))))
        .map(_.getAddress)
      if (senders.isEmpty) {
        // Upon virtual hosting being disabled, the username is not a mail address
        mimeMessage.setHeader("Sender", usersRepository.getMailAddressFor(delegatee).asString())
      }
      val otherSenders: List[String] = senders.filterNot(sender => names(usersRepository, sender, delegatee))
      if (otherSenders.nonEmpty) {
        throw ForbiddenFromException(otherSenders, Properties("sender"))
      }
      mimeMessage
    }).subscribeOn(ReactorUtils.BLOCKING_CALL_WRAPPER)

  def names(usersRepository: UsersRepository, address: String, user: Username): Boolean =
    Try(usersRepository.getUsername(new MailAddress(address))).toOption.contains(user)

  sealed trait CreationResult {
    def emailSubmissionCreationId: EmailSubmissionCreationId
  }
  case class CreationSuccess(emailSubmissionCreationId: EmailSubmissionCreationId,
                             emailSubmissionCreationResponse: EmailSubmissionCreationResponse,
                             messageId: MessageId) extends CreationResult
  case class CreationFailure(emailSubmissionCreationId: EmailSubmissionCreationId, exception: Throwable) extends CreationResult {
    def asSetError: SetError = exception match {
      case e: EmailSubmissionSetValidationException =>
        LOGGER.info("EmailSubmission/set rejected by a validation: {}", e.setError.description.description)
        e.setError
      case e: EmailSubmissionCreationParseException =>
        LOGGER.info("Failed to parse EMailSubmission/set create", e)
        e.setError
      case e: EmailSubmissionException =>
        val error = e.asSetError
        LOGGER.warn(error.description.description)
        error
      case _: MessageNotFoundException =>
        LOGGER.info(" EmailSubmission/set failed as the underlying email could not be found")
        SetError.invalidProperties(SetErrorDescription("The email to be sent cannot be found"),
          Some(Properties("emailId")))
      case e: IdentityNotFoundException =>
        LOGGER.info("EmailSubmission/set failed: {}", e.description)
        SetError.invalidProperties(SetErrorDescription(e.description),
          Some(Properties("identityId")))
      case e: DateTimeParseException =>
        LOGGER.info("Failed to parse date time", e)
        SetError.invalidArguments(SetErrorDescription(e.getMessage))
      case e: InvalidDelayException =>
        LOGGER.info("Invalid delay in EmailSubmission/set: {}", e.getMessage)
        SetError.invalidArguments(SetErrorDescription(e.getMessage), Some(Properties("envelope.mailFrom.parameters")))
      case e: IllegalArgumentException =>
        LOGGER.info("Illegal argument in EmailSubmission/set", e)
        SetError.invalidArguments(SetErrorDescription(e.getMessage))
      case e: Exception =>
        LOGGER.error("Failed to send an email with EmailSubmission/set", e)
        SetError.serverFail(SetErrorDescription(exception.getMessage))
    }
  }
  private[method] val targetKeys: SetTargetResolver.TargetKeys[UnparsedEmailSubmissionId] =
    SetTargetResolver.TargetKeys("email submission", _.id.value, serverId => UnparsedEmailSubmissionId(serverId.value))

  private def conflictingUpdateTargets(request: EmailSubmissionSetRequest, context: ProcessingContext): Either[IllegalArgumentException, Unit] =
    SetTargetResolver.conflictingUpdateTargets(
      targets = request.update.toSeq.flatMap(_.keys),
      localCreationIds = request.create.toSeq.flatMap(_.keys).map(id => ClientId(id.id)).toSet,
      keys = targetKeys,
      context = context)

  case class CreationResults(created: Seq[CreationResult]) {
    private lazy val resultsByCreationId: util.TreeMap[String, CreationResult] = {
      val results: util.TreeMap[String, CreationResult] = new util.TreeMap()
      created.foreach(result => results.putIfAbsent(result.emailSubmissionCreationId.id.value, result))
      results
    }

    def retrieveCreated: Map[EmailSubmissionCreationId, EmailSubmissionCreationResponse] = created
      .flatMap {
        case success: CreationSuccess => Some(success.emailSubmissionCreationId, success.emailSubmissionCreationResponse)
        case _ => None
      }
      .toMap
      .map(creation => (creation._1, creation._2))

    def retrieveErrors: Map[EmailSubmissionCreationId, SetError] = created
      .flatMap {
        case failure: CreationFailure => Some(failure.emailSubmissionCreationId, failure.asSetError)
        case _ => None
      }
      .toMap

    def isCreated(id: UnparsedEmailSubmissionId): Boolean =
      created.exists {
        case success: CreationSuccess => success.emailSubmissionCreationResponse.id.value.value.equals(id.id.value)
        case _ => false
      }

    def resolveMessageId(creationId: IdOrCreationReference): Either[IllegalArgumentException, Option[MessageId]] = {
      if (creationId.value.startsWith("#")) {
        Id.validate(creationId.value.substring(1))
          .flatMap(id => retrieveCreationResult(EmailSubmissionCreationId(id))
            .map(scala.Right(_))
            .getOrElse(Left(new IllegalArgumentException(s"${creationId.value} cannot be referenced in current method call"))))
          .map {
            case (success: CreationSuccess) => Some(success.messageId)
            case (_: CreationFailure) => None
          }
      } else {
        Left(new IllegalArgumentException(s"${creationId.value} cannot be retrieved as storage for EmailSubmission is not yet implemented"))
      }
    }
    private def retrieveCreationResult(creationId: EmailSubmissionCreationId): Option[CreationResult] =
      Option(resultsByCreationId.get(creationId.id.value))
  }
}

case class EmailSubmissionCreationParseException(setError: SetError) extends Exception
case class EmailSubmissionSetValidationException(setError: SetError) extends Exception
sealed trait EmailSubmissionException extends Exception {
  def asSetError: SetError
}

case class NoRecipientException() extends EmailSubmissionException {
  override def asSetError: SetError = SetError(EmailSubmissionSetMethod.noRecipients,
    SetErrorDescription("Attempt to send a mail with no recipients"), None)
}

case class ForbiddenFromException(from: List[String], properties: Properties) extends EmailSubmissionException {
  override def asSetError: SetError = SetError(EmailSubmissionSetMethod.forbiddenFrom,
    SetErrorDescription(s"Attempt to send a mail whose MimeMessage From and Sender fields not allowed for connected user: $from"),
    Some(properties))
}

case class ForbiddenMailFromException(from: String) extends EmailSubmissionException {
  override def asSetError: SetError = SetError(EmailSubmissionSetMethod.forbiddenMailFrom,
    SetErrorDescription(s"Attempt to send a mail whose envelope From not allowed for connected user: $from"),
    Some(Properties("envelope.mailFrom")))
}

case class MissingFromHeaderException() extends EmailSubmissionException {
  override def asSetError: SetError = SetError(EmailSubmissionSetMethod.invalidEmail,
    SetErrorDescription("Attempt to send a mail whose MimeMessage From is missing"), Some(Properties("from")))
}
case class InvalidDelayException(message: String) extends IllegalArgumentException(message)
case class IdentityNotFoundException(description: String) extends Exception

case class MessageMimeMessageSource(id: String, message: MessageResult) extends MimeMessageSource {
  override def getSourceId: String = id

  override def getInputStream: InputStream = message.getFullContent.getInputStream

  override def getMessageSize: Long = message.getFullContent.size()
}

class EmailSubmissionSetMethod @Inject()(serializer: EmailSubmissionSetSerializer,
                                         configuration: JmapRfc8621Configuration,
                                         messageIdManager: MessageIdManager,
                                         mailQueueFactory: MailQueueFactory[_ <: MailQueue],
                                         canSendFrom: CanSendFrom,
                                         delegatedSendAs: DelegatedSendAs,
                                         usersRepository: UsersRepository,
                                         emailSetMethod: EmailSetMethod,
                                         identityResolver: IdentityResolver,
                                         clock: Clock,
                                         javaValidations: java.util.Set[EmailSubmissionSetValidation],
                                         @Named("supportsDelaySends") supportsDelaySends: Boolean,
                                         val metricFactory: MetricFactory,
                                         val sessionSupplier: SessionSupplier,
                                         val sessionTranslator: SessionTranslator) extends MethodRequiringAccountId[EmailSubmissionSetRequest] with PostCreateTargets with Startable {
  private val validations: Seq[EmailSubmissionSetValidation] = javaValidations.asScala.toSeq

  override val methodName: MethodName = MethodName("EmailSubmission/set")
  override val requiredCapabilities: Set[CapabilityIdentifier] = Set(JMAP_CORE, EMAIL_SUBMISSION)
  var queue: MailQueue = _
  def init: Unit = queue = mailQueueFactory.createQueue(SPOOL)

  @PreDestroy def dispose: Unit =
    Try(queue.close())
      .recover(e => LOGGER.debug("error closing queue", e))

  override def doProcess(capabilities: Set[CapabilityIdentifier], invocation: InvocationWithContext, mailboxSession: MailboxSession, request: EmailSubmissionSetRequest): SFlux[InvocationWithContext] =
    EmailSubmissionSetMethod.conflictingUpdateTargets(request, invocation.processingContext)
      .fold(error => SFlux.error[InvocationWithContext](error), _ => process(capabilities, invocation, mailboxSession, request))

  private def process(capabilities: Set[CapabilityIdentifier], invocation: InvocationWithContext, mailboxSession: MailboxSession, request: EmailSubmissionSetRequest): SFlux[InvocationWithContext] =
    create(request, mailboxSession, invocation.processingContext)
      .flatMapMany(createdResults => {
        val explicitInvocation: InvocationWithContext = InvocationWithContext(
          invocation = Invocation(
            methodName = invocation.invocation.methodName,
            arguments = Arguments(serializer.serializeEmailSubmissionSetResponse(EmailSubmissionSetResponse(
              accountId = request.accountId,
              newState = UuidState.INSTANCE,
              created = Some(createdResults._1.retrieveCreated).filter(_.nonEmpty),
              notCreated = Some(createdResults._1.retrieveErrors).filter(_.nonEmpty),
              notUpdated = request.update.map(updates => notUpdated(updates.keys.toSeq, createdResults._1, createdResults._2)).filter(_.nonEmpty),
              notDestroyed = request.destroy.map(ids => notDestroyed(ids, createdResults._1, createdResults._2)).filter(_.nonEmpty)))
              .as[JsObject]),
            methodCallId = invocation.invocation.methodCallId),
          processingContext = createdResults._2)
        val emailSetCall: SMono[InvocationWithContext] = request.implicitEmailSetRequest(createdResults._1.resolveMessageId)
          .fold(e => SMono.error(e),
            maybeEmailSetRequest => maybeEmailSetRequest.map(emailSetRequest =>
                emailSetMethod.doProcess(
                  capabilities = capabilities,
                  invocation = invocation.copy(processingContext = createdResults._2),
                  mailboxSession = mailboxSession,
                  request = emailSetRequest))
              .getOrElse(SMono.empty))

        SFlux.concat(SMono.just(explicitInvocation), emailSetCall)
      })

  /**
   * Sent mails cannot be canceled and EmailSubmission storage is not implemented: neither update nor destroy can succeed.
   * Targets are resolved with the context recorded after the creates: submissions created by this very call are known
   * (and already sent); any other id is unknown.
   */
  private def notUpdated(targets: Seq[UnparsedEmailSubmissionId], creationResults: CreationResults,
                         processingContext: ProcessingContext): Map[UnparsedEmailSubmissionId, SetError] =
    SetTargetResolver.updates(targets.map(_ -> ()), EmailSubmissionSetMethod.targetKeys, processingContext)
      .map(target => target.errorKey -> target.resolution.fold(invalidTarget, _ =>
        if (creationResults.isCreated(target.errorKey)) {
          SetError(EmailSubmissionSetMethod.cannotUnsend,
            SetErrorDescription(s"EmailSubmission ${target.errorKey.id.value} was already sent and can no longer be canceled"), None)
        } else {
          notFound(target.errorKey)
        }))
      .toMap

  private def notDestroyed(targets: Seq[UnparsedEmailSubmissionId], creationResults: CreationResults,
                           processingContext: ProcessingContext): Map[UnparsedEmailSubmissionId, SetError] =
    SetTargetResolver.destroys(targets, EmailSubmissionSetMethod.targetKeys, processingContext)
      .map(target => target.errorKey -> target.resolution.fold(invalidTarget, _ =>
        if (creationResults.isCreated(target.errorKey)) {
          SetError.forbidden(SetErrorDescription(s"EmailSubmission ${target.errorKey.id.value} cannot be destroyed as EmailSubmissions are not stored"))
        } else {
          notFound(target.errorKey)
        }))
      .toMap

  private def invalidTarget(e: Throwable): SetError = {
    LOGGER.info("EmailSubmission/set target is invalid: {}", e.getMessage)
    SetError.invalidArguments(SetErrorDescription(e.getMessage))
  }

  private def notFound(id: UnparsedEmailSubmissionId): SetError =
    SetError.notFound(SetErrorDescription(s"EmailSubmission ${id.id.value} was not found"))

  override def getRequest(mailboxSession: MailboxSession, invocation: Invocation): Either[Exception, EmailSubmissionSetRequest] =
    serializer.deserializeEmailSubmissionSetRequest(invocation.arguments.value)
      .asEitherRequest
      .flatMap(_.validate(configuration))

  private def create(request: EmailSubmissionSetRequest,
                     session: MailboxSession,
                     processingContext: ProcessingContext): SMono[(CreationResults, ProcessingContext)] =
    SFlux.fromIterable(
      request.create
        .getOrElse(Map.empty)
        .view)
      .fold[SMono[(CreationResults, ProcessingContext)]](SMono.just((CreationResults(Vector.empty), processingContext))) {
        (acc: SMono[(CreationResults, ProcessingContext)], elem: (EmailSubmissionCreationId, JsObject)) => {
          val (emailSubmissionCreationId, jsObject) = elem
          acc.flatMap {
            case (creationResults, processingContext) =>
              createSubmission(session, emailSubmissionCreationId, jsObject, processingContext)
                .map {
                  case (created, updatedProcessingContext) => CreationResults(creationResults.created :+ created) -> updatedProcessingContext
                }
              .switchIfEmpty(SMono.error(new RuntimeException("I should not be empty")))
          }.cache()
        }
      }
      .flatMap(x => x)

  private def createSubmission(mailboxSession: MailboxSession,
                            emailSubmissionCreationId: EmailSubmissionCreationId,
                            jsObject: JsObject,
                            processingContext: ProcessingContext): SMono[(CreationResult, ProcessingContext)] =
    parseCreate(jsObject)
      .fold(e => SMono.error(e), sendEmail(mailboxSession, _))
      .map {
        case (creationResponse, messageId) =>
          CreationSuccess(emailSubmissionCreationId, creationResponse, messageId) ->
            recordCreationIdInProcessingContext(emailSubmissionCreationId, processingContext, creationResponse.id)
      }
      .onErrorResume(e => SMono.just((CreationFailure(emailSubmissionCreationId, e), processingContext)))

  private def parseCreate(jsObject: JsObject): Either[EmailSubmissionCreationParseException, EmailSubmissionCreationRequest] =
    EmailSubmissionCreationRequest.validateProperties(jsObject)
      .flatMap(validJsObject => Json.fromJson(validJsObject)(serializer.emailSubmissionCreationRequestReads) match {
        case JsSuccess(creationRequest, _) => Right(creationRequest)
        case JsError(errors) => Left(EmailSubmissionCreationParseException(emailSubmissionSetError(errors)))
      })

  private def emailSubmissionSetError(errors: collection.Seq[(JsPath, collection.Seq[JsonValidationError])]): SetError =
    errors.head match {
      case (path, _) if path == JsPath \ "emailId" =>
        SetError.invalidProperties(SetErrorDescription(standardErrorMessage(errors)), Some(Properties("emailId")))
      case _ => standardError(errors)
    }

  private def sendEmail(mailboxSession: MailboxSession,
                        request: EmailSubmissionCreationRequest): SMono[(EmailSubmissionCreationResponse, MessageId)] =
    for {
      _ <- validateIdentity(mailboxSession, request.identityId)
      message <- SFlux(messageIdManager.getMessagesReactive(List(request.emailId).asJava, FetchGroup.FULL_CONTENT, mailboxSession))
        .next
        .switchIfEmpty(SMono.error(MessageNotFoundException(request.emailId)))
      submissionId = EmailSubmissionId.generate
      message <- SMono.fromTry(toMimeMessage(submissionId.value, message))
      _ <- validateMimeMessages(message)
      _ <- EmailSubmissionSetMethod.discloseDelegatee(delegatedSendAs, usersRepository, mailboxSession)(message)
      envelope <- SMono.fromTry(resolveEnvelope(message, request.envelope))
      _ <- validate(mailboxSession)(message, envelope)
      _ <- SMono.fromTry(validateFromParameters(envelope.mailFrom.parameters))
      delay <- SMono.fromTry(retrieveDelay(envelope.mailFrom.parameters))
      _ <- SMono.fromTry(validateDelay(delay))
      _ <- validateRcptTo(envelope.rcptTo)

      mail = {
        val mailImpl = MailImpl.builder()
          .name(submissionId.value)
          .addRecipients(envelope.rcptTo.map(_.email).asJava)
          .sender(envelope.mailFrom.email)
          .addAttribute(new Attribute(Mail.JMAP_AUTH_USER, AttributeValue.of(mailboxSession.getUser.asString())))
          .build()
        mailImpl.setMessageNoCopy(message)
        mailImpl
      }
      _ <- applyValidations(mail, mailboxSession)
      _ <- enqueue(mail, delay, mailboxSession)
        .`then`(SMono.just(submissionId))
      sendAt = UTCDate(ZonedDateTime.now(clock).plus(delay))
    } yield {
      EmailSubmissionCreationResponse(submissionId, sendAt) -> request.emailId
    }

  // A missing identityId is tolerated unless the compatibility property is disabled, as some clients omit it
  private def validateIdentity(mailboxSession: MailboxSession, maybeIdentityId: Option[Id]): SMono[Option[Identity]] =
    maybeIdentityId match {
      case Some(id) => UnparsedIdentityId(id).validate
        .fold(_ => SMono.empty[Identity],
          identityId => identityResolver.resolveIdentityId(identityId, mailboxSession).flatMap(SMono.justOrEmpty(_)))
        .switchIfEmpty(SMono.error(IdentityNotFoundException("The identity to be used cannot be found")))
        .map(Option(_))
      case None if missingIdentityCompatibility => SMono.just(None)
      case None => SMono.error(IdentityNotFoundException("Missing 'identityId' property"))
    }

  private def missingIdentityCompatibility: Boolean =
    Option(System.getProperty(EmailSubmissionSetMethod.MISSING_IDENTITY_COMPATIBILITY_PROPERTY)).forall(_.toBoolean)

  /**
   * Runs the pluggable validations against the mail about to be spooled. The first rejection wins,
   * subsequent validations are not evaluated. As the mail holds the message content, it needs
   * disposing whenever it does not reach the queue.
   */
  private def applyValidations(mail: Mail, mailboxSession: MailboxSession): SMono[Mail] =
    SFlux.fromIterable(validations)
      .concatMap(_.validate(mail, mailboxSession))
      .filter(_.isDefined)
      .map(_.get)
      .next()
      .flatMap[Mail](setError => SMono.error(EmailSubmissionSetValidationException(setError)))
      .switchIfEmpty(SMono.just(mail))
      .onErrorResume(e => SMono.fromCallable(() => LifecycleUtil.dispose(mail))
        .subscribeOn(Schedulers.boundedElastic())
        .`then`(SMono.error(e)))

  private def enqueue(mail: Mail, delay: Duration, mailboxSession: MailboxSession): SMono[Unit] =
    (delay match {
      case d if d.isNegative || d.isZero => SMono(queue.enqueueReactive(mail))
        .`then`(SMono(ReactorUtils.logAsMono(() => AuditTrail.entry
          .username(() => mailboxSession.getUser.asString())
          .protocol("JMAP")
          .action("EmailSubmission")
          .parameters(() => ImmutableMap.of("mailId", mail.getName,
            "mimeMessageId", Option(mail.getMessage)
              .flatMap(message => Option(message.getMessageID))
              .getOrElse(""),
            "sender", mail.getMaybeSender.asString,
            "recipients", StringUtils.join(mail.getRecipients),
            "size", mail.getMessageSize.toString,
            "loggedInUser", mailboxSession.getLoggedInUser.toScala
              .map(_.asString())
              .getOrElse("")))
          .log("JMAP mail spooled."))))
      case _ => SMono(queue.enqueueReactive(mail, delay))
        .`then`(SMono(ReactorUtils.logAsMono(() => AuditTrail.entry
          .username(() => mailboxSession.getUser.asString())
          .protocol("JMAP")
          .action("EmailSubmission")
          .parameters(() => ImmutableMap.of("mailId", mail.getName,
            "mimeMessageId", Option(mail.getMessage)
              .flatMap(message => Option(message.getMessageID))
              .getOrElse(""),
            "size", mail.getMessageSize.toString,
            "sender", mail.getMaybeSender.asString,
            "recipients", StringUtils.join(mail.getRecipients),
            "holdFor", delay.toString,
            "loggedInUser", mailboxSession.getLoggedInUser.toScala
              .map(_.asString())
              .getOrElse("")))
          .log("JMAP mail spooled."))))
    }).`then`(SMono.fromCallable(() => LifecycleUtil.dispose(mail)).subscribeOn(Schedulers.boundedElastic()))

  private def retrieveDelay(mailParameters: Option[Map[ParameterName, Option[ParameterValue]]]): Try[Duration] =
    mailParameters match {
      case None => Success(NO_DELAY)
      case Some(aMap) if aMap.contains(ParameterName.holdFor) =>
        aMap(ParameterName.holdFor).map(paramValue => Try(Duration.ofSeconds(paramValue.value.toLong)))
          .getOrElse(Success(NO_DELAY))
      case Some(aMap) if aMap.contains(ParameterName.holdUntil) =>
        aMap(ParameterName.holdUntil).map(paramValue => Try(Duration.between(LocalDateTime.now(clock), LocalDateTime.parse(paramValue.value, formatter))))
          .getOrElse(Success(NO_DELAY))
      case _ => Success(NO_DELAY)
    }


  def validateDelay(delay: Duration): Try[Duration] =
    if (delay.getSeconds < 0 || delay.getSeconds > SubmissionCapabilityFactory.maximumDelays.getSeconds) {
      Failure(InvalidDelayException("Invalid delayed time!"))
    } else if (!delay.isZero && !supportsDelaySends) {
      Failure(InvalidDelayException("Delayed sends are not supported"))
    } else {
      Success(delay)
    }

  def validateMimeMessages(mimeMessage: MimeMessage): SMono[MimeMessage] =
    EmailSubmissionSetMethod.validateFromHeader(mimeMessage)
      .flatMap(validateMailAddressHeaderMimeMessage)

  private def validateMailAddressHeaderMimeMessage(mimeMessage: MimeMessage): SMono[MimeMessage] =
    SFlux.fromIterable(Map(
        "to" -> readAddresses(mimeMessage, "to", "To", () => mimeMessage.getRecipients(RecipientType.TO)),
        "cc" -> readAddresses(mimeMessage, "cc", "Cc", () => mimeMessage.getRecipients(RecipientType.CC)),
        "bcc" -> readAddresses(mimeMessage, "bcc", "Bcc", () => mimeMessage.getRecipients(RecipientType.BCC)),
        "from" -> readAddresses(mimeMessage, "from", "From", () => mimeMessage.getFrom),
        "sender" -> readAddresses(mimeMessage, "sender", "Sender", () => Option(mimeMessage.getSender).toArray),
        "replyTo" -> readAddresses(mimeMessage, "replyTo", "Reply-To", () => mimeMessage.getReplyTo)))
      .doOnNext { case (headerName, addresses) => addresses.foreach(address => validateMailAddress(headerName, address)) }
      .thenEmpty(SMono.empty)
      .`then`(SMono.just(mimeMessage))

  // A header jakarta.mail cannot parse (e.g. a non-ASCII address) is a client error naming the faulty address, not a server failure
  private def readAddresses(mimeMessage: MimeMessage, headerName: String, rawHeaderName: String, read: () => Array[Address]): List[Address] =
    Try(read()) match {
      case Success(addresses) => Option(addresses).toList.flatten
      case Failure(e: AddressException) =>
        val rawHeader: String = Option(mimeMessage.getHeader(rawHeaderName, ",")).getOrElse("")
        val faultyAddress: String = Try(AddressHelper.readMailboxes(rawHeader).toList).getOrElse(List())
          .find(address => Try(address.validate()).isFailure)
          .map(_.getAddress)
          .getOrElse(rawHeader)
        throw new IllegalArgumentException(s"Invalid mail address: $faultyAddress in $headerName header", e)
      case Failure(e) => throw e
    }

  private def validateMailAddress(headName: String, address: Address): MailAddress =
    Try(new MailAddress(asString(address))) match {
      case Success(mailAddress) => mailAddress
      case Failure(_) => throw new IllegalArgumentException(s"Invalid mail address: $address in $headName header")
    }

  private def asString(address: Address): String = address match {
    case a: InternetAddress => a.getAddress
    case _ => address.toString
  }

  def validateRcptTo(recipients: List[EmailSubmissionAddress]): SMono[List[EmailSubmissionAddress]] =
    SFlux.fromIterable(recipients)
      .filter(validateRecipient)
      .collectSeq()
      .flatMap(recipientsList => {
        if (recipientsList.length != recipients.length) {
          SMono.just(Failure(new IllegalArgumentException("Some recipients have invalid delay parameters")))
        } else {
          SMono.just(Success(recipientsList.toList))
        }
      }).handle[List[EmailSubmissionAddress]]((aTry, sink) => {
        aTry match {
          case Success(recipient) => sink.next(recipient)
          case Failure(ex) => sink.error(ex)
        }
      })

  private def validateRecipient(recipient: EmailSubmissionAddress): Boolean =
    recipient.parameters.isEmpty || !(recipient.parameters.get.contains(ParameterName.holdFor) || recipient.parameters.get.contains(ParameterName.holdUntil))

  def validateFromParameters(mailParameters: Option[Map[ParameterName, Option[ParameterValue]]]): Try[Option[Map[ParameterName, Option[ParameterValue]]]] = {
    val keySet: Set[ParameterName] = mailParameters.getOrElse(Map()).keySet
    val invalidEntries = keySet -- VALID_PARAMETER_NAME_SET
    if (invalidEntries.isEmpty) {
      if (invalidFutureReleaseParameter(keySet)) {
        Failure(new IllegalArgumentException("Can't specify holdFor and holdUntil simultaneously"))
      } else {
        Success(mailParameters)
      }
    } else {
      Failure(new IllegalArgumentException("Unsupported parameterName"))
    }
  }

  private def invalidFutureReleaseParameter(keySet: Set[ParameterName]) =
    keySet.contains(ParameterName.holdFor) && keySet.contains(ParameterName.holdUntil)

  private def addresses(field: Option[String]): List[InternetAddress] =
    field.toList.flatMap(value => AddressFields.parse(value).asScala)

  private def toMimeMessage(name: String, message: MessageResult): Try[MimeMessageWrapper] = {
    val source = MessageMimeMessageSource(name, message)
    // if MimeMessageCopyOnWriteProxy throws an error in the constructor we
    // have to manually care disposing our source.
    Try(new MimeMessageWrapper(source))
      .recover(e => {
        LifecycleUtil.dispose(source)
        throw e
      })
  }

  // The From field defaults to the Sender field, as for MimeMessage::getFrom
  private def validate(session: MailboxSession)(mimeMessage: MimeMessage, envelope: Envelope): SMono[MimeMessage] =
    EmailSubmissionSetMethod.validateHeaderFields(mimeMessage)
      .flatMap(_ => validateSenderFields(session)(mimeMessage, envelope))

  private def validateSenderFields(session: MailboxSession)(mimeMessage: MimeMessage, envelope: Envelope): SMono[MimeMessage] =
    SFlux.fromIterable(addresses(Option(mimeMessage.getHeader("Sender", null))).map("sender" -> _) ++
        addresses(Option(mimeMessage.getHeader("From", ",")).orElse(Option(mimeMessage.getHeader("Sender", null)))).map("from" -> _))
      .map { case (header, address) => header -> address.asInstanceOf[InternetAddress].getAddress }
      .filterWhen({
        case ("sender", address) if isLoggedInUser(session, address) => SMono.just(false)
        case (_, address) =>
          SMono.fromPublisher(canSendFrom.userCanSendFromReactive(session.getUser, Username.fromMailAddress(new MailAddress(address))))
            .map(Boolean.unbox(_)).map(!_)
      }, Queues.SMALL_BUFFER_SIZE)
      .collectSeq()
      .flatMap(forbiddenHeaders => {
        if (forbiddenHeaders.nonEmpty) {
          SMono.just(Failure(ForbiddenFromException(forbiddenHeaders.map(_._2).toList,
            Properties.toProperties(forbiddenHeaders.map(_._1).toSet))))
        } else if (envelope.rcptTo.isEmpty) {
          SMono.just(Failure(NoRecipientException()))
        } else {
          SMono.fromPublisher(canSendFrom.userCanSendFromReactive(session.getUser, Username.fromMailAddress(envelope.mailFrom.email)))
            .filter(bool => bool.equals(false))
            .map(_ => Failure(ForbiddenMailFromException(envelope.mailFrom.email.asString)))
            .switchIfEmpty(SMono.just(Success(mimeMessage)))
        }
      })
      .handle[MimeMessage]((aTry, sink) => {
        aTry match {
          case Success(mimeMessage) => sink.next(mimeMessage)
          case Failure(ex) => sink.error(ex)
        }
      })

  // Upon delegation, the user who authenticated may disclose itself in Sender (RFC 5322 section 3.6.2)
  private def isLoggedInUser(session: MailboxSession, address: String): Boolean =
    session.getLoggedInUser.toScala.exists(loggedInUser => EmailSubmissionSetMethod.names(usersRepository, address, loggedInUser))

  private def resolveEnvelope(mimeMessage: MimeMessage, maybeEnvelope: Option[Envelope]): Try[Envelope] =
    maybeEnvelope.map(Success(_)).getOrElse(extractEnvelope(mimeMessage))

  private def extractEnvelope(mimeMessage: MimeMessage): Try[Envelope] = {
    val to: List[Address] = Option(mimeMessage.getRecipients(RecipientType.TO)).toList.flatten
    val cc: List[Address] = Option(mimeMessage.getRecipients(RecipientType.CC)).toList.flatten
    val bcc: List[Address] = Option(mimeMessage.getRecipients(RecipientType.BCC)).toList.flatten
    for {
      mailFrom <- Option(mimeMessage.getFrom).toList.flatten
        .headOption
        .map(_.asInstanceOf[InternetAddress].getAddress)
        .map(s => Try(new MailAddress(s)))
        .getOrElse(Failure(new IllegalArgumentException("Implicit envelope detection requires a from field")))
        .map(EmailSubmissionAddress(_))
      rcptTo <- (to ++ cc ++ bcc)
        .map(_.asInstanceOf[InternetAddress].getAddress)
        .map(s => Try(new MailAddress(s)))
        .sequence
    } yield {
      Envelope(mailFrom, rcptTo.map(EmailSubmissionAddress(_)))
    }
  }

  private def recordCreationIdInProcessingContext(emailSubmissionCreationId: EmailSubmissionCreationId,
                                                  processingContext: ProcessingContext,
                                                  emailSubmissionId: EmailSubmissionId): ProcessingContext =
    processingContext.recordCreatedId(ClientId(emailSubmissionCreationId.id), ServerId(emailSubmissionId.value))
}
