package org.apache.james.jmap.method

import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.time.Clock

import eu.timepit.refined.auto._
import jakarta.inject.Inject
import org.apache.james.core.Username
import org.apache.james.jmap.api.model.{DeviceClientIdInvalidException, ExpireTimeInvalidException, PushSubscription, PushSubscriptionCreationRequest, PushSubscriptionExpiredTime, PushSubscriptionId, PushSubscriptionKeys, PushSubscriptionServerURL, VerificationCode}
import org.apache.james.jmap.api.pushsubscription.PushSubscriptionHelpers.isNotOutdatedSubscription
import org.apache.james.jmap.api.pushsubscription.PushSubscriptionRepository
import org.apache.james.jmap.core.SetError.SetErrorDescription
import org.apache.james.jmap.core.{JmapRfc8621Configuration, Properties, PushSubscriptionCreation, PushSubscriptionCreationId, PushSubscriptionCreationParseException, PushSubscriptionCreationResponse, PushSubscriptionSetRequest, SetError}
import org.apache.james.jmap.json.{PushSerializer, PushSubscriptionSerializer}
import org.apache.james.jmap.method.PushSubscriptionSetCreatePerformer.{CreationFailure, CreationResult, CreationResults, CreationSuccess}
import org.apache.james.jmap.pushsubscription.{Aes128gcm, ForbiddenPushServerAddressException, PushRequest, PushTTL, WebPushClient}
import org.apache.james.mailbox.MailboxSession
import org.slf4j.LoggerFactory
import play.api.libs.json.{JsObject, JsPath, Json, JsonValidationError}
import reactor.core.scala.publisher.{SFlux, SMono}

case class TooManyPushSubscriptionsException(limit: Int) extends RuntimeException(s"A user can not have more than $limit push subscriptions")

object PushSubscriptionSetCreatePerformer {
  private val LOGGER = LoggerFactory.getLogger(classOf[PushSubscriptionSetCreatePerformer])
  trait CreationResult

  case class CreationSuccess(clientId: PushSubscriptionCreationId, response: PushSubscriptionCreationResponse) extends CreationResult

  case class CreationFailure(clientId: PushSubscriptionCreationId, e: Throwable) extends CreationResult {
    def asMessageSetError: SetError = e match {
      case e: PushSubscriptionCreationParseException =>
        LOGGER.info("Failure to parse PushSubscription/set create", e)
        e.setError
      case e: ExpireTimeInvalidException =>
        LOGGER.info("Invalid time expiracy for push subscription: {}", e.getMessage)
        SetError.invalidArguments(SetErrorDescription(e.getMessage), Some(Properties("expires")))
      case e: DeviceClientIdInvalidException =>
        LOGGER.info("Invalid deviceId for push subscription: {}", e.getMessage)
        SetError.invalidArguments(SetErrorDescription(e.getMessage))
      case e@(_: ForbiddenPushServerAddressException | _: UnknownHostException) =>
        LOGGER.info("Refused push server URL in PushSubscription/set create", e)
        SetError.invalidArguments(SetErrorDescription("The push URL is not allowed"), Some(Properties("url")))
      case e: TooManyPushSubscriptionsException =>
        LOGGER.info("Refused push subscription: {}", e.getMessage)
        SetError.overQuota(SetErrorDescription(e.getMessage))
      case e: IllegalArgumentException =>
        LOGGER.info("Illegal argument in PushSubscription/set create", e)
        SetError.invalidArguments(SetErrorDescription(e.getMessage))
      case e =>
        LOGGER.error("Failed to create push subscription", e)
        SetError.serverFail(SetErrorDescription(e.getMessage))
    }
  }

  case class CreationResults(results: Seq[CreationResult]) {
    def created: Option[Map[PushSubscriptionCreationId, PushSubscriptionCreationResponse]] =
      Option(results.flatMap {
        case result: CreationSuccess => Some((result.clientId, result.response))
        case _ => None
      }.toMap)
        .filter(_.nonEmpty)

    def notCreated: Option[Map[PushSubscriptionCreationId, SetError]] = {
      Option(results.flatMap {
        case failure: CreationFailure => Some((failure.clientId, failure.asMessageSetError))
        case _ => None
      }
        .toMap)
        .filter(_.nonEmpty)
    }
  }
}

class PushSubscriptionSetCreatePerformer @Inject()(pushSubscriptionRepository: PushSubscriptionRepository,
                                                   pushSubscriptionSerializer: PushSubscriptionSerializer,
                                                   verificationCreateProcessor: PushSubscriptionSetCreateProcessor,
                                                   configuration: JmapRfc8621Configuration,
                                                   clock: Clock) {
  def create(request: PushSubscriptionSetRequest, mailboxSession: MailboxSession): SMono[CreationResults] = {
    // Destroyed once the creations are done: a client can replace a subscription in a single request
    val destroyed: Set[PushSubscriptionId] = request.destroy.getOrElse(Seq()).flatMap(_.parse.toOption).toSet
    SFlux.fromIterable(request.create.getOrElse(Map()))
      .concatMap {
        case (clientId, json) => parseCreate(json)
          .fold(e => SMono.just[CreationResult](CreationFailure(clientId, e)),
            creationRequest => create(clientId, creationRequest, destroyed, mailboxSession))
      }.collectSeq()
      .map(CreationResults)
  }

  private def parseCreate(jsObject: JsObject): Either[Exception, PushSubscriptionCreationRequest] = for {
      validJsObject <- PushSubscriptionCreation.validateProperties(jsObject)
      parsedRequest <-  pushSubscriptionSerializer.deserializePushSubscriptionCreationRequest(validJsObject).asEither
        .left.map(errors => PushSubscriptionCreationParseException(pushSubscriptionSetError(errors)))
      validatedRequest <- parsedRequest.validate
        .left.map(e => PushSubscriptionCreationParseException(SetError.invalidArguments(SetErrorDescription(e.getMessage))))
    } yield {
      validatedRequest
    }

  private def create(clientId: PushSubscriptionCreationId, request: PushSubscriptionCreationRequest, destroyed: Set[PushSubscriptionId],
                     mailboxSession: MailboxSession): SMono[CreationResult] =
    checkSubscriptionCount(mailboxSession.getUser, destroyed)
      .`then`(SMono.defer(() => SMono.fromPublisher(pushSubscriptionRepository.save(mailboxSession.getUser, request))))
      .flatMap(subscription => verificationCreateProcessor.pushVerificationToPushServer(subscription.url,
        PushVerification(subscription.id, subscription.verificationCode), request.keys)
        .onErrorResume(error =>
          SMono.fromPublisher(pushSubscriptionRepository.revoke(mailboxSession.getUser, subscription.id))
            .`then`(SMono.error(error)))
        .`then`(SMono.just(subscription)))
      .map(subscription => CreationSuccess(clientId, PushSubscriptionCreationResponse(subscription.id, showExpires(subscription.expires, request))))
      .onErrorResume(e => SMono.just[CreationResult](CreationFailure(clientId, e)))

  // Not transactional: concurrent creations can slightly exceed the limit
  private def checkSubscriptionCount(username: Username, destroyed: Set[PushSubscriptionId]): SMono[Unit] =
    SFlux.fromPublisher(pushSubscriptionRepository.list(username))
      .collectSeq()
      .flatMap(subscriptions => {
        val (active, expired) = subscriptions.partition(isNotOutdatedSubscription(_, clock))
        purge(username, expired)
          .`then`(if (active.count(subscription => !destroyed.contains(subscription.id)) >= configuration.maxPushSubscriptionsPerUser) {
            SMono.error[Unit](TooManyPushSubscriptionsException(configuration.maxPushSubscriptionsPerUser))
          } else {
            SMono.just(())
          })
      })

  // Some at a time: each deletion can read all the subscriptions of the user
  private def purge(username: Username, expired: collection.Seq[PushSubscription]): SMono[Unit] =
    SFlux.fromIterable(expired.take(configuration.maxPushSubscriptionsPerUser))
      .concatMap(subscription => SMono.fromPublisher(pushSubscriptionRepository.revoke(username, subscription.id))
        .onErrorResume(e => {
          PushSubscriptionSetCreatePerformer.LOGGER.warn("Failed to remove the expired push subscription {} of {}", subscription.id.serialise, username.asString(), e)
          SMono.empty
        }))
      .`then`()

  private def showExpires(expires: PushSubscriptionExpiredTime, request: PushSubscriptionCreationRequest): Option[PushSubscriptionExpiredTime] = request.expires match {
    case Some(requestExpires) if expires.eq(requestExpires) => None
    case _ => Some(expires)
  }

  private def pushSubscriptionSetError(errors: collection.Seq[(JsPath, collection.Seq[JsonValidationError])]): SetError = standardError(errors)
}

class PushSubscriptionSetCreateProcessor @Inject()(webPushClient: WebPushClient) {

  def pushVerificationToPushServer(pushSubscriptionServerURL: PushSubscriptionServerURL,
                                   pushVerification: PushVerification,
                                   keys: Option[PushSubscriptionKeys]): SMono[Unit] =

    SMono.fromCallable(() => Json.stringify(PushSerializer.serializePushVerification(pushVerification)).getBytes(StandardCharsets.UTF_8))
      .map(clearPayload => keys.map(keysValue => keysValue.encrypt(clearPayload)).getOrElse(clearPayload))
      .flatMap(payload => SMono.fromPublisher(webPushClient.push(pushSubscriptionServerURL, PushRequest(
        ttl = PushTTL.ONE_WEEK,
        // Without it the client cannot tell that the payload is encrypted, nor read it
        contentCoding = keys.map(_ => Aes128gcm),
        payload = payload))))
}

case class PushVerification(pushSubscriptionId: PushSubscriptionId,
                            verificationCode: VerificationCode)
