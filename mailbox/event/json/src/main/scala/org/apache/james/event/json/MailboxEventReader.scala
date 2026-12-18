/** **************************************************************
  * Licensed to the Apache Software Foundation (ASF) under one   *
  * or more contributor license agreements.  See the NOTICE file *
  * distributed with this work for additional information        *
  * regarding copyright ownership.  The ASF licenses this file   *
  * to you under the Apache License, Version 2.0 (the            *
  * "License"); you may not use this file except in compliance   *
  * with the License.  You may obtain a copy of the License at   *
  * *
  * http://www.apache.org/licenses/LICENSE-2.0                 *
  * *
  * Unless required by applicable law or agreed to in writing,   *
  * software distributed under the License is distributed on an  *
  * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
  * KIND, either express or implied.  See the License for the    *
  * specific language governing permissions and limitations      *
  * under the License.                                           *
  * ***************************************************************/

package org.apache.james.event.json

import java.time.format.{DateTimeFormatter, DateTimeFormatterBuilder, ResolverStyle}
import java.time.temporal.ChronoField
import java.time.{Instant, ZoneOffset}
import java.util.{Date, Locale, LinkedHashMap => JavaLinkedHashMap, List => JavaList, Map => JavaMap, SortedMap => JavaSortedMap, TreeMap => JavaTreeMap}

import com.fasterxml.jackson.databind.JsonNode
import jakarta.mail.Flags
import org.apache.james.core.Username
import org.apache.james.core.quota.{QuotaCountLimit, QuotaCountUsage, QuotaLimitValue, QuotaSizeLimit, QuotaSizeUsage, QuotaUsageValue}
import org.apache.james.event.json.MailboxEventReader.UTC_DATE_TIME
import org.apache.james.events.Event
import org.apache.james.events.Event.EventId
import org.apache.james.mailbox.MailboxSession.SessionId
import org.apache.james.mailbox.acl.ACLDiff
import org.apache.james.mailbox.events.MailboxEvents.{Added, Expunged, FlagsUpdated, MailboxACLUpdated, MailboxAdded, MailboxDeletion, MailboxRenamed, MailboxSubscribedEvent, MailboxUnsubscribedEvent, MessageContentDeletionEvent, QuotaUsageUpdatedEvent}
import org.apache.james.mailbox.events.MessageMoveEvent
import org.apache.james.mailbox.model.MailboxACL.{EntryKey, Rfc4314Rights}
import org.apache.james.mailbox.model.{MailboxACL, MailboxId, MailboxPath, MessageId, MessageMetaData, MessageMoves, Quota, QuotaRoot, ThreadId, UpdatedFlags}
import org.apache.james.mailbox.quota.QuotaRootDeserializer
import org.apache.james.mailbox.{MessageUid, ModSeq}

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._
import scala.util.Try

private object MailboxEventReader {
  // The format we write. Unlike ISO_DATE_TIME it has no optional section: each of them copies the parsing state, which dominated the cost of reading events.
  private val UTC_DATE_TIME: DateTimeFormatter = new DateTimeFormatterBuilder()
    .append(DateTimeFormatter.ISO_LOCAL_DATE)
    .appendPattern("'T'HH:mm:ss")
    .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
    .appendLiteral('Z')
    .toFormatter(Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)
    .withZone(ZoneOffset.UTC)
}

/**
 * Reads the events written by [[MailboxEventWriter]], throwing upon invalid ones.
 *
 * Events can have been written by another version: unknown fields are ignored, and the fields added to the format along the way are optional.
 */
private class MailboxEventReader(mailboxIdFactory: MailboxId.Factory, messageIdFactory: MessageId.Factory, quotaRootDeserializer: QuotaRootDeserializer) {
  def readEvents(json: JsonNode): List[Event] =
    if (json.isArray) {
      json.elements().asScala.map(readEvent).toList
    } else {
      List(readEvent(json))
    }

  def readEvent(json: JsonNode): Event = {
    if (!json.isObject || json.size() != 1) {
      throw new IllegalArgumentException("expected a single-key object describing an event")
    }
    val typed = json.properties().iterator().next()
    val payload = typed.getValue
    typed.getKey match {
      case "Added" => readAdded(payload)
      case "Expunged" => readExpunged(payload)
      case "FlagsUpdated" => readFlagsUpdated(payload)
      case "MailboxACLUpdated" => readMailboxACLUpdated(payload)
      case "MailboxAdded" => readMailboxAdded(payload)
      case "MailboxDeletion" => readMailboxDeletion(payload)
      case "MailboxRenamed" => readMailboxRenamed(payload)
      case "MessageMoveEvent" => readMessageMoveEvent(payload)
      case "QuotaUsageUpdatedEvent" => readQuotaUsageUpdatedEvent(payload)
      case "MailboxSubscribedEvent" => readMailboxSubscribedEvent(payload)
      case "MailboxUnSubscribedEvent" => readMailboxUnsubscribedEvent(payload)
      case "MessageContentDeletionEvent" => readMessageContentDeletionEvent(payload)
      case unknown => throw new IllegalArgumentException(s"unknown event type: $unknown")
    }
  }

  private def readAdded(json: JsonNode): Added = new Added(
    required(json, "sessionId", sessionId),
    required(json, "user", username),
    required(json, "path", mailboxPath),
    required(json, "mailboxId", mailboxId),
    required(json, "added", messages),
    required(json, "eventId", eventId),
    optional(json, "isDelivery", boolean).getOrElse(false),
    optional(json, "isAppended", boolean).getOrElse(Added.IS_APPENDED),
    optional(json, "movedFromMailboxId", mailboxId).toJava)

  private def readExpunged(json: JsonNode): Expunged = new Expunged(
    required(json, "sessionId", sessionId),
    required(json, "user", username),
    required(json, "path", mailboxPath),
    required(json, "mailboxId", mailboxId),
    required(json, "expunged", messages),
    required(json, "eventId", eventId),
    optional(json, "movedToMailboxId", mailboxId).toJava)

  private def readFlagsUpdated(json: JsonNode): FlagsUpdated = new FlagsUpdated(
    required(json, "sessionId", sessionId),
    required(json, "user", username),
    required(json, "path", mailboxPath),
    required(json, "mailboxId", mailboxId),
    required(json, "updatedFlags", list(_, updatedFlags)),
    required(json, "eventId", eventId))

  private def readMailboxACLUpdated(json: JsonNode): MailboxACLUpdated = new MailboxACLUpdated(
    required(json, "sessionId", sessionId),
    required(json, "user", username),
    required(json, "mailboxPath", mailboxPath),
    required(json, "aclDiff", aclDiff),
    required(json, "mailboxId", mailboxId),
    required(json, "eventId", eventId))

  private def readMailboxAdded(json: JsonNode): MailboxAdded = new MailboxAdded(
    required(json, "sessionId", sessionId),
    required(json, "user", username),
    required(json, "mailboxPath", mailboxPath),
    required(json, "mailboxId", mailboxId),
    required(json, "eventId", eventId))

  private def readMailboxDeletion(json: JsonNode): MailboxDeletion = new MailboxDeletion(
    required(json, "sessionId", sessionId),
    required(json, "user", username),
    required(json, "path", mailboxPath),
    optional(json, "mailboxACL", mailboxACL).getOrElse(new MailboxACL()),
    required(json, "quotaRoot", quotaRoot),
    required(json, "deletedMessageCount", countUsage),
    required(json, "totalDeletedSize", sizeUsage),
    required(json, "mailboxId", mailboxId),
    required(json, "eventId", eventId))

  private def readMailboxRenamed(json: JsonNode): MailboxRenamed = new MailboxRenamed(
    required(json, "sessionId", sessionId),
    required(json, "user", username),
    required(json, "path", mailboxPath),
    required(json, "mailboxId", mailboxId),
    required(json, "newPath", mailboxPath),
    required(json, "eventId", eventId))

  private def readMessageMoveEvent(json: JsonNode): MessageMoveEvent = MessageMoveEvent.builder()
    .eventId(required(json, "eventId", eventId))
    .user(required(json, "user", username))
    .messageId(required(json, "messageIds", list(_, messageId)))
    .messageMoves(MessageMoves.builder()
      .previousMailboxIds(required(json, "previousMailboxIds", list(_, mailboxId)))
      .targetMailboxIds(required(json, "targetMailboxIds", list(_, mailboxId)))
      .build())
    .build()

  private def readQuotaUsageUpdatedEvent(json: JsonNode): QuotaUsageUpdatedEvent = new QuotaUsageUpdatedEvent(
    required(json, "eventId", eventId),
    required(json, "user", username),
    required(json, "quotaRoot", quotaRoot),
    required(json, "countQuota", quota[QuotaCountLimit, QuotaCountUsage](_, countUsage, countLimit)),
    required(json, "sizeQuota", quota[QuotaSizeLimit, QuotaSizeUsage](_, sizeUsage, sizeLimit)),
    required(json, "time", instant))

  private def readMailboxSubscribedEvent(json: JsonNode): MailboxSubscribedEvent = new MailboxSubscribedEvent(
    required(json, "sessionId", sessionId),
    required(json, "user", username),
    required(json, "mailboxPath", mailboxPath),
    required(json, "mailboxId", mailboxId),
    required(json, "eventId", eventId))

  private def readMailboxUnsubscribedEvent(json: JsonNode): MailboxUnsubscribedEvent = new MailboxUnsubscribedEvent(
    required(json, "sessionId", sessionId),
    required(json, "user", username),
    required(json, "mailboxPath", mailboxPath),
    required(json, "mailboxId", mailboxId),
    required(json, "eventId", eventId))

  private def readMessageContentDeletionEvent(json: JsonNode): MessageContentDeletionEvent = new MessageContentDeletionEvent(
    required(json, "eventId", eventId),
    required(json, "username", username),
    required(json, "mailboxId", mailboxId),
    optional(json, "mailboxACL", mailboxACL).getOrElse(new MailboxACL()),
    required(json, "messageId", messageId),
    required(json, "size", long),
    required(json, "internalDate", instant),
    optional(json, "flags", flags).getOrElse(new Flags()),
    required(json, "hasAttachments", boolean),
    optional(json, "headerBlobId", string).toJava,
    optional(json, "headerContent", string).toJava,
    required(json, "bodyBlobId", string),
    optional(json, "mailboxPath", string).toJava,
    optional(json, "hasAdditionalReferences", boolean).getOrElse(true))

  private def mailboxPath(json: JsonNode): MailboxPath = new MailboxPath(
    optional(json, "namespace", string).orNull,
    optional(json, "user", username).orNull,
    required(json, "name", string))

  private def messages(json: JsonNode): JavaSortedMap[MessageUid, MessageMetaData] =
    new JavaTreeMap(map(json, uid => MessageUid.of(uid.toLong), metaData))

  private def metaData(json: JsonNode): MessageMetaData = {
    val id = required(json, "messageId", messageId)
    new MessageMetaData(
      required(json, "uid", uid),
      required(json, "modSeq", modSeq),
      required(json, "flags", flags),
      required(json, "size", long),
      required(json, "internalDate", date),
      optional(json, "saveDate", date).toJava,
      id,
      ThreadId.fromBaseMessageId(optional(json, "threadId", messageId).getOrElse(id)))
  }

  private def updatedFlags(json: JsonNode): UpdatedFlags = UpdatedFlags.builder()
    .uid(required(json, "uid", uid))
    .messageId(optional(json, "messageId", messageId).toJava)
    .modSeq(required(json, "modSeq", modSeq))
    .oldFlags(required(json, "oldFlags", flags))
    .newFlags(required(json, "newFlags", flags))
    .internalDate(optional(json, "internalDate", date).toJava)
    .build()

  private def flags(json: JsonNode): Flags = {
    val flags = new Flags()
    required(json, "userFlags", elements).foreach(flag => flags.add(string(flag)))
    required(json, "systemFlags", elements).foreach(flag => flags.add(SystemFlags.BY_NAME(string(flag))))
    flags
  }

  private def aclDiff(json: JsonNode): ACLDiff = new ACLDiff(required(json, "oldACL", aclEntries), required(json, "newACL", aclEntries))

  private def mailboxACL(json: JsonNode): MailboxACL = required(json, "entries", aclEntries)

  private def aclEntries(json: JsonNode): MailboxACL =
    new MailboxACL(map(json, EntryKey.deserialize, rights => Rfc4314Rights.deserialize(string(rights))))

  private def quota[T <: QuotaLimitValue[T], U <: QuotaUsageValue[U, T]](json: JsonNode, usage: JsonNode => U, limit: JsonNode => T): Quota[T, U] =
    Quota.builder[T, U]()
      .used(required(json, "used", usage))
      .computedLimit(required(json, "limit", limit))
      .limitsByScope(required(json, "limits", map(_, Quota.Scope.valueOf, limit)))
      .build()

  private def countUsage(json: JsonNode): QuotaCountUsage = QuotaCountUsage.count(truncatedLong(json))

  private def countLimit(json: JsonNode): QuotaCountLimit = if (json.isNull) QuotaCountLimit.unlimited() else QuotaCountLimit.count(truncatedLong(json))

  private def sizeUsage(json: JsonNode): QuotaSizeUsage = QuotaSizeUsage.size(truncatedLong(json))

  private def sizeLimit(json: JsonNode): QuotaSizeLimit = if (json.isNull) QuotaSizeLimit.unlimited() else QuotaSizeLimit.size(truncatedLong(json))

  private def quotaRoot(json: JsonNode): QuotaRoot = quotaRootDeserializer.fromString(string(json))

  private def eventId(json: JsonNode): EventId = EventId.of(string(json))

  private def sessionId(json: JsonNode): SessionId = SessionId.of(truncatedLong(json))

  private def username(json: JsonNode): Username = Username.of(string(json))

  private def mailboxId(json: JsonNode): MailboxId = mailboxIdFactory.fromString(string(json))

  private def messageId(json: JsonNode): MessageId = messageIdFactory.fromString(string(json))

  private def uid(json: JsonNode): MessageUid = MessageUid.of(long(json))

  private def modSeq(json: JsonNode): ModSeq = ModSeq.of(long(json))

  private def date(json: JsonNode): Date = Date.from(instant(json))

  /** Wider than Instant.parse: any offset is accepted, as well as a timestamp in milliseconds. */
  private def instant(json: JsonNode): Instant =
    if (json.isNumber) {
      Instant.ofEpochMilli(long(json))
    } else {
      val date = string(json)
      Try(UTC_DATE_TIME.parse(date, Instant.from(_)))
        .getOrElse(DateTimeFormatter.ISO_DATE_TIME.parse(date, Instant.from(_)))
    }

  private def string(json: JsonNode): String = if (json.isTextual) json.textValue() else invalid(json, "a string")

  private def boolean(json: JsonNode): Boolean = if (json.isBoolean) json.booleanValue() else invalid(json, "a boolean")

  /** 35.0 is an integer, 35.5 is not. */
  private def long(json: JsonNode): Long = if (json.canConvertToExactIntegral && json.canConvertToLong) json.longValue() else invalid(json, "an integer")

  private def truncatedLong(json: JsonNode): Long = if (json.isNumber && json.canConvertToLong) json.longValue() else invalid(json, "a number fitting in a long")

  private def elements(json: JsonNode): Iterator[JsonNode] = if (json.isArray) json.elements().asScala else invalid(json, "an array")

  private def list[T](json: JsonNode, element: JsonNode => T): JavaList[T] = elements(json).map(element).toList.asJava

  private def map[K, V](json: JsonNode, key: String => K, value: JsonNode => V): JavaMap[K, V] =
    if (json.isObject) {
      val result = new JavaLinkedHashMap[K, V]()
      json.properties().forEach(field => result.put(key(field.getKey), value(field.getValue)))
      result
    } else {
      invalid(json, "an object")
    }

  private def required[T](json: JsonNode, name: String, read: JsonNode => T): T =
    Option(json.get(name)).map(read).getOrElse(throw new IllegalArgumentException(s"missing field '$name'"))

  private def optional[T](json: JsonNode, name: String, read: JsonNode => T): Option[T] =
    Option(json.get(name)).filterNot(_.isNull).map(read)

  private def invalid(json: JsonNode, expected: String): Nothing =
    throw new IllegalArgumentException(s"expecting $expected, got ${json.getNodeType}")
}
