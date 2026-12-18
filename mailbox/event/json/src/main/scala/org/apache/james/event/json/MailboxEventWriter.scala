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

import java.util.{Collection => JavaCollection, Map => JavaMap}

import com.fasterxml.jackson.core.JsonGenerator
import jakarta.mail.Flags
import org.apache.james.core.quota.{QuotaLimitValue, QuotaUsageValue}
import org.apache.james.events.Event
import org.apache.james.mailbox.MessageUid
import org.apache.james.mailbox.events.MailboxEvents.{Added, Expunged, FlagsUpdated, MailboxACLUpdated, MailboxAdded, MailboxDeletion, MailboxEvent, MailboxRenamed, MailboxSubscribedEvent, MailboxUnsubscribedEvent, MessageContentDeletionEvent, QuotaUsageUpdatedEvent}
import org.apache.james.mailbox.events.MessageMoveEvent
import org.apache.james.mailbox.model.{MailboxACL, MailboxPath, MessageMetaData, Quota, UpdatedFlags}

/**
 * Writes events as `{"Type": {...}}`.
 *
 * This format is read by nodes running other versions and stored in dead letters: only additions that older versions can ignore are possible.
 * [[MailboxEventReader]] is its counterpart.
 */
private class MailboxEventWriter(generator: JsonGenerator) {
  def writeEvents(events: JavaCollection[Event]): Unit = {
    generator.writeStartArray()
    events.forEach(writeEvent(_))
    generator.writeEndArray()
  }

  def writeEvent(event: Event): Unit = event match {
    case e: Added => writeTyped("Added")(writeAdded(e))
    case e: Expunged => writeTyped("Expunged")(writeExpunged(e))
    case e: FlagsUpdated => writeTyped("FlagsUpdated")(writeFlagsUpdated(e))
    case e: MailboxACLUpdated => writeTyped("MailboxACLUpdated")(writeMailboxACLUpdated(e))
    case e: MailboxAdded => writeTyped("MailboxAdded")(writeMailboxEvent(e, "mailboxPath"))
    case e: MailboxDeletion => writeTyped("MailboxDeletion")(writeMailboxDeletion(e))
    case e: MailboxRenamed => writeTyped("MailboxRenamed")(writeMailboxRenamed(e))
    case e: MessageMoveEvent => writeTyped("MessageMoveEvent")(writeMessageMoveEvent(e))
    case e: QuotaUsageUpdatedEvent => writeTyped("QuotaUsageUpdatedEvent")(writeQuotaUsageUpdatedEvent(e))
    case e: MailboxSubscribedEvent => writeTyped("MailboxSubscribedEvent")(writeMailboxEvent(e, "mailboxPath"))
    case e: MailboxUnsubscribedEvent => writeTyped("MailboxUnSubscribedEvent")(writeMailboxEvent(e, "mailboxPath"))
    case e: MessageContentDeletionEvent => writeTyped("MessageContentDeletionEvent")(writeMessageContentDeletionEvent(e))
    case _ => throw new IllegalArgumentException(s"unsupported event: $event")
  }

  private def writeAdded(event: Added): Unit = {
    writeMailboxEvent(event, "path")
    writeMessages("added", event.getAdded)
    generator.writeBooleanField("isDelivery", event.isDelivery)
    generator.writeBooleanField("isAppended", event.isAppended)
    event.movedFromMailboxId().ifPresent(id => generator.writeStringField("movedFromMailboxId", id.serialize()))
  }

  private def writeExpunged(event: Expunged): Unit = {
    writeMailboxEvent(event, "path")
    writeMessages("expunged", event.getExpunged)
    event.movedToMailboxId().ifPresent(id => generator.writeStringField("movedToMailboxId", id.serialize()))
  }

  private def writeFlagsUpdated(event: FlagsUpdated): Unit = {
    writeMailboxEvent(event, "path")
    writeArray("updatedFlags")(event.getUpdatedFlags.forEach(writeUpdatedFlags(_)))
  }

  private def writeMailboxACLUpdated(event: MailboxACLUpdated): Unit = {
    writeMailboxEvent(event, "mailboxPath")
    writeObject("aclDiff") {
      writeACLEntries("oldACL", event.getAclDiff.getOldACL)
      writeACLEntries("newACL", event.getAclDiff.getNewACL)
    }
  }

  private def writeMailboxDeletion(event: MailboxDeletion): Unit = {
    writeMailboxEvent(event, "path")
    writeMailboxACL(event.getMailboxACL)
    generator.writeStringField("quotaRoot", event.getQuotaRoot.getValue)
    generator.writeNumberField("deletedMessageCount", event.getDeletedMessageCount.asLong())
    generator.writeNumberField("totalDeletedSize", event.getTotalDeletedSize.asLong())
  }

  private def writeMailboxRenamed(event: MailboxRenamed): Unit = {
    writeMailboxEvent(event, "path")
    writePath("newPath", event.getNewPath)
  }

  private def writeMessageMoveEvent(event: MessageMoveEvent): Unit = {
    generator.writeStringField("eventId", event.getEventId.getId.toString)
    generator.writeStringField("user", event.getUsername.asString())
    writeArray("previousMailboxIds")(event.getMessageMoves.getPreviousMailboxIds.forEach(id => generator.writeString(id.serialize())))
    writeArray("targetMailboxIds")(event.getMessageMoves.getTargetMailboxIds.forEach(id => generator.writeString(id.serialize())))
    writeArray("messageIds")(event.getMessageIds.stream().distinct().forEach(id => generator.writeString(id.serialize())))
  }

  private def writeQuotaUsageUpdatedEvent(event: QuotaUsageUpdatedEvent): Unit = {
    generator.writeStringField("eventId", event.getEventId.getId.toString)
    generator.writeStringField("user", event.getUsername.asString())
    generator.writeStringField("quotaRoot", event.getQuotaRoot.getValue)
    writeQuota("countQuota", event.getCountQuota)
    writeQuota("sizeQuota", event.getSizeQuota)
    generator.writeStringField("time", event.getInstant.toString)
  }

  private def writeMessageContentDeletionEvent(event: MessageContentDeletionEvent): Unit = {
    generator.writeStringField("eventId", event.getEventId.getId.toString)
    generator.writeStringField("username", event.getUsername.asString())
    generator.writeStringField("mailboxId", event.mailboxId().serialize())
    writeMailboxACL(event.mailboxACL())
    generator.writeStringField("messageId", event.messageId().serialize())
    generator.writeNumberField("size", event.size())
    generator.writeStringField("internalDate", event.internalDate().toString)
    writeFlags("flags", event.flags())
    generator.writeBooleanField("hasAttachments", event.hasAttachments)
    event.headerBlobId().ifPresent(generator.writeStringField("headerBlobId", _))
    event.headerContent().ifPresent(generator.writeStringField("headerContent", _))
    generator.writeStringField("bodyBlobId", event.bodyBlobId())
    event.mailboxPath().ifPresent(generator.writeStringField("mailboxPath", _))
    if (!event.hasAdditionalReferences) {
      generator.writeBooleanField("hasAdditionalReferences", false)
    }
  }

  private def writeMailboxEvent(event: MailboxEvent, pathField: String): Unit = {
    generator.writeStringField("eventId", event.getEventId.getId.toString)
    generator.writeNumberField("sessionId", event.getSessionId.getValue)
    generator.writeStringField("user", event.getUsername.asString())
    writePath(pathField, event.getMailboxPath)
    generator.writeStringField("mailboxId", event.getMailboxId.serialize())
  }

  private def writePath(name: String, path: MailboxPath): Unit = writeObject(name) {
    Option(path.getNamespace).foreach(generator.writeStringField("namespace", _))
    Option(path.getUser).foreach(user => generator.writeStringField("user", user.asString()))
    generator.writeStringField("name", path.getName)
  }

  private def writeMessages(name: String, messages: JavaMap[MessageUid, MessageMetaData]): Unit = writeObject(name) {
    messages.forEach((uid, metaData) => writeObject(uid.asLong().toString)(writeMetaData(metaData)))
  }

  private def writeMetaData(metaData: MessageMetaData): Unit = {
    generator.writeNumberField("uid", metaData.getUid.asLong())
    generator.writeNumberField("modSeq", metaData.getModSeq.asLong())
    writeFlags("flags", metaData.getFlags)
    generator.writeNumberField("size", metaData.getSize)
    generator.writeStringField("internalDate", metaData.getInternalDate.toInstant.toString)
    metaData.getSaveDate.ifPresent(date => generator.writeStringField("saveDate", date.toInstant.toString))
    generator.writeStringField("messageId", metaData.getMessageId.serialize())
    Option(metaData.getThreadId).foreach(id => generator.writeStringField("threadId", id.serialize()))
  }

  private def writeUpdatedFlags(updatedFlags: UpdatedFlags): Unit = {
    generator.writeStartObject()
    generator.writeNumberField("uid", updatedFlags.getUid.asLong())
    updatedFlags.getMessageId.ifPresent(id => generator.writeStringField("messageId", id.serialize()))
    generator.writeNumberField("modSeq", updatedFlags.getModSeq.asLong())
    writeFlags("oldFlags", updatedFlags.getOldFlags)
    writeFlags("newFlags", updatedFlags.getNewFlags)
    updatedFlags.getInternalDate.ifPresent(date => generator.writeStringField("internalDate", date.toInstant.toString))
    generator.writeEndObject()
  }

  private def writeFlags(name: String, flags: Flags): Unit = writeObject(name) {
    writeArray("systemFlags")(flags.getSystemFlags.foreach(flag => generator.writeString(SystemFlags.NAMES(flag))))
    writeArray("userFlags")(flags.getUserFlags.foreach(generator.writeString(_)))
  }

  private def writeMailboxACL(acl: MailboxACL): Unit =
    Option(acl).foreach(acl => writeObject("mailboxACL")(writeACLEntries("entries", acl)))

  private def writeACLEntries(name: String, acl: MailboxACL): Unit = writeObject(name) {
    acl.getEntries.forEach((key, rights) => generator.writeStringField(key.serialize(), rights.serialize()))
  }

  private def writeQuota[T <: QuotaLimitValue[T], U <: QuotaUsageValue[U, T]](name: String, quota: Quota[T, U]): Unit = writeObject(name) {
    generator.writeNumberField("used", quota.getUsed.asLong())
    writeQuotaLimit("limit", quota.getLimit)
    writeObject("limits")(quota.getLimitByScope.forEach((scope, limit) => writeQuotaLimit(scope.name(), limit)))
  }

  private def writeQuotaLimit(name: String, limit: QuotaLimitValue[?]): Unit =
    if (limit.isUnlimited) {
      generator.writeNullField(name)
    } else {
      generator.writeNumberField(name, limit.asLong())
    }

  private def writeTyped(eventType: String)(writePayload: => Unit): Unit = {
    generator.writeStartObject()
    writeObject(eventType)(writePayload)
    generator.writeEndObject()
  }

  private def writeObject(name: String)(writeFields: => Unit): Unit = {
    generator.writeObjectFieldStart(name)
    writeFields
    generator.writeEndObject()
  }

  private def writeArray(name: String)(writeElements: => Unit): Unit = {
    generator.writeArrayFieldStart(name)
    writeElements
    generator.writeEndArray()
  }
}
