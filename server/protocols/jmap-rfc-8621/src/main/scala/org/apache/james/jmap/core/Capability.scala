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

package org.apache.james.jmap.core

import java.net.{URI, URL}
import java.time.format.DateTimeFormatter
import java.time.{Clock, Duration, ZoneId}

import eu.timepit.refined
import eu.timepit.refined.api.Refined
import eu.timepit.refined.auto._
import eu.timepit.refined.collection.NonEmpty
import eu.timepit.refined.string.Uri
import org.apache.james.core.Username
import org.apache.james.jmap.core.CapabilityIdentifier.{CapabilityIdentifier, EMAIL_SUBMISSION, JAMES_DELEGATION, JAMES_IDENTITY_SORTORDER, JAMES_QUOTA, JAMES_SHARES, JMAP_CORE, JMAP_MAIL, JMAP_MDN, JMAP_QUOTA, JMAP_VACATION_RESPONSE, JMAP_WEBPUSH_VAPID, JMAP_WEBSOCKET}
import org.apache.james.jmap.core.CoreCapabilityProperties.CollationAlgorithm
import org.apache.james.jmap.core.MailCapability.EmailQuerySortOption
import org.apache.james.jmap.core.SubmissionCapabilityFactory.maximumDelays
import org.apache.james.jmap.core.UnsignedInt.{UnsignedInt, UnsignedIntConstraint}
import org.apache.james.jmap.json.ResponseSerializer
import org.apache.james.util.Size
import org.reactivestreams.Publisher
import play.api.libs.json.{JsObject, Json}
import reactor.core.scala.publisher.SMono
import reactor.netty.http.server.HttpServerRequest

import scala.util.{Failure, Success, Try}

sealed trait CapabilityValidationException extends IllegalArgumentException
case class MissingCapabilityException(description: String) extends CapabilityValidationException

object CapabilityIdentifier {
  type CapabilityIdentifier = String Refined Uri

  def parse(string: String): Either[IllegalArgumentException, CapabilityIdentifier] =
    refined.refineV[Uri](string) match {
      case Right(value) => Right(value)
      case Left(error) => Left(new IllegalArgumentException(error))
    }

  val JMAP_CORE: CapabilityIdentifier = "urn:ietf:params:jmap:core"
  val JMAP_MAIL: CapabilityIdentifier = "urn:ietf:params:jmap:mail"
  val JMAP_VACATION_RESPONSE: CapabilityIdentifier = "urn:ietf:params:jmap:vacationresponse"
  val EMAIL_SUBMISSION: CapabilityIdentifier = "urn:ietf:params:jmap:submission"
  val JMAP_WEBSOCKET: CapabilityIdentifier = "urn:ietf:params:jmap:websocket"
  val JMAP_WEBPUSH_VAPID: CapabilityIdentifier = "urn:ietf:params:jmap:webpush-vapid"
  val JAMES_QUOTA: CapabilityIdentifier = "urn:apache:james:params:jmap:mail:quota"
  val JMAP_QUOTA: CapabilityIdentifier = "urn:ietf:params:jmap:quota"
  val JAMES_SHARES: CapabilityIdentifier = "urn:apache:james:params:jmap:mail:shares"
  val JAMES_IDENTITY_SORTORDER: CapabilityIdentifier = "urn:apache:james:params:jmap:mail:identity:sortorder"
  val JAMES_DELEGATION: CapabilityIdentifier = "urn:apache:james:params:jmap:delegation"
  val JMAP_MDN: CapabilityIdentifier = "urn:ietf:params:jmap:mdn"
}

trait CapabilityProperties {
  def jsonify(): JsObject
}

trait Capability {
  // parameterless: Scala 3 forbids a val/case-class-param to override an empty-paren def (E164)
  def identifier: CapabilityIdentifier
  def properties: CapabilityProperties
}

object UrlPrefixes {
  private val JMAP_PREFIX_HEADER: String = "X-JMAP-PREFIX"
  private val JMAP_WEBSOCKET_PREFIX_HEADER: String = "X-JMAP-WEBSOCKET-PREFIX"

  def from(jmapRfc8621Configuration: JmapRfc8621Configuration, request: HttpServerRequest): UrlPrefixes =
    if (jmapRfc8621Configuration.dynamicJmapPrefixResolutionEnabled) {
      UrlPrefixes(
        safeURL(request.requestHeaders().get(JMAP_PREFIX_HEADER))
          .map(_.toURI)
          .getOrElse(new URI(jmapRfc8621Configuration.urlPrefixString)),
        safeURI(request.requestHeaders().get(JMAP_WEBSOCKET_PREFIX_HEADER))
          .getOrElse(new URI(jmapRfc8621Configuration.websocketPrefixString)))
    } else {
      jmapRfc8621Configuration.urlPrefixes()
    }

  private def safeURI(string: String): Option[URI] = Option(string).flatMap(s => Try(new URI(s)).toOption)

  private def safeURL(string: String): Option[URL] = Option(string).flatMap(s => Try(new URI(s).toURL).toOption)
}

final case class UrlPrefixes(httpUrlPrefix: URI, webSocketURLPrefix: URI)

trait CapabilityFactory {
  def create(urlPrefixes: UrlPrefixes, username: Username): Capability

  def createReactive(urlPrefixes: UrlPrefixes, username: Username): Publisher[Capability] =
    SMono.fromCallable(() => create(urlPrefixes, username))

  def id(): CapabilityIdentifier
}

final case class CoreCapability(properties: CoreCapabilityProperties,
                                identifier: CapabilityIdentifier = JMAP_CORE) extends Capability

final case class CoreCapabilityFactory(configration: JmapRfc8621Configuration) extends CapabilityFactory {
  override def id(): CapabilityIdentifier = JMAP_CORE

  override def create(urlPrefixes: UrlPrefixes, username: Username): Capability = CoreCapability(CoreCapabilityProperties(
    configration.maxUploadSize,
    MaxConcurrentUpload(4L),
    MaxSizeRequest(10_000_000L), // See MaxSizeRequest.DEFAULT compile-time refinement only works with literals
    MaxConcurrentRequests(4L),
    MaxCallsInRequest(16L), // See MaxCallsInRequest.DEFAULT compile-time refinement only works with literals
    configration.maxObjectsInGet,
    configration.maxObjectsInSet,
    collationAlgorithms = List("i;unicode-casemap")))
}

case class WebSocketCapability(properties: WebSocketCapabilityProperties, identifier: CapabilityIdentifier = JMAP_WEBSOCKET) extends Capability

case object WebSocketCapabilityFactory extends CapabilityFactory {
  override def id(): CapabilityIdentifier = JMAP_WEBSOCKET

  override def create(urlPrefixes: UrlPrefixes, username: Username): Capability = WebSocketCapability(
    WebSocketCapabilityProperties(SupportsPush(true), new URI(urlPrefixes.webSocketURLPrefix.toString + "/jmap/ws")))
}

case class WebPushVapidCapability(properties: WebPushVapidCapabilityProperties, identifier: CapabilityIdentifier = JMAP_WEBPUSH_VAPID) extends Capability

/**
 * RFC 9749: tells clients the key that authenticates the Web Push requests of this server. Only advertised when
 * Web Push is enabled and a VAPID key pair is configured.
 */
case class WebPushVapidCapabilityFactory(configuration: JmapRfc8621Configuration) extends CapabilityFactory {
  override def id(): CapabilityIdentifier = JMAP_WEBPUSH_VAPID

  override def create(urlPrefixes: UrlPrefixes, username: Username): Capability =
    capability().getOrElse(throw new IllegalStateException("Web Push is disabled, or no VAPID key pair is configured"))

  override def createReactive(urlPrefixes: UrlPrefixes, username: Username): Publisher[Capability] =
    capability().map(SMono.just[Capability]).getOrElse(SMono.empty[Capability])

  private def capability(): Option[Capability] = configuration.advertisedVapid
    .map(vapid => WebPushVapidCapability(WebPushVapidCapabilityProperties(vapid.applicationServerKey)))
}

object MaxSizeUpload {
  def of(size: Size): Try[MaxSizeUpload] = refined.refineV[UnsignedIntConstraint](size.asBytes()) match {
    case Right(value) => Success(MaxSizeUpload(value))
    case Left(error) => Failure(new NumberFormatException(error))
  }
}

case class MaxSizeUpload(value: UnsignedInt)
case class MaxConcurrentUpload(value: UnsignedInt)

object MaxSizeRequest {
  val DEFAULT: Long = 10_000_000L
}
object MaxCallsInRequest {
  val DEFAULT: Long = 16L
}

case class MaxSizeRequest(value: UnsignedInt)
case class MaxConcurrentRequests(value: UnsignedInt)
case class MaxCallsInRequest(value: UnsignedInt)
case class MaxObjectsInGet(value: UnsignedInt)
case class MaxObjectsInSet(value: UnsignedInt)

object CoreCapabilityProperties {
  type CollationAlgorithm = String Refined NonEmpty
}

final case class CoreCapabilityProperties(maxSizeUpload: MaxSizeUpload,
                                          maxConcurrentUpload: MaxConcurrentUpload,
                                          maxSizeRequest: MaxSizeRequest,
                                          maxConcurrentRequests: MaxConcurrentRequests,
                                          maxCallsInRequest: MaxCallsInRequest,
                                          maxObjectsInGet: MaxObjectsInGet,
                                          maxObjectsInSet: MaxObjectsInSet,
                                          collationAlgorithms: List[CollationAlgorithm]) extends CapabilityProperties {
  override def jsonify(): JsObject = ResponseSerializer.coreCapabilityWrites.writes(this)
}

final case class WebSocketCapabilityProperties(supportsPush: SupportsPush,
                                               url: URI) extends CapabilityProperties {
  override def jsonify(): JsObject = ResponseSerializer.webSocketPropertiesWrites.writes(this)
}

final case class WebPushVapidCapabilityProperties(applicationServerKey: String) extends CapabilityProperties {
  override def jsonify(): JsObject = ResponseSerializer.webPushVapidPropertiesWrites.writes(this)
}

final case class SupportsPush(value: Boolean) extends AnyVal
final case class MaxDelayedSend(value: Int) extends AnyVal
final case class EhloName(value: String) extends AnyVal
final case class EhloArg(value: String) extends AnyVal
final case class EhloArgs(values: List[EhloArg]) extends AnyVal

final case class SubmissionCapability(identifier: CapabilityIdentifier = EMAIL_SUBMISSION,
                                      properties: SubmissionProperties) extends Capability

case object SubmissionCapabilityFactory {
  val maximumDelays = Duration.ofDays(1)
}

final case class SubmissionCapabilityFactory(clock: Clock, supportsDelaySends: Boolean) extends CapabilityFactory {
  override def id(): CapabilityIdentifier = EMAIL_SUBMISSION

  override def create(urlPrefixes: UrlPrefixes, username: Username): Capability =
    if (supportsDelaySends) {
      advertiseDelaySendSupport
    } else {
      advertiseNoDelaySendSupport
    }

  private def advertiseDelaySendSupport = {
    val dateAsString = DateTimeFormatter.ISO_INSTANT.withZone(ZoneId.of("UTC")).format(clock.instant().plus(maximumDelays))

    SubmissionCapability(EMAIL_SUBMISSION,
      SubmissionProperties(MaxDelayedSend(maximumDelays.toSeconds.toInt),
        Map(EhloName("FUTURERELEASE") -> EhloArgs(List(EhloArg(maximumDelays.toSeconds.toString()), EhloArg(dateAsString))))))
  }

  private def advertiseNoDelaySendSupport =
    SubmissionCapability(EMAIL_SUBMISSION,
      SubmissionProperties(MaxDelayedSend(0),
        Map()))

  def create(maxDelayedSend: MaxDelayedSend, submissionExtensions: Map[EhloName, EhloArgs]): Capability =
    SubmissionCapability(EMAIL_SUBMISSION, SubmissionProperties(maxDelayedSend, submissionExtensions))
}

final case class SubmissionProperties(maxDelayedSend: MaxDelayedSend = MaxDelayedSend(maximumDelays.toSeconds.toInt),
                                      submissionExtensions: Map[EhloName, EhloArgs]) extends CapabilityProperties {
  override def jsonify(): JsObject = ResponseSerializer.submissionPropertiesWrites.writes(this)
}

object MailCapability {
  type EmailQuerySortOption = String Refined NonEmpty
}

final case class MailCapability(properties: MailCapabilityProperties,
                                identifier: CapabilityIdentifier = JMAP_MAIL) extends Capability

case class MailCapabilityFactory(configuration: JmapRfc8621Configuration) extends CapabilityFactory {
  override def id(): CapabilityIdentifier = JMAP_MAIL

  override def create(urlPrefixes: UrlPrefixes, username: Username): Capability = MailCapability(MailCapabilityProperties(
    MaxMailboxesPerEmail(Some(10_000_000L)),
    MaxMailboxDepth(None),
    MaxSizeMailboxName(200L),
    configuration.maxSizeAttachmentsPerEmail,
    emailQuerySortOptions = List("receivedAt", "sentAt", "size", "from", "to", "subject"),
    MayCreateTopLevelMailbox(true)))
}


object MaxSizeAttachmentsPerEmail {
  def of(size: Size): Try[MaxSizeAttachmentsPerEmail] = refined.refineV[UnsignedIntConstraint](size.asBytes()) match {
    case Right(value) => Success(MaxSizeAttachmentsPerEmail(value))
    case Left(error) => Failure(new NumberFormatException(error))
  }
}

case class MaxMailboxesPerEmail(value: Option[UnsignedInt])
case class MaxMailboxDepth(value: Option[UnsignedInt])
case class MaxSizeMailboxName(value: UnsignedInt)
case class MaxSizeAttachmentsPerEmail(value: UnsignedInt) {
  def asLong()= value.value
}

object JmapUploadQuotaLimit {
  def of(size: Size): Try[JmapUploadQuotaLimit] = refined.refineV[UnsignedIntConstraint](size.asBytes()) match {
    case Right(value) => Success(JmapUploadQuotaLimit(value))
    case Left(error) => Failure(new NumberFormatException(error))
  }
}

case class JmapUploadQuotaLimit(value: UnsignedInt) {
  def asLong(): Long = value.value
}
case class JmapEmailGetFullMaxSize(value: UnsignedInt) {
  def asLong(): Long = value.value
}

case class JmapUploadQuotaReadRepairProbability(value: Float)
case class MayCreateTopLevelMailbox(value: Boolean) extends AnyVal

final case class MailCapabilityProperties(maxMailboxesPerEmail: MaxMailboxesPerEmail,
                                          maxMailboxDepth: MaxMailboxDepth,
                                          maxSizeMailboxName: MaxSizeMailboxName,
                                          maxSizeAttachmentsPerEmail: MaxSizeAttachmentsPerEmail,
                                          emailQuerySortOptions: List[EmailQuerySortOption],
                                          mayCreateTopLevelMailbox: MayCreateTopLevelMailbox) extends CapabilityProperties {
  override def jsonify(): JsObject = ResponseSerializer.mailCapabilityWrites.writes(this)
}

final case class QuotaCapabilityProperties() extends CapabilityProperties {
  override def jsonify(): JsObject = Json.obj()
}

final case class QuotaCapability(properties: QuotaCapabilityProperties = QuotaCapabilityProperties(),
                                 identifier: CapabilityIdentifier = JAMES_QUOTA) extends Capability

case object QuotaCapabilityFactory extends CapabilityFactory {
  override def id(): CapabilityIdentifier = JAMES_QUOTA

  override def create(urlPrefixes: UrlPrefixes, username: Username): Capability = QuotaCapability()
}

final case class IdentitySortOrderCapabilityProperties() extends CapabilityProperties {
  override def jsonify(): JsObject = Json.obj()
}

final case class IdentitySortOrderCapability(properties: IdentitySortOrderCapabilityProperties = IdentitySortOrderCapabilityProperties(),
                                             identifier: CapabilityIdentifier = JAMES_IDENTITY_SORTORDER) extends Capability

case object IdentitySortOrderCapabilityFactory extends CapabilityFactory {
  override def id(): CapabilityIdentifier = JAMES_IDENTITY_SORTORDER

  override def create(urlPrefixes: UrlPrefixes, username: Username): Capability = IdentitySortOrderCapability()
}

// sendAsSupported: a delegator can restrict a delegatee to sending on behalf of them (Delegate sendAs)
final case class DelegationCapabilityProperties() extends CapabilityProperties {
  override def jsonify(): JsObject = Json.obj("sendAsSupported" -> true)
}

final case class DelegationCapability(properties: DelegationCapabilityProperties = DelegationCapabilityProperties(),
                                      identifier: CapabilityIdentifier = JAMES_DELEGATION) extends Capability

case object DelegationCapabilityFactory extends CapabilityFactory {
  override def id(): CapabilityIdentifier = JAMES_DELEGATION

  override def create(urlPrefixes: UrlPrefixes, username: Username): Capability = DelegationCapability()
}

final case class SharesCapabilityProperties() extends CapabilityProperties {
  override def jsonify(): JsObject = Json.obj("subaddressingSupported" -> true)
}

case object SharesCapabilityFactory extends CapabilityFactory {
  override def id(): CapabilityIdentifier = JAMES_SHARES

  override def create(urlPrefixes: UrlPrefixes, username: Username): Capability = SharesCapability()
}

final case class SharesCapability(properties: SharesCapabilityProperties = SharesCapabilityProperties(),
                                  identifier: CapabilityIdentifier = JAMES_SHARES) extends Capability

final case class MDNCapabilityProperties() extends CapabilityProperties {
  override def jsonify(): JsObject = Json.obj()
}

case object MDNCapabilityFactory extends CapabilityFactory {
  override def id(): CapabilityIdentifier = JMAP_MDN

  override def create(urlPrefixes: UrlPrefixes, username: Username): Capability = MDNCapability()
}

final case class MDNCapability(properties: MDNCapabilityProperties = MDNCapabilityProperties(),
                               identifier: CapabilityIdentifier = JMAP_MDN) extends Capability

final case class VacationResponseCapabilityProperties() extends CapabilityProperties {
  override def jsonify(): JsObject = Json.obj()
}

case object VacationResponseCapabilityFactory extends CapabilityFactory {
  override def id(): CapabilityIdentifier = JMAP_VACATION_RESPONSE

  override def create(urlPrefixes: UrlPrefixes, username: Username): Capability = VacationResponseCapability()
}

final case class VacationResponseCapability(properties: VacationResponseCapabilityProperties = VacationResponseCapabilityProperties(),
                                            identifier: CapabilityIdentifier = JMAP_VACATION_RESPONSE) extends Capability

final case class JmapQuotaCapability(properties: JmapQuotaCapabilityProperties = JmapQuotaCapabilityProperties(),
                                     identifier: CapabilityIdentifier = JMAP_QUOTA) extends Capability

final case class JmapQuotaCapabilityProperties() extends CapabilityProperties {
  override def jsonify(): JsObject = Json.obj()
}

case object JmapQuotaCapabilityFactory extends CapabilityFactory {
  override def id(): CapabilityIdentifier = JMAP_QUOTA

  override def create(urlPrefixes: UrlPrefixes, username: Username): Capability = JmapQuotaCapability()
}