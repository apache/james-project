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

package org.apache.james.event.json

import java.time.Instant
import java.util
import java.util.{TreeMap => JavaTreeMap}

import jakarta.inject.Inject
import org.apache.james.core.Username
import org.apache.james.core.quota.{QuotaCountLimit, QuotaCountUsage, QuotaLimitValue, QuotaSizeLimit, QuotaSizeUsage, QuotaUsageValue}
import org.apache.james.event.json.DTOs.SystemFlag.SystemFlag
import org.apache.james.event.json.DTOs._
import org.apache.james.events.Event.EventId
import org.apache.james.events.{DeserializationResult, EventSerializer, SerializationResult, Event => JavaEvent}
import org.apache.james.mailbox.MailboxSession.SessionId
import org.apache.james.mailbox.events.MailboxEvents.Added.IS_APPENDED
import org.apache.james.mailbox.events.MailboxEvents.{Added => JavaAdded, Expunged => JavaExpunged, FlagsUpdated => JavaFlagsUpdated, MailboxACLUpdated => JavaMailboxACLUpdated, MailboxAdded => JavaMailboxAdded, MailboxDeletion => JavaMailboxDeletion, MailboxRenamed => JavaMailboxRenamed, MailboxSubscribedEvent => JavaMailboxSubscribedEvent, MailboxUnsubscribedEvent => JavaMailboxUnsubscribedEvent, MessageContentDeletionEvent => JavaMessageContentDeletionEvent, MessageUnreferencedEvent => JavaMessageUnreferencedEvent, QuotaUsageUpdatedEvent => JavaQuotaUsageUpdatedEvent}
import org.apache.james.mailbox.events.{MessageMoveEvent => JavaMessageMoveEvent}
import org.apache.james.mailbox.model.{MailboxId, MessageId, MessageMoves, QuotaRoot, ThreadId, MailboxACL => JavaMailboxACL, MessageMetaData => JavaMessageMetaData, Quota => JavaQuota}
import org.apache.james.mailbox.quota.QuotaRootDeserializer
import org.apache.james.mailbox.{MessageUid, ModSeq}
import play.api.libs.functional.syntax._
import play.api.libs.json._

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._
import scala.util.Try

private sealed trait Event {
  def toJava: JavaEvent
}

private object DTO {
  case class MailboxACLUpdated(eventId: EventId, sessionId: SessionId, user: Username, mailboxPath: MailboxPath, aclDiff: ACLDiff, mailboxId: MailboxId) extends Event {
    override def toJava: JavaEvent = new JavaMailboxACLUpdated(sessionId, user, mailboxPath.toJava, aclDiff.toJava, mailboxId, eventId)
  }

  case class MailboxAdded(eventId: EventId, mailboxPath: MailboxPath, mailboxId: MailboxId, user: Username, sessionId: SessionId) extends Event {
    override def toJava: JavaEvent = new JavaMailboxAdded(sessionId, user, mailboxPath.toJava, mailboxId, eventId)
  }

  case class MailboxDeletion(eventId: EventId, sessionId: SessionId, user: Username, path: MailboxPath, mailboxACL: Option[MailboxACL], quotaRoot: QuotaRoot,
                             deletedMessageCount: QuotaCountUsage, totalDeletedSize: QuotaSizeUsage, mailboxId: MailboxId) extends Event {
    override def toJava: JavaEvent = new JavaMailboxDeletion(sessionId, user, path.toJava, mailboxACL.map(mailboxACL => mailboxACL.toJava).getOrElse(new JavaMailboxACL()), quotaRoot, deletedMessageCount,
      totalDeletedSize, mailboxId, eventId)
  }

  case class MailboxRenamed(eventId: EventId, sessionId: SessionId, user: Username, path: MailboxPath, mailboxId: MailboxId, newPath: MailboxPath) extends Event {
    override def toJava: JavaEvent = new JavaMailboxRenamed(sessionId, user, path.toJava, mailboxId, newPath.toJava, eventId)
  }

  case class QuotaUsageUpdatedEvent(eventId: EventId, user: Username, quotaRoot: QuotaRoot, countQuota: Quota[QuotaCountLimit, QuotaCountUsage],
                                    sizeQuota: Quota[QuotaSizeLimit, QuotaSizeUsage], time: Instant) extends Event {
    override def toJava: JavaEvent = new JavaQuotaUsageUpdatedEvent(eventId, user, quotaRoot, countQuota.toJava, sizeQuota.toJava, time)
  }

  case class Added(eventId: EventId, sessionId: SessionId, user: Username, path: MailboxPath, mailboxId: MailboxId,
                   added: Map[MessageUid, DTOs.MessageMetaData], isDelivery: Option[IsDelivery], isAppended: Option[IsAppended],
                   movedFromMailboxId: Option[MailboxId]) extends Event {
    override def toJava: JavaEvent = new JavaAdded(
      sessionId,
      user,
      path.toJava,
      mailboxId,
      new JavaTreeMap[MessageUid, JavaMessageMetaData](added.view.mapValues(_.toJava).toMap.asJava),
      eventId,
      fallbackIsDelivery(),
      fallbackIsAppended(),
      movedFromMailboxId.toJava)

    def fallbackIsDelivery(): Boolean = isDelivery.exists(_.value)

    def fallbackIsAppended(): Boolean = isAppended.map(_.value).getOrElse(IS_APPENDED)
  }

  case class Expunged(eventId: EventId, sessionId: SessionId, user: Username, path: MailboxPath, mailboxId: MailboxId,
                      expunged: Map[MessageUid, DTOs.MessageMetaData], movedToMailboxId: Option[MailboxId]) extends Event {
    override def toJava: JavaEvent = new JavaExpunged(
      sessionId,
      user,
      path.toJava,
      mailboxId,
      expunged.view.mapValues(_.toJava).toMap.asJava,
      eventId,
      movedToMailboxId.toJava)
  }

  case class MessageMoveEvent(eventId: EventId, user: Username, previousMailboxIds: Iterable[MailboxId], targetMailboxIds: Iterable[MailboxId],
                              messageIds: Iterable[MessageId]) extends Event {
    override def toJava: JavaEvent = JavaMessageMoveEvent.builder()
      .eventId(eventId)
      .user(user)
      .messageId(messageIds.asJava)
      .messageMoves(MessageMoves.builder()
        .previousMailboxIds(previousMailboxIds.asJava)
        .targetMailboxIds(targetMailboxIds.asJava)
        .build())
      .build()
  }

  case class FlagsUpdated(eventId: EventId, sessionId: SessionId, user: Username, path: MailboxPath, mailboxId: MailboxId,
                          updatedFlags: List[DTOs.UpdatedFlags]) extends Event {
    override def toJava: JavaEvent = new JavaFlagsUpdated(
      sessionId,
      user,
      path.toJava,
      mailboxId,
      updatedFlags.map(_.toJava).asJava,
      eventId)
  }

  case class MailboxSubscribedEvent(eventId: EventId, mailboxPath: MailboxPath, mailboxId: MailboxId, user: Username, sessionId: SessionId) extends Event {
    override def toJava: JavaEvent = new JavaMailboxSubscribedEvent(sessionId, user, mailboxPath.toJava, mailboxId, eventId)
  }

  case class MailboxUnSubscribedEvent(eventId: EventId, mailboxPath: MailboxPath, mailboxId: MailboxId, user: Username, sessionId: SessionId) extends Event {
    override def toJava: JavaEvent = new JavaMailboxUnsubscribedEvent(sessionId, user, mailboxPath.toJava, mailboxId, eventId)
  }

  case class MessageContentDeletionEvent(eventId: EventId,
                                         username: Username,
                                         mailboxId: MailboxId,
                                         mailboxACL: Option[MailboxACL],
                                         messageId: MessageId,
                                         size: Long,
                                         internalDate: Instant,
                                         flags: Option[DTOs.Flags],
                                         hasAttachments: Boolean,
                                         headerBlobId: Option[String],
                                         headerContent: Option[String],
                                         bodyBlobId: String,
                                         mailboxPath: Option[String] = None) extends Event {
    override def toJava: JavaEvent = new JavaMessageContentDeletionEvent(eventId, username, mailboxId, mailboxACL.map(_.toJava).getOrElse(new JavaMailboxACL()), messageId, size, internalDate, DTOs.Flags.toJavaFlags(flags.getOrElse(DTOs.Flags.empty)), hasAttachments, headerBlobId.toJava, headerContent.toJava, bodyBlobId, mailboxPath.toJava)
  }

  case class MessageUnreferencedEvent(eventId: EventId, contentDeletion: MessageContentDeletionEvent) extends Event {
    override def toJava: JavaEvent = new JavaMessageUnreferencedEvent(eventId, contentDeletion.toJava.asInstanceOf[JavaMessageContentDeletionEvent])
  }
}

private object ScalaConverter {
  private def toScala(event: JavaMailboxACLUpdated): DTO.MailboxACLUpdated = DTO.MailboxACLUpdated(
    eventId = event.getEventId,
    sessionId = event.getSessionId,
    user = event.getUsername,
    mailboxPath = MailboxPath.fromJava(event.getMailboxPath),
    aclDiff = ACLDiff.fromJava(event.getAclDiff),
    mailboxId = event.getMailboxId)

  private def toScala(event: JavaMailboxAdded): DTO.MailboxAdded = DTO.MailboxAdded(
    eventId = event.getEventId,
    mailboxPath = MailboxPath.fromJava(event.getMailboxPath),
    mailboxId = event.getMailboxId,
    user = event.getUsername,
    sessionId = event.getSessionId)

  private def toScala(event: JavaMailboxDeletion): DTO.MailboxDeletion = DTO.MailboxDeletion(
    eventId = event.getEventId,
    sessionId = event.getSessionId,
    user = event.getUsername,
    quotaRoot = event.getQuotaRoot,
    path = MailboxPath.fromJava(event.getMailboxPath),
    mailboxACL = MailboxACL.fromJava(event.getMailboxACL),
    deletedMessageCount = event.getDeletedMessageCount,
    totalDeletedSize = event.getTotalDeletedSize,
    mailboxId = event.getMailboxId)

  private def toScala(event: JavaMailboxRenamed): DTO.MailboxRenamed = DTO.MailboxRenamed(
    eventId = event.getEventId,
    sessionId = event.getSessionId,
    user = event.getUsername,
    path = MailboxPath.fromJava(event.getMailboxPath),
    mailboxId = event.getMailboxId,
    newPath = MailboxPath.fromJava(event.getNewPath))

  private def toScala(event: JavaQuotaUsageUpdatedEvent): DTO.QuotaUsageUpdatedEvent = DTO.QuotaUsageUpdatedEvent(
    eventId = event.getEventId,
    user = event.getUsername,
    quotaRoot = event.getQuotaRoot,
    countQuota = Quota.toScala(event.getCountQuota),
    sizeQuota = Quota.toScala(event.getSizeQuota),
    time = event.getInstant)

  private def toScala(event: JavaAdded): DTO.Added = DTO.Added(
    eventId = event.getEventId,
    sessionId = event.getSessionId,
    user = event.getUsername,
    path = MailboxPath.fromJava(event.getMailboxPath),
    mailboxId = event.getMailboxId,
    added = event.getAdded.asScala.view.mapValues(DTOs.MessageMetaData.fromJava).toMap,
    isDelivery = Option(IsDelivery(event.isDelivery)),
    isAppended = Option(IsAppended(event.isAppended)),
    movedFromMailboxId = event.movedFromMailboxId().toScala)

  private def toScala(event: JavaExpunged): DTO.Expunged = DTO.Expunged(
    eventId = event.getEventId,
    sessionId = event.getSessionId,
    user = event.getUsername,
    path = MailboxPath.fromJava(event.getMailboxPath),
    mailboxId = event.getMailboxId,
    expunged = event.getExpunged.asScala.view.mapValues(DTOs.MessageMetaData.fromJava).toMap,
    movedToMailboxId = event.movedToMailboxId.toScala)

  private def toScala(event: JavaMessageMoveEvent): DTO.MessageMoveEvent = DTO.MessageMoveEvent(
    eventId = event.getEventId,
    user = event.getUsername,
    previousMailboxIds = event.getMessageMoves.getPreviousMailboxIds.asScala.toSet,
    targetMailboxIds = event.getMessageMoves.getTargetMailboxIds.asScala.toSet,
    messageIds = event.getMessageIds.asScala.toSet)

  private def toScala(event: JavaFlagsUpdated): DTO.FlagsUpdated = DTO.FlagsUpdated(
    eventId = event.getEventId,
    sessionId = event.getSessionId,
    user = event.getUsername,
    path = DTOs.MailboxPath.fromJava(event.getMailboxPath),
    mailboxId = event.getMailboxId,
    updatedFlags = event.getUpdatedFlags.asScala.toList.map(DTOs.UpdatedFlags.toUpdatedFlags))

  private def toScala(event: JavaMailboxSubscribedEvent): DTO.MailboxSubscribedEvent = DTO.MailboxSubscribedEvent(
    eventId = event.getEventId,
    mailboxPath = MailboxPath.fromJava(event.getMailboxPath),
    mailboxId = event.getMailboxId,
    user = event.getUsername,
    sessionId = event.getSessionId)

  private def toScala(event: JavaMailboxUnsubscribedEvent): DTO.MailboxUnSubscribedEvent = DTO.MailboxUnSubscribedEvent(
    eventId = event.getEventId,
    mailboxPath = MailboxPath.fromJava(event.getMailboxPath),
    mailboxId = event.getMailboxId,
    user = event.getUsername,
    sessionId = event.getSessionId)

  private def toScala(event: JavaMessageContentDeletionEvent): DTO.MessageContentDeletionEvent = DTO.MessageContentDeletionEvent(
      eventId = event.getEventId,
      username = event.getUsername,
      mailboxId = event.mailboxId(),
      mailboxACL = MailboxACL.fromJava(event.mailboxACL()),
      messageId = event.messageId(),
      size = event.size(),
      internalDate = event.internalDate(),
      flags = Some(DTOs.Flags.fromJavaFlags(event.flags())),
      hasAttachments = event.hasAttachments,
      headerBlobId = event.headerBlobId().toScala,
      bodyBlobId = event.bodyBlobId(),
      headerContent = event.headerContent().toScala,
      mailboxPath = event.mailboxPath().toScala)

  def toScala(javaEvent: JavaEvent): Event = javaEvent match {
    case e: JavaAdded => toScala(e)
    case e: JavaExpunged => toScala(e)
    case e: JavaFlagsUpdated => toScala(e)
    case e: JavaMailboxACLUpdated => toScala(e)
    case e: JavaMailboxAdded => toScala(e)
    case e: JavaMailboxDeletion => toScala(e)
    case e: JavaMailboxRenamed => toScala(e)
    case e: JavaMessageMoveEvent => toScala(e)
    case e: JavaQuotaUsageUpdatedEvent => toScala(e)
    case e: JavaMailboxSubscribedEvent => toScala(e)
    case e: JavaMailboxUnsubscribedEvent => toScala(e)
    case e: JavaMessageContentDeletionEvent => toScala(e)
    case e: JavaMessageUnreferencedEvent => DTO.MessageUnreferencedEvent(e.eventId(), toScala(e.contentDeletion()))
    case _ => throw new RuntimeException("no Scala conversion known")
  }
}

class JsonSerialize(mailboxIdFactory: MailboxId.Factory, messageIdFactory: MessageId.Factory, quotaRootDeserializer: QuotaRootDeserializer) {
  implicit val systemFlagsWrites: Writes[SystemFlag] = value => JsString(value.toString)
  implicit val userWriters: Writes[Username] = (user: Username) => JsString(user.asString)
  implicit val quotaRootWrites: Writes[QuotaRoot] = quotaRoot => JsString(quotaRoot.getValue)
  implicit val quotaScopeWrites: Writes[JavaQuota.Scope] = value => JsString(value.name)
  implicit val quotaCountLimitWrites: Writes[QuotaCountLimit] = value => if (value.isUnlimited) JsNull else JsNumber(value.asLong())
  implicit val quotaCountUsageWrites: Writes[QuotaCountUsage] = value => JsNumber(value.asLong())
  implicit val quotaSizeLimitWrites: Writes[QuotaSizeLimit] = value => if (value.isUnlimited) JsNull else JsNumber(value.asLong())
  implicit val quotaSizeUsageWrites: Writes[QuotaSizeUsage] = value => JsNumber(value.asLong())
  implicit val quotaCountWrites: Writes[Quota[QuotaCountLimit, QuotaCountUsage]] = Json.writes[Quota[QuotaCountLimit, QuotaCountUsage]]
  implicit val quotaSizeWrites: Writes[Quota[QuotaSizeLimit, QuotaSizeUsage]] = Json.writes[Quota[QuotaSizeLimit, QuotaSizeUsage]]
  implicit val mailboxPathWrites: Writes[MailboxPath] = Json.writes[MailboxPath]
  implicit val mailboxIdWrites: Writes[MailboxId] = value => JsString(value.serialize())
  implicit val sessionIdWrites: Writes[SessionId] = value => JsNumber(value.getValue)
  implicit val aclEntryKeyWrites: Writes[JavaMailboxACL.EntryKey] = value => JsString(value.serialize())
  implicit val aclRightsWrites: Writes[JavaMailboxACL.Rfc4314Rights] = value => JsString(value.serialize())
  implicit val mailboxACLWrites: Writes[MailboxACL] = Json.writes[MailboxACL]
  implicit val aclDiffWrites: Writes[ACLDiff] = Json.writes[ACLDiff]
  implicit val threadIdWrites: Writes[ThreadId] = value => JsString(value.serialize())
  implicit val messageIdWrites: Writes[MessageId] = value => JsString(value.serialize())
  implicit val messageUidWrites: Writes[MessageUid] = value => JsNumber(value.asLong())
  implicit val modSeqWrites: Writes[ModSeq] = value => JsNumber(value.asLong())
  implicit val userFlagWrites: Writes[UserFlag] = value => JsString(value.value)
  implicit val isDeliveryWrites: Writes[IsDelivery] = value => JsBoolean(value.value)
  implicit val isAppendedWrites: Writes[IsAppended] = value => JsBoolean(value.value)
  implicit val flagWrites: Writes[Flags] = Json.writes[Flags]
  implicit val eventIdWrites: Writes[EventId] = value => JsString(value.getId.toString)

  implicit val messageMetaDataWrites: Writes[DTOs.MessageMetaData] = Json.writes[DTOs.MessageMetaData]
  implicit val updatedFlagsWrites: Writes[DTOs.UpdatedFlags] = Json.writes[DTOs.UpdatedFlags]

  implicit val systemFlagsReads: Reads[SystemFlag] = Reads.enumNameReads(SystemFlag)

  // Factories throw on invalid values: turn these exceptions into a JsError, as Play does not
  private def safely[T](value: => T): JsResult[T] = Try(value).fold(
    e => JsError(Option(e.getMessage).getOrElse(e.getClass.getName)),
    JsSuccess(_))

  // Play reads a date-time without offset, then Instant.from throws on it instead of giving a JsError
  implicit val instantReads: Reads[Instant] = json => safely(Reads.DefaultInstantReads.reads(json)).flatMap(identity)

  implicit val aclEntryKeyReads: Reads[JavaMailboxACL.EntryKey] = {
    case JsString(keyAsString) => safely(JavaMailboxACL.EntryKey.deserialize(keyAsString))
    case _ => JsError()
  }
  implicit val aclRightsReads: Reads[JavaMailboxACL.Rfc4314Rights] = {
    case JsString(rightsAsString) => safely(JavaMailboxACL.Rfc4314Rights.deserialize(rightsAsString))
    case _ => JsError()
  }
  implicit val mailboxIdReads: Reads[MailboxId] = {
    case JsString(serializedMailboxId) => safely(mailboxIdFactory.fromString(serializedMailboxId))
    case _ => JsError()
  }
  implicit val quotaCountLimitReads: Reads[QuotaCountLimit] = {
    case JsNumber(count) => safely(QuotaCountLimit.count(count.toLong))
    case JsNull => JsSuccess(QuotaCountLimit.unlimited())
    case _ => JsError()
  }
  implicit val quotaCountUsageReads: Reads[QuotaCountUsage] = {
    case JsNumber(count) => safely(QuotaCountUsage.count(count.toLong))
    case _ => JsError()
  }
  implicit val quotaRootReads: Reads[QuotaRoot] = {
    case JsString(quotaRoot) => safely(quotaRootDeserializer.fromString(quotaRoot))
    case _ => JsError()
  }
  implicit val quotaScopeReads: Reads[JavaQuota.Scope] = {
    case JsString(value) => safely(JavaQuota.Scope.valueOf(value))
    case _ => JsError()
  }
  implicit val quotaSizeLimitReads: Reads[QuotaSizeLimit] = {
    case JsNumber(size) => safely(QuotaSizeLimit.size(size.toLong))
    case JsNull => JsSuccess(QuotaSizeLimit.unlimited())
    case _ => JsError()
  }
  implicit val quotaSizeUsageReads: Reads[QuotaSizeUsage] = {
    case JsNumber(size) => safely(QuotaSizeUsage.size(size.toLong))
    case _ => JsError()
  }
  implicit val sessionIdReads: Reads[SessionId] = {
    case JsNumber(id) => safely(SessionId.of(id.longValue))
    case _ => JsError()
  }
  implicit val userReads: Reads[Username] = {
    case JsString(userAsString) => safely(Username.of(userAsString))
    case _ => JsError()
  }
  implicit val threadIdReads: Reads[ThreadId] = {
    case JsString(value) => safely(ThreadId.fromBaseMessageId(messageIdFactory.fromString(value)))
    case _ => JsError()
  }
  implicit val messageIdReads: Reads[MessageId] = {
    case JsString(value) => safely(messageIdFactory.fromString(value))
    case _ => JsError()
  }
  implicit val messageUidReads: Reads[MessageUid] = {
    case JsNumber(value) if value.isValidLong => safely(MessageUid.of(value.toLong))
    case _ => JsError()
  }
  implicit val modSeqReads: Reads[ModSeq] = {
    case JsNumber(value) if value.isValidLong => safely(ModSeq.of(value.toLong))
    case _ => JsError()
  }
  implicit val userFlagsReads: Reads[UserFlag] = {
    case JsString(x) => JsSuccess(UserFlag(x))
    case _ => JsError()
  }
  implicit val isDeliveryReads: Reads[IsDelivery] = {
    case JsBoolean(x) => JsSuccess(IsDelivery(x))
    case _ => JsError()
  }
  implicit val eventIdReads: Reads[EventId] = {
    case JsString(x) => safely(EventId.of(x))
    case _ => JsError()
  }
  implicit val isAppendedReads: Reads[IsAppended] = {
    case JsBoolean(x) => JsSuccess(IsAppended(x))
    case _ => JsError()
  }

  implicit def scopeMapReads[V](implicit vr: Reads[V]): Reads[Map[JavaQuota.Scope, V]] =
    Reads.mapReads[JavaQuota.Scope, V] { str =>
      Json.fromJson[JavaQuota.Scope](JsString(str))
    }

  implicit def scopeMapWrite[V](implicit vr: Writes[V]): Writes[Map[JavaQuota.Scope, V]] =
    (m: Map[JavaQuota.Scope, V]) => {
      JsObject(m.map { case (k, v) => (k.toString, vr.writes(v)) }.toSeq)
    }


  implicit def scopeMapReadsACL[V](implicit vr: Reads[V]): Reads[Map[JavaMailboxACL.EntryKey, V]] =
    Reads.mapReads[JavaMailboxACL.EntryKey, V] { str =>
      Json.fromJson[JavaMailboxACL.EntryKey](JsString(str))
    }

  implicit def scopeMapWriteACL[V](implicit vr: Writes[V]): Writes[Map[JavaMailboxACL.EntryKey, V]] =
    (m: Map[JavaMailboxACL.EntryKey, V]) => {
      JsObject(m.map { case (k, v) => (k.toString, vr.writes(v)) }.toSeq)
    }

  implicit def scopeMessageUidMapReads[V](implicit vr: Reads[V]): Reads[Map[MessageUid, V]] =
    Reads.mapReads[MessageUid, V] { str =>
      safely(MessageUid.of(str.toLong))
    }

  implicit def scopeMessageUidMapWrite[V](implicit vr: Writes[V]): Writes[Map[MessageUid, V]] =
    (m: Map[MessageUid, V]) => {
      JsObject(m.map { case (k, v) => (String.valueOf(k.asLong()), vr.writes(v)) }.toSeq)
    }

  implicit val flagsReads: Reads[Flags] = Json.reads[Flags]
  implicit val aclDiffReads: Reads[ACLDiff] = Json.reads[ACLDiff]
  // DTOs.Quota is an F-bounded generic case class: under Scala 3, the Mirror.Product synthesized
  // on its companion instantiates T/U with Nothing, making Mirror.fromProduct unconditionally
  // throw ClassCastException("Cannot cast to scala.Nothing"). play-json Json.reads relies on that
  // mirror to build instances, so derive the Quota reads by hand.
  private def quotaReads[T <: QuotaLimitValue[T], U <: QuotaUsageValue[U, T]](implicit usageReads: Reads[U], limitReads: Reads[T]): Reads[DTOs.Quota[T, U]] =
    ((__ \ "used").read[U])
      .and((__ \ "limit").read[T])
      .and((__ \ "limits").read[Map[JavaQuota.Scope, T]])
      .apply((used: U, limit: T, limits: Map[JavaQuota.Scope, T]) => DTOs.Quota[T, U](used, limit, limits))

  implicit val quotaCReads: Reads[DTOs.Quota[QuotaCountLimit, QuotaCountUsage]] = quotaReads[QuotaCountLimit, QuotaCountUsage]
  implicit val quotaSReads: Reads[DTOs.Quota[QuotaSizeLimit, QuotaSizeUsage]] = quotaReads[QuotaSizeLimit, QuotaSizeUsage]
  implicit val mailboxPathReads: Reads[DTOs.MailboxPath] = Json.reads[DTOs.MailboxPath]
  implicit val mailboxACLReads: Reads[DTOs.MailboxACL] = Json.reads[DTOs.MailboxACL]
  implicit val messageMetaDataReads: Reads[DTOs.MessageMetaData] = Json.reads[DTOs.MessageMetaData]
  implicit val updatedFlagsReads: Reads[DTOs.UpdatedFlags] = Json.reads[DTOs.UpdatedFlags]

  private class EventSerializerPrivateWrapper {
    private val mailboxACLUpdatedF: OFormat[DTO.MailboxACLUpdated] = Json.format[DTO.MailboxACLUpdated]
    private val mailboxAddedF: OFormat[DTO.MailboxAdded] = Json.format[DTO.MailboxAdded]
    private val mailboxDeletionF: OFormat[DTO.MailboxDeletion] = Json.format[DTO.MailboxDeletion]
    private val mailboxRenamedF: OFormat[DTO.MailboxRenamed] = Json.format[DTO.MailboxRenamed]
    private val quotaUsageUpdatedF: OFormat[DTO.QuotaUsageUpdatedEvent] = Json.format[DTO.QuotaUsageUpdatedEvent]
    private val addedF: OFormat[DTO.Added] = Json.format[DTO.Added]
    private val expungedF: OFormat[DTO.Expunged] = Json.format[DTO.Expunged]
    private val messageMoveEventF: OFormat[DTO.MessageMoveEvent] = Json.format[DTO.MessageMoveEvent]
    private val flagsUpdatedF: OFormat[DTO.FlagsUpdated] = Json.format[DTO.FlagsUpdated]
    private val mailboxSubscribedEventF: OFormat[DTO.MailboxSubscribedEvent] = Json.format[DTO.MailboxSubscribedEvent]
    private val mailboxUnSubscribedEventF: OFormat[DTO.MailboxUnSubscribedEvent] = Json.format[DTO.MailboxUnSubscribedEvent]
    private implicit val messageContentDeletionEventF: OFormat[DTO.MessageContentDeletionEvent] = Json.format[DTO.MessageContentDeletionEvent]
    private val messageUnreferencedEventF: OFormat[DTO.MessageUnreferencedEvent] = Json.format[DTO.MessageUnreferencedEvent]

    implicit val eventOFormat: OFormat[Event] = OFormat(
      Reads[Event] {
        case JsObject(singleField) if singleField.size == 1 => singleField.head match {
          case ("MailboxACLUpdated", payload) => mailboxACLUpdatedF.reads(payload)
          case ("MailboxAdded", payload) => mailboxAddedF.reads(payload)
          case ("MailboxDeletion", payload) => mailboxDeletionF.reads(payload)
          case ("MailboxRenamed", payload) => mailboxRenamedF.reads(payload)
          case ("QuotaUsageUpdatedEvent", payload) => quotaUsageUpdatedF.reads(payload)
          case ("Added", payload) => addedF.reads(payload)
          case ("Expunged", payload) => expungedF.reads(payload)
          case ("MessageMoveEvent", payload) => messageMoveEventF.reads(payload)
          case ("FlagsUpdated", payload) => flagsUpdatedF.reads(payload)
          case ("MailboxSubscribedEvent", payload) => mailboxSubscribedEventF.reads(payload)
          case ("MailboxUnSubscribedEvent", payload) => mailboxUnSubscribedEventF.reads(payload)
          case ("MessageContentDeletionEvent", payload) => messageContentDeletionEventF.reads(payload)
          case ("MessageUnreferencedEvent", payload) => messageUnreferencedEventF.reads(payload)
          case (unknown, _) => JsError(s"unknown event type: $unknown")
        }
        case _ => JsError("expected a single-key object describing an event")
      },
      OWrites[Event] {
        case e: DTO.MailboxACLUpdated => JsObject(Seq("MailboxACLUpdated" -> mailboxACLUpdatedF.writes(e)))
        case e: DTO.MailboxAdded => JsObject(Seq("MailboxAdded" -> mailboxAddedF.writes(e)))
        case e: DTO.MailboxDeletion => JsObject(Seq("MailboxDeletion" -> mailboxDeletionF.writes(e)))
        case e: DTO.MailboxRenamed => JsObject(Seq("MailboxRenamed" -> mailboxRenamedF.writes(e)))
        case e: DTO.QuotaUsageUpdatedEvent => JsObject(Seq("QuotaUsageUpdatedEvent" -> quotaUsageUpdatedF.writes(e)))
        case e: DTO.Added => JsObject(Seq("Added" -> addedF.writes(e)))
        case e: DTO.Expunged => JsObject(Seq("Expunged" -> expungedF.writes(e)))
        case e: DTO.MessageMoveEvent => JsObject(Seq("MessageMoveEvent" -> messageMoveEventF.writes(e)))
        case e: DTO.FlagsUpdated => JsObject(Seq("FlagsUpdated" -> flagsUpdatedF.writes(e)))
        case e: DTO.MailboxSubscribedEvent => JsObject(Seq("MailboxSubscribedEvent" -> mailboxSubscribedEventF.writes(e)))
        case e: DTO.MailboxUnSubscribedEvent => JsObject(Seq("MailboxUnSubscribedEvent" -> mailboxUnSubscribedEventF.writes(e)))
        case e: DTO.MessageContentDeletionEvent => JsObject(Seq("MessageContentDeletionEvent" -> messageContentDeletionEventF.writes(e)))
        case e: DTO.MessageUnreferencedEvent => JsObject(Seq("MessageUnreferencedEvent" -> messageUnreferencedEventF.writes(e)))
      })

    def toJson(event: Event): String = Json.toJson(event).toString()
    def toJson(event: Iterable[Event]): String = Json.toJson(event).toString()
    def toJsonBytes(event: Event): Array[Byte] = Json.toBytes(Json.toJson(event))
    def toJsonBytes(event: Iterable[Event]): Array[Byte] = Json.toBytes(Json.toJson(event))
    def fromJson(json: String): JsResult[Event] = safely(Json.parse(json)).flatMap(Json.fromJson[Event](_))
    def fromJsonAsEvents(json: String): JsResult[List[Event]] = if (json.startsWith("{")) {
      fromJson(json).map(event => List(event))
    } else {
      safely(Json.parse(json)).flatMap(Json.fromJson[List[Event]](_))
    }
  }

  private val eventSerializerPrivateWrapper = new EventSerializerPrivateWrapper()
  def toJson(event: JavaEvent): String = eventSerializerPrivateWrapper.toJson(ScalaConverter.toScala(event))
  def toJson(event: util.Collection[JavaEvent]): String = eventSerializerPrivateWrapper.toJson(event.asScala.map(ScalaConverter.toScala))
  def toJsonBytes(event: JavaEvent): Array[Byte] = eventSerializerPrivateWrapper.toJsonBytes(ScalaConverter.toScala(event))
  def toJsonBytes(event: util.Collection[JavaEvent]): Array[Byte] = eventSerializerPrivateWrapper.toJsonBytes(event.asScala.map(ScalaConverter.toScala))
  def fromJson(json: String): JsResult[JavaEvent] = eventSerializerPrivateWrapper.fromJson(json)
    .flatMap(event => safely(event.toJava))
  def fromJsonAsEvents(json: String): JsResult[List[JavaEvent]] = eventSerializerPrivateWrapper.fromJsonAsEvents(json)
    .flatMap(events => safely(events.map(_.toJava)))
}

class MailboxEventSerializer @Inject()(mailboxIdFactory: MailboxId.Factory, messageIdFactory: MessageId.Factory, quotaRootDeserializer: QuotaRootDeserializer) extends EventSerializer {
  private val jsonSerialize = new JsonSerialize(mailboxIdFactory, messageIdFactory, quotaRootDeserializer)

  override def toJson(event: JavaEvent): SerializationResult =
    try {
      val serializedEvent: String = jsonSerialize.toJson(event)
      new SerializationResult.Success(serializedEvent)
    } catch {
      case exception: Exception => new SerializationResult.Failure(exception.getMessage)
    }

  override def toJsonBytes(event: JavaEvent): SerializationResult =
    try {
      val serializedBytesEvent: Array[Byte] = jsonSerialize.toJsonBytes(event)
      new SerializationResult.SuccessBytes(serializedBytesEvent)
    } catch {
      case exception: Exception => new SerializationResult.Failure(exception.getMessage)
    }

  override def toJsonBytes(event: util.Collection[JavaEvent]): SerializationResult =
    try {
      val serializedBytesEvents: Array[Byte] = jsonSerialize.toJsonBytes(event)
      new SerializationResult.SuccessBytes(serializedBytesEvents)
    } catch {
      case exception: Exception => new SerializationResult.Failure(exception.getMessage)
    }

  def fromJson(json: String): JsResult[JavaEvent] = jsonSerialize.fromJson(json)

  override def toJson(event: util.Collection[JavaEvent]): SerializationResult =
    try {
      val serializedEvents: String = jsonSerialize.toJson(event)
      new SerializationResult.Success(serializedEvents)
    } catch {
      case exception: Exception => new SerializationResult.Failure(exception.getMessage)
    }

  override def asEvents(serialized: String): DeserializationResult =
    Try(jsonSerialize.fromJsonAsEvents(serialized)).toOption
      .flatMap(_.asOpt)
      .map[DeserializationResult](events => new DeserializationResult.SuccessList(events.asJava))
      .getOrElse(new DeserializationResult.Failure(s"Could not deserialize events: $serialized"))

  override def asEvent(serialized: String): DeserializationResult =
    Try(fromJson(serialized)).toOption
      .flatMap(_.asOpt)
      .map[DeserializationResult](event => new DeserializationResult.Success(event))
      .getOrElse(new DeserializationResult.Failure(s"Could not deserialize event: $serialized"))
}
