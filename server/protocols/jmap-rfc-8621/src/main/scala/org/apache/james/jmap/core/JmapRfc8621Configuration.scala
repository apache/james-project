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

import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.temporal.ChronoUnit
import java.util.{Optional, UUID}

import com.google.common.base.Preconditions
import com.google.common.collect.ImmutableList
import org.apache.commons.configuration2.Configuration
import org.apache.james.jmap.core.CapabilityIdentifier.CapabilityIdentifier
import org.apache.james.jmap.core.JmapRfc8621Configuration.{IDENTITY_MAX_ADDRESSES_DEFAULT, JMAP_EMAIL_GET_FULL_MAX_SIZE_DEFAULT, JMAP_MAX_OBJECT_IN_GET, JMAP_MAX_OBJECT_IN_SET, JMAP_UPLOAD_QUOTA_LIMIT_DEFAULT, MAX_ATTACHMENTS_PER_MAIL_DEFAULT, MAX_SIZE_ATTACHMENTS_PER_MAIL_DEFAULT, REQUEST_MAX_TOKENS_DEFAULT, REQUEST_OBJECT_MAX_KEYS_DEFAULT, SEND_MAX_RCPT_DEFAULT, UPLOAD_LIMIT_DEFAULT, WEB_PUSH_MAX_SUBSCRIPTIONS_PER_USER_DEFAULT}
import org.apache.james.jmap.pushsubscription.{PushClientConfiguration, VapidConfiguration}
import org.apache.james.rrt.api.RecipientValidator
import org.apache.james.util.{DurationParser, Size}

import scala.concurrent.duration.Duration
import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters._
import scala.jdk.OptionConverters._

object JmapConfigProperties {
  val UPLOAD_LIMIT_PROPERTY: String = "upload.max.size"
  val MAX_SIZE_ATTACHMENTS_PER_MAIL_PROPERTY: String = "max.size.attachments.per.mail"
  val MAX_ATTACHMENTS_PER_MAIL_PROPERTY: String = "max.attachments.per.mail"
  val URL_PREFIX_PROPERTY: String = "url.prefix"
  val WEBSOCKET_URL_PREFIX_PROPERTY: String = "websocket.url.prefix"
  val WEBSOCKET_PING_INTERVAL_PROPERTY: String = "websocket.ping.interval"
  val WEB_PUSH_ENABLED_PROPERTY: String = "webpush.enabled"
  val WEB_PUSH_MAX_TIMEOUT_SECONDS_PROPERTY: String = "webpush.maxTimeoutSeconds"
  val WEB_PUSH_MAX_CONNECTIONS_PROPERTY: String = "webpush.maxConnections"
  val WEB_PUSH_MAX_SUBSCRIPTIONS_PER_USER_PROPERTY: String = "webpush.max.subscriptions.per.user"
  val WEB_PUSH_PREVENT_SERVER_SIDE_REQUEST_FORGERY: String = "webpush.prevent.server.side.request.forgery"
  val WEB_PUSH_VAPID_PUBLIC_KEY_PROPERTY: String = "webpush.vapid.public.key"
  val WEB_PUSH_VAPID_PRIVATE_KEY_PROPERTY: String = "webpush.vapid.private.key"
  val WEB_PUSH_VAPID_SUBJECT_PROPERTY: String = "webpush.vapid.subject"
  val DYNAMIC_JMAP_PREFIX_RESOLUTION_ENABLED_PROPERTY: String = "dynamic.jmap.prefix.resolution.enabled"
  val DELAY_SENDS_ENABLED: String = "delay.sends.enabled"
  val AUTHENTICATION_STRATEGIES: String = "authentication.strategy.rfc8621"
  val DISABLED_CAPABILITIES: String = "disabled.capabilities"
  val JMAP_UPLOAD_QUOTA_LIMIT_PROPERTY: String = "upload.quota.limit"
  val JMAP_EMAIL_GET_FULL_MAX_SIZE_PROPERTY: String = "email.get.full.max.size"
  val JMAP_GET_MAX_SIZE_PROPERTY: String = "get.max.size"
  val JMAP_SET_MAX_SIZE_PROPERTY: String = "set.max.size"
  val REQUEST_OBJECT_MAX_KEYS_PROPERTY: String = "request.object.max.keys"
  val REQUEST_MAX_TOKENS_PROPERTY: String = "request.max.tokens"
  val SEND_VALIDATE_RCPT_PROPERTY: String = "send.validate.rcpt"
  val SEND_EXTRA_VALIDATIONS_PROPERTY: String = "send.extra.validations"
  val SEND_MAX_RCPT_PROPERTY: String = "send.max.rcpt"
  val IDENTITY_MAX_ADDRESSES_PROPERTY: String = "identity.max.addresses"
  val TOLERATE_FORBIDDEN_HEADER_FORMS_PROPERTY: String = "email.forbidden.header.forms.tolerated"
}

object JmapRfc8621Configuration {
  import JmapConfigProperties._
  val URL_PREFIX_DEFAULT: String = "http://localhost"
  val WEBSOCKET_URL_PREFIX_DEFAULT: String = "ws://localhost"
  val UPLOAD_LIMIT_DEFAULT: MaxSizeUpload = MaxSizeUpload.of(Size.of(30L, Size.Unit.M)).get
  val MAX_SIZE_ATTACHMENTS_PER_MAIL_DEFAULT: MaxSizeAttachmentsPerEmail = MaxSizeAttachmentsPerEmail.of(Size.of(20_000_000L, Size.Unit.B)).get
  val MAX_ATTACHMENTS_PER_MAIL_DEFAULT: Int = 256
  val JMAP_UPLOAD_QUOTA_LIMIT_DEFAULT: JmapUploadQuotaLimit = JmapUploadQuotaLimit.of(Size.of(200L, Size.Unit.M)).get
  val JMAP_EMAIL_GET_FULL_MAX_SIZE_DEFAULT: JmapEmailGetFullMaxSize = JmapEmailGetFullMaxSize(UnsignedInt.liftOrThrow(5))
  val JMAP_MAX_OBJECT_IN_GET: MaxObjectsInGet = MaxObjectsInGet(UnsignedInt.liftOrThrow(500))
  val JMAP_MAX_OBJECT_IN_SET: MaxObjectsInSet = MaxObjectsInSet(UnsignedInt.liftOrThrow(500))
  val REQUEST_OBJECT_MAX_KEYS_DEFAULT: Int = 1024
  val REQUEST_MAX_TOKENS_DEFAULT: Int = 250_000
  val SEND_MAX_RCPT_DEFAULT: Int = 1000
  val IDENTITY_MAX_ADDRESSES_DEFAULT: Int = 256
  val WEB_PUSH_MAX_SUBSCRIPTIONS_PER_USER_DEFAULT: Int = 32

  val LOCALHOST_CONFIGURATION: JmapRfc8621Configuration = JmapRfc8621Configuration(
    urlPrefixString = URL_PREFIX_DEFAULT,
    websocketPrefixString = WEBSOCKET_URL_PREFIX_DEFAULT,
    maxUploadSize = UPLOAD_LIMIT_DEFAULT)

  // Follows the number of objects a call can get or set, 250000 being the value for their default limits
  private def defaultRequestMaxTokens(maxObjectsInGet: MaxObjectsInGet, maxObjectsInSet: MaxObjectsInSet): Int = {
    val tokensPerObject: Long = REQUEST_MAX_TOKENS_DEFAULT / JMAP_MAX_OBJECT_IN_SET.value.value
    val maxObjects: Long = Math.max(maxObjectsInGet.value.value, maxObjectsInSet.value.value)
    Math.min(Int.MaxValue.toLong, Math.max(REQUEST_MAX_TOKENS_DEFAULT.toLong, maxObjects * tokensPerObject)).toInt
  }

  def from(configuration: Configuration): JmapRfc8621Configuration = {
    val maxObjectsInGet: MaxObjectsInGet = Option(configuration.getLong(JMAP_GET_MAX_SIZE_PROPERTY, null))
      .map(value => MaxObjectsInGet(UnsignedInt.liftOrThrow(value)))
      .getOrElse(JMAP_MAX_OBJECT_IN_GET)
    val maxObjectsInSet: MaxObjectsInSet = Option(configuration.getLong(JMAP_SET_MAX_SIZE_PROPERTY, null))
      .map(value => MaxObjectsInSet(UnsignedInt.liftOrThrow(value)))
      .getOrElse(JMAP_MAX_OBJECT_IN_SET)

    JmapRfc8621Configuration(
      urlPrefixString = Option(configuration.getString(URL_PREFIX_PROPERTY)).getOrElse(URL_PREFIX_DEFAULT),
      websocketPrefixString = Option(configuration.getString(WEBSOCKET_URL_PREFIX_PROPERTY)).getOrElse(WEBSOCKET_URL_PREFIX_DEFAULT),
      websocketPingInterval = Option(configuration.getString(WEBSOCKET_PING_INTERVAL_PROPERTY))
        .map(DurationParser.parse(_, ChronoUnit.SECONDS))
        .map(duration => {
          Preconditions.checkArgument(!duration.isZero && !duration.isNegative, s"`$WEBSOCKET_PING_INTERVAL_PROPERTY` must be positive".asInstanceOf[Object])
          duration.toScala
        }),
      dynamicJmapPrefixResolutionEnabled = configuration.getBoolean(DYNAMIC_JMAP_PREFIX_RESOLUTION_ENABLED_PROPERTY, false),
      supportsDelaySends = configuration.getBoolean(DELAY_SENDS_ENABLED, false),
      maxUploadSize = Option(configuration.getString(UPLOAD_LIMIT_PROPERTY, null))
        .map(Size.parse)
        .map(MaxSizeUpload.of(_).get)
        .getOrElse(UPLOAD_LIMIT_DEFAULT),
      maxSizeAttachmentsPerEmail = Option(configuration.getString(MAX_SIZE_ATTACHMENTS_PER_MAIL_PROPERTY, null))
        .map(Size.parse)
        .map(MaxSizeAttachmentsPerEmail.of(_).get)
        .getOrElse(MAX_SIZE_ATTACHMENTS_PER_MAIL_DEFAULT),
      maxAttachmentsPerEmail = positiveInt(configuration, MAX_ATTACHMENTS_PER_MAIL_PROPERTY, MAX_ATTACHMENTS_PER_MAIL_DEFAULT),
      jmapUploadQuotaLimit = Option(configuration.getString(JMAP_UPLOAD_QUOTA_LIMIT_PROPERTY, null))
        .map(Size.parse)
        .map(JmapUploadQuotaLimit.of(_).get)
        .getOrElse(JMAP_UPLOAD_QUOTA_LIMIT_DEFAULT),
      jmapEmailGetFullMaxSize = Option(configuration.getLong(JMAP_EMAIL_GET_FULL_MAX_SIZE_PROPERTY, null))
        .map(value => JmapEmailGetFullMaxSize(UnsignedInt.liftOrThrow(value)))
        .getOrElse(JMAP_EMAIL_GET_FULL_MAX_SIZE_DEFAULT),
      maxObjectsInGet = maxObjectsInGet,
      maxObjectsInSet = maxObjectsInSet,
      requestObjectMaxKeys = positiveInt(configuration, REQUEST_OBJECT_MAX_KEYS_PROPERTY, REQUEST_OBJECT_MAX_KEYS_DEFAULT),
      requestMaxTokens = positiveInt(configuration, REQUEST_MAX_TOKENS_PROPERTY, defaultRequestMaxTokens(maxObjectsInGet, maxObjectsInSet)),
      validateRecipientsOnSend = configuration.getBoolean(SEND_VALIDATE_RCPT_PROPERTY, false),
      recipientValidationPolicy = RecipientValidator.Policy.from(configuration.subset(SEND_VALIDATE_RCPT_PROPERTY)),
      extraEmailSubmissionValidations = Optional.ofNullable(configuration.getList(classOf[String], SEND_EXTRA_VALIDATIONS_PROPERTY, null))
        .orElse(ImmutableList.of()),
      maxRecipientsOnSend = positiveOrZeroInt(configuration, SEND_MAX_RCPT_PROPERTY, SEND_MAX_RCPT_DEFAULT),
      maxAddressesInIdentity = positiveOrZeroInt(configuration, IDENTITY_MAX_ADDRESSES_PROPERTY, IDENTITY_MAX_ADDRESSES_DEFAULT),
      tolerateForbiddenHeaderForms = configuration.getBoolean(TOLERATE_FORBIDDEN_HEADER_FORMS_PROPERTY, true),
      webPushEnabled = configuration.getBoolean(WEB_PUSH_ENABLED_PROPERTY, true),
      maxTimeoutSeconds = Optional.ofNullable(configuration.getInteger(WEB_PUSH_MAX_TIMEOUT_SECONDS_PROPERTY, null)).map(Integer2int).toScala,
      maxConnections = Optional.ofNullable(configuration.getInteger(WEB_PUSH_MAX_CONNECTIONS_PROPERTY, null)).map(Integer2int).toScala,
      maxPushSubscriptionsPerUser = positiveInt(configuration, WEB_PUSH_MAX_SUBSCRIPTIONS_PER_USER_PROPERTY, WEB_PUSH_MAX_SUBSCRIPTIONS_PER_USER_DEFAULT),
      preventServerSideRequestForgery = configuration.getBoolean(WEB_PUSH_PREVENT_SERVER_SIDE_REQUEST_FORGERY, true),
      vapid = VapidConfiguration.from(
        publicKey = Option(configuration.getString(WEB_PUSH_VAPID_PUBLIC_KEY_PROPERTY, null)),
        privateKey = Option(configuration.getString(WEB_PUSH_VAPID_PRIVATE_KEY_PROPERTY, null)),
        subject = Option(configuration.getString(WEB_PUSH_VAPID_SUBJECT_PROPERTY, null))),
      authenticationStrategies = Optional.ofNullable(configuration.getList(classOf[String], AUTHENTICATION_STRATEGIES, null)).toScala,
      disabledCapabilities = Optional.ofNullable(configuration.getList(classOf[String], DISABLED_CAPABILITIES, null))
        .orElse(ImmutableList.of())
        .asScala
        .flatMap(s => CapabilityIdentifier.parse(s).toOption)
        .toSet)
  }

  private def positiveInt(configuration: Configuration, property: String, defaultValue: Int): Int =
    Option(configuration.getInteger(property, null))
      .map(Integer2int)
      .map(value => {
        Preconditions.checkArgument(value > 0, s"`$property` must be positive".asInstanceOf[Object])
        value
      })
      .getOrElse(defaultValue)

  private def positiveOrZeroInt(configuration: Configuration, property: String, defaultValue: Int): Int =
    Option(configuration.getInteger(property, null))
      .map(Integer2int)
      .map(value => {
        Preconditions.checkArgument(value >= 0, s"`$property` must be positive, or 0".asInstanceOf[Object])
        value
      })
      .getOrElse(defaultValue)
}

case class JmapRfc8621Configuration(urlPrefixString: String,
                                    websocketPrefixString: String,
                                    websocketPingInterval: Option[Duration] = None,
                                    dynamicJmapPrefixResolutionEnabled: Boolean = false,
                                    supportsDelaySends: Boolean = false,
                                    maxUploadSize: MaxSizeUpload = UPLOAD_LIMIT_DEFAULT,
                                    maxSizeAttachmentsPerEmail: MaxSizeAttachmentsPerEmail = MAX_SIZE_ATTACHMENTS_PER_MAIL_DEFAULT,
                                    maxAttachmentsPerEmail: Int = MAX_ATTACHMENTS_PER_MAIL_DEFAULT,
                                    jmapUploadQuotaLimit: JmapUploadQuotaLimit = JMAP_UPLOAD_QUOTA_LIMIT_DEFAULT,
                                    jmapEmailGetFullMaxSize: JmapEmailGetFullMaxSize = JMAP_EMAIL_GET_FULL_MAX_SIZE_DEFAULT,
                                    maxObjectsInGet: MaxObjectsInGet = JMAP_MAX_OBJECT_IN_GET,
                                    maxObjectsInSet: MaxObjectsInSet = JMAP_MAX_OBJECT_IN_SET,
                                    validateRecipientsOnSend: Boolean = false,
                                    recipientValidationPolicy: RecipientValidator.Policy = RecipientValidator.Policy.DEFAULT,
                                    extraEmailSubmissionValidations: java.util.List[String] = ImmutableList.of(),
                                    webPushEnabled: Boolean = true,
                                    maxTimeoutSeconds: Option[Int] = None,
                                    maxConnections: Option[Int] = None,
                                    authenticationStrategies: Option[java.util.List[String]] = None,
                                    preventServerSideRequestForgery: Boolean = true,
                                    disabledCapabilities: Set[CapabilityIdentifier] = Set(),
                                    vapid: Option[VapidConfiguration] = None,
                                    requestObjectMaxKeys: Int = REQUEST_OBJECT_MAX_KEYS_DEFAULT,
                                    requestMaxTokens: Int = REQUEST_MAX_TOKENS_DEFAULT,
                                    maxRecipientsOnSend: Int = SEND_MAX_RCPT_DEFAULT,
                                    maxAddressesInIdentity: Int = IDENTITY_MAX_ADDRESSES_DEFAULT,
                                    maxPushSubscriptionsPerUser: Int = WEB_PUSH_MAX_SUBSCRIPTIONS_PER_USER_DEFAULT,
                                    tolerateForbiddenHeaderForms: Boolean = true) {

  // The most keys of an object of the arguments of a method call, at any depth: at least the number of objects a call can
  // get, set or import. Arrays can be longer.
  val maxKeysInObject: Long = Seq(requestObjectMaxKeys.toLong,
    maxObjectsInGet.value.value,
    maxObjectsInSet.value.value,
    jmapEmailGetFullMaxSize.asLong()).max

  val webPushConfiguration: PushClientConfiguration = PushClientConfiguration(
    maxTimeoutSeconds = maxTimeoutSeconds,
    maxConnections = maxConnections,
    preventServerSideRequestForgery = preventServerSideRequestForgery,
    vapid = vapid)

  // The VAPID key clients subscribe with: none when Web Push is disabled
  val advertisedVapid: Option[VapidConfiguration] = vapid.filter(_ => webPushEnabled)

  // RFC 9749 section 5: the session state changes with the VAPID key, which tells clients to subscribe again
  val sessionState: UuidState = advertisedVapid
    .map(vapid => UuidState(UUID.nameUUIDFromBytes(vapid.applicationServerKey.getBytes(StandardCharsets.UTF_8))))
    .getOrElse(UuidState.INSTANCE)

  def urlPrefixes(): UrlPrefixes = UrlPrefixes(new URI(urlPrefixString), new URI(websocketPrefixString))

  def getAuthenticationStrategiesAsJava(): Optional[java.util.List[String]] = authenticationStrategies.toJava

  def withAuthenticationStrategies(list: Optional[java.util.List[String]]): JmapRfc8621Configuration =
    this.copy(authenticationStrategies = list.toScala)

  def withExtraEmailSubmissionValidations(list: java.util.List[String]): JmapRfc8621Configuration =
    this.copy(extraEmailSubmissionValidations = list)
}
