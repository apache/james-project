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

import com.google.common.collect.ImmutableList
import eu.timepit.refined.auto._
import jakarta.inject.Inject
import jakarta.mail.Flags
import org.apache.james.jmap.core.SetError.SetErrorDescription
import org.apache.james.jmap.core.{ClientId, Properties, SetError}
import org.apache.james.jmap.json.EmailSetSerializer
import org.apache.james.jmap.mail.KeywordsFactory.LENIENT_KEYWORDS_FACTORY
import org.apache.james.jmap.mail.{EmailSet, EmailSetRequest, EmailWithoutMailboxException, Keyword, Keywords, MailboxIds, UnparsedMessageId, ValidatedEmailSetUpdate}
import org.apache.james.jmap.method.EmailSetUpdatePerformer.{EmailUpdateFailure, EmailUpdateResult, EmailUpdateResults, EmailUpdateSuccess, RANGE_THRESHOLD}
import org.apache.james.jmap.method.SetTargetResolver.{ConflictingUpdateTargetsException, UnresolvedReferenceException}
import org.apache.james.jmap.routes.ProcessingContext
import org.apache.james.mailbox.MessageManager.FlagsUpdateMode
import org.apache.james.mailbox.exception.{MailboxNotFoundException, OverQuotaException, TooManyUserFlagsException}
import org.apache.james.mailbox.model.{ComposedMessageIdWithMetaData, MailboxId, MessageId, MessageRange}
import org.apache.james.mailbox.{MailboxManager, MailboxSession, MessageIdManager, MessageManager}
import org.apache.james.util.AuditTrail
import org.slf4j.LoggerFactory
import play.api.libs.json.JsObject
import reactor.core.scala.publisher.{SFlux, SMono}

import scala.jdk.CollectionConverters._

object EmailSetUpdatePerformer {
  private val LOGGER = LoggerFactory.getLogger(classOf[EmailSetUpdatePerformer])
  private val RANGE_THRESHOLD = Option(System.getProperty("james.jmap.email.set.range.threshold")).map(s => s.toInt).getOrElse(3)
  trait EmailUpdateResult
  case class EmailUpdateSuccess(messageId: MessageId) extends EmailUpdateResult
  case class EmailUpdateFailure(unparsedMessageId: UnparsedMessageId, e: Throwable) extends EmailUpdateResult {
    def asMessageSetError: SetError = e match {
      case e: UnresolvedReferenceException =>
        LOGGER.info("Email/set update failed: {}", e.getMessage)
        e.asSetError
      case e: ConflictingUpdateTargetsException =>
        LOGGER.info("Email/set update failed: {}", e.getMessage)
        SetError.invalidArguments(SetErrorDescription(e.getMessage))
      case e: EmailWithoutMailboxException =>
        LOGGER.info("Email/set update would leave an email in no mailbox")
        SetError.invalidProperties(SetErrorDescription(e.getMessage), Some(Properties("mailboxIds")))
      case e: IllegalArgumentException =>
        LOGGER.info("Illegal argument in Email/set update", e)
        SetError.invalidPatch(SetErrorDescription(s"Message update is invalid: ${e.getMessage}"))
      case e: MailboxNotFoundException =>
        LOGGER.info("Mailbox not found in Email/set update", e)
        SetError.notFound(SetErrorDescription(s"Mailbox not found"))
      case e: MessageNotFoundException =>
        LOGGER.info(s"Message not found in Email/set update: ${e.messageId.serialize()}")
        SetError.notFound(SetErrorDescription(s"Cannot find message with messageId: ${e.messageId.serialize()}"))
      case e: OverQuotaException =>
        LOGGER.info(s"Overquota in email set update")
        SetError.overQuota(SetErrorDescription(e.getMessage))
      case e: TooManyUserFlagsException =>
        LOGGER.info(s"Too many keywords in Email/set update: ${e.getMessage}")
        SetError.tooManyKeywords(SetErrorDescription(e.getMessage))
      case _ =>
        LOGGER.error("Failed to update email", e)
        SetError.serverFail(SetErrorDescription(e.getMessage))
    }
  }
  case class EmailUpdateResults(results: Seq[EmailUpdateResult]) {
    def updated: Option[Map[MessageId, Unit]] =
      Option(results.flatMap{
        case result: EmailUpdateSuccess => Some(result.messageId, ())
        case _ => None
      }.toMap)
        .filter(_.nonEmpty)

    def notUpdated: Option[Map[UnparsedMessageId, SetError]] =
      Option(results.flatMap{
        case failure: EmailUpdateFailure => Some((failure.unparsedMessageId, failure.asMessageSetError))
        case _ => None
      }.toMap)
        .filter(_.nonEmpty)
  }
}

/**
 * Flags to remove then to add for a keyword update of a message, each mailbox of the message keeping its other flags:
 * IMAP flags that are not JMAP keywords, \Deleted and \Recent.
 */
private case class FlagsDelta(toAdd: Flags, toRemove: Flags) {
  /**
   * The delta is applied in two steps (removal then addition): check the end result against the user flags limit
   * first, so that a rejected update leaves the message untouched.
   */
  def validateUserFlagsLimit(storedMetaData: Iterable[ComposedMessageIdWithMetaData]): SMono[Unit] =
    SMono.fromCallable(() => storedMetaData.foreach(metaData => {
      val newFlags = new Flags(metaData.getFlags)
      newFlags.remove(toRemove)
      newFlags.add(toAdd)
      TooManyUserFlagsException.validate(metaData.getFlags, newFlags)
    })).`then`()
}

private object FlagsDelta {
  def of(update: ValidatedEmailSetUpdate, storedMetaData: Iterable[ComposedMessageIdWithMetaData]): FlagsDelta = {
    val storedKeywords: Iterable[Set[Keyword]] = storedMetaData.map(m => keywordsOf(m.getFlags))
    // Keywords set in at least one mailbox: this is the keywords of the message as JMAP reads them
    val unionKeywords: Set[Keyword] = storedKeywords.foldLeft(Set[Keyword]())(_ ++ _)
    // Keywords set in every mailbox: adding them is a no-op
    val intersectionKeywords: Set[Keyword] = storedKeywords.reduceOption(_ intersect _).getOrElse(Set())
    val newKeywords: Set[Keyword] = update.keywordsTransformation.apply(Keywords(unionKeywords)).getKeywords

    val keywordsToAdd: Set[Keyword] = update.update.keywords
      .map(_.getKeywords)
      .orElse(update.update.keywordsToAdd.map(_.getKeywords))
      .getOrElse(Set()) -- intersectionKeywords
    val keywordsToRemove: Set[Keyword] = unionKeywords -- newKeywords

    FlagsDelta(toAdd = Keywords(keywordsToAdd).asFlags,
      toRemove = flagsToRemove(keywordsToRemove, storedFlags(storedMetaData)))
  }

  def storedFlags(storedMetaData: Iterable[ComposedMessageIdWithMetaData]): Flags =
    storedMetaData.foldLeft(new Flags())((flags: Flags, m: ComposedMessageIdWithMetaData) => {
      flags.add(m.getFlags)
      flags
    })

  /**
   * The flags JMAP reads as these keywords: their flag, plus the stored user flags JMAP reads as one of them,
   * for instance the user flag $SEEN for the $seen keyword. Keywords that are not stored need no removal.
   */
  def flagsToRemove(keywords: Set[Keyword], storedFlags: Flags): Flags = {
    val flags = new Flags()
    keywords.intersect(keywordsOf(storedFlags))
      .foreach(keyword => flags.add(keyword.asFlags))
    storedFlags.getUserFlags
      .filter(userFlag => Keyword.parse(userFlag).toOption.exists(keywords.contains))
      .foreach(userFlag => flags.add(userFlag))
    flags
  }

  def isEmpty(flags: Flags): Boolean = flags.getSystemFlags.isEmpty && flags.getUserFlags.isEmpty

  private def keywordsOf(flags: Flags): Set[Keyword] = LENIENT_KEYWORDS_FACTORY.fromFlags(flags).get.getKeywords
}

class EmailSetUpdatePerformer @Inject() (serializer: EmailSetSerializer,
                              messageIdManager: MessageIdManager,
                              mailboxManager: MailboxManager,
                              messageIdFactory: MessageId.Factory) {

  def update(emailSetRequest: EmailSetRequest, mailboxSession: MailboxSession, processingContext: ProcessingContext): SMono[EmailUpdateResults] = {
    emailSetRequest.update
      .filter(_.nonEmpty)
      .map(update(_, mailboxSession, processingContext))
      .getOrElse(SMono.just(EmailUpdateResults(Seq())))
  }

  private def update(updates: Map[UnparsedMessageId, JsObject], session: MailboxSession, processingContext: ProcessingContext): SMono[EmailUpdateResults] = {
    // Targets are resolved, and update keys resolving to the same email rejected, before updates are grouped by email
    val validatedUpdates: List[Either[EmailUpdateFailure, (MessageId, ValidatedEmailSetUpdate)]] =
      SetTargetResolver.updates(updates.toSeq, EmailTargets.keys, processingContext)
        .map(target => {
          val unparsedMessageId = target.errorKey
          target.resolution
            .left.map(e => EmailUpdateFailure(unparsedMessageId, e))
            .flatMap { case (_, json) => EmailSet.parse(messageIdFactory)(unparsedMessageId)
              .toEither
              .left.map(e => EmailUpdateFailure(unparsedMessageId, e))
              .flatMap(id => serializer.deserializeEmailSetUpdate(json)
                .asEither.left.map(e => new IllegalArgumentException(e.toString))
                .flatMap(_.validate)
                .fold(e => Left(EmailUpdateFailure(unparsedMessageId, e)),
                  emailSetUpdate => Right((id, emailSetUpdate))))
            }
        })
        .toList
    val failures: List[EmailUpdateFailure] = validatedUpdates.flatMap({
      case Left(e) => Some(e)
      case _ => None
    })
    val validUpdates: List[(MessageId, ValidatedEmailSetUpdate)] = validatedUpdates.flatMap({
      case Right(pair) => Some(pair)
      case _ => None
    })

    val requestedIds: Set[MessageId] = validUpdates.map(_._1).toSet

    for {
      updates <- SFlux.fromPublisher(messageIdManager.messagesMetadata(requestedIds.asJavaCollection, session))
        .filter(metaData => requestedIds.contains(metaData.getComposedMessageId.getMessageId))
        .collectMultimap(metaData => metaData.getComposedMessageId.getMessageId)
        .flatMap(doUpdate(validUpdates, _, session))
    } yield {
      EmailUpdateResults(updates ++ failures)
    }
  }

  private def doUpdate(validUpdates: List[(MessageId, ValidatedEmailSetUpdate)],
                       metaData: Map[MessageId, Iterable[ComposedMessageIdWithMetaData]],
                       session: MailboxSession): SMono[Seq[EmailUpdateResult]] = {
    val sameUpdate: Boolean = validUpdates.map(_._2).distinctBy(_.update).size == 1
    val singleMailbox: Boolean = metaData.values.flatten.map(_.getComposedMessageId.getMailboxId).toSet.size == 1

    if (sameUpdate && singleMailbox && validUpdates.size > RANGE_THRESHOLD) {
      val update: ValidatedEmailSetUpdate = validUpdates.map(_._2).headOption.get
      val ranges: List[MessageRange] = asRanges(metaData)
      val mailboxId: MailboxId = metaData.values.flatten.map(_.getComposedMessageId.getMailboxId).headOption.get

      if (update.update.isOnlyFlagAddition) {
        updateFlagsByRange(mailboxId, update.update.keywordsToAdd.get.asFlags, ranges, metaData, FlagsUpdateMode.ADD, session)
      } else if (update.update.isOnlyFlagRemoval) {
        val flagsToRemove = FlagsDelta.flagsToRemove(update.update.keywordsToRemove.get.getKeywords, FlagsDelta.storedFlags(metaData.values.flatten))
        updateFlagsByRange(mailboxId, flagsToRemove, ranges, metaData, FlagsUpdateMode.REMOVE, session)
      } else if (update.update.isOnlyMove) {
        moveByRange(mailboxId, update, ranges, metaData, session)
      } else {
        updateEachMessage(validUpdates, metaData, session)
      }
    } else {
      updateEachMessage(validUpdates, metaData, session)
    }
  }

  private def asRanges(metaData: Map[MessageId, Iterable[ComposedMessageIdWithMetaData]]) =
    MessageRange.toRanges(metaData.values
      .flatten.map(_.getComposedMessageId.getUid)
      .toList.distinct.asJava)
      .asScala.toList

  private def updateFlagsByRange(mailboxId: MailboxId,
                                 flags: => Flags,
                                 ranges: List[MessageRange],
                                 metaData: Map[MessageId, Iterable[ComposedMessageIdWithMetaData]],
                                 updateMode: FlagsUpdateMode,
                                 session: MailboxSession): SMono[Seq[EmailUpdateResult]] = {
    val messageIds = metaData.keys.toSeq
    SMono(mailboxManager.getMailboxReactive(mailboxId, session))
      .flatMap(mailbox => SMono(mailbox.setFlagsReactive(flags, updateMode, ranges.asJava, session)).map(_ => ()))
      .`then`(SMono.just(messageIds.map(EmailUpdateSuccess)))
      .onErrorResume(e => SMono.just(messageIds.map(id => EmailUpdateFailure(EmailSet.asUnparsed(id), e))))
  }

  private def moveByRange(mailboxId: MailboxId,
                          update: ValidatedEmailSetUpdate,
                          ranges: List[MessageRange],
                          metaData: Map[MessageId, Iterable[ComposedMessageIdWithMetaData]],
                          session: MailboxSession): SMono[Seq[EmailUpdateResult]] = {
    val targetId: MailboxId = update.update.mailboxIds.get.value.headOption.get
    val messageIds = metaData.keys.toSeq

    if (targetId.equals(mailboxId)) {
      // The messages are already in the target mailbox: moving them onto themselves would only re-assign their UIDs
      SMono.just(messageIds.map(EmailUpdateSuccess))
    } else {
      SMono(mailboxManager.moveMessagesReactive(ranges.asJava, mailboxId, targetId, session)).map(_ => ())
        .`then`(SMono.just(messageIds.map(EmailUpdateSuccess)))
        .doOnSuccess(_ => auditMove(messageIds, Seq(mailboxId), Seq(targetId), session))
        .onErrorResume(e => SMono.just(messageIds.map(id => EmailUpdateFailure(EmailSet.asUnparsed(id), e))))
    }
  }

  private def updateByRange(ranges: List[MessageRange],
                            metaData: Map[MessageId, Iterable[ComposedMessageIdWithMetaData]],
                            operation: MessageRange => SMono[Unit]): SMono[Seq[EmailUpdateResult]] =
    SFlux.fromIterable(ranges)
      .concatMap(range => {
        val messageIds = metaData.filter(entry => entry._2.exists(composedId => range.includes(composedId.getComposedMessageId.getUid)))
          .keys
          .toSeq
        operation.apply(range)
          .`then`(SMono.just(messageIds.map(EmailUpdateSuccess)))
          .onErrorResume(e => SMono.just(messageIds.map(id => EmailUpdateFailure(EmailSet.asUnparsed(id), e))))
      })
      .reduce(Seq[EmailUpdateResult]())( _ ++ _)

  private def updateEachMessage(validUpdates: List[(MessageId, ValidatedEmailSetUpdate)],
                                metaData: Map[MessageId, Iterable[ComposedMessageIdWithMetaData]],
                                session: MailboxSession): SMono[Seq[EmailUpdateResult]] =
    SFlux.fromIterable(validUpdates)
      .concatMap[EmailUpdateResult]({
        case (messageId, updatePatch) =>
          SMono.defer(() => updateSingleMessage(messageId, updatePatch, metaData.get(messageId).toList.flatten, session))
            .onErrorResume(e => SMono.just[EmailUpdateResult](EmailUpdateFailure(EmailSet.asUnparsed(messageId), e)))
      })
      .collectSeq()

  private def updateSingleMessage(messageId: MessageId, update: ValidatedEmailSetUpdate, storedMetaData: List[ComposedMessageIdWithMetaData], session: MailboxSession): SMono[EmailUpdateResult] = {
    val mailboxIds: MailboxIds = MailboxIds(storedMetaData.map(metaData => metaData.getComposedMessageId.getMailboxId))

    if (mailboxIds.value.isEmpty) {
      SMono.just[EmailUpdateResult](EmailUpdateFailure(EmailSet.asUnparsed(messageId), MessageNotFoundException(messageId)))
    } else if (update.update.isMailboxUpdate && update.mailboxIdsTransformation.apply(mailboxIds).value.isEmpty) {
      SMono.just[EmailUpdateResult](EmailUpdateFailure(EmailSet.asUnparsed(messageId), new EmailWithoutMailboxException()))
    } else {
      if (update.update.isMailboxUpdate && update.update.isFlagUpdate) {
        // JAMS-3728 Handling move nd flags update at once prevents data race
        val targetIds = update.mailboxIdsTransformation.apply(mailboxIds)
        val flagsUpdate = FlagsDelta.of(update, storedMetaData)
        flagsUpdate.validateUserFlagsLimit(storedMetaData)
          .`then`(SMono(messageIdManager.updateEmail(messageId, targetIds.value.asJava, flagsUpdate.toAdd, flagsUpdate.toRemove, session)))
          .`then`(SMono.just[EmailUpdateResult](EmailUpdateSuccess(messageId)))
          .doOnSuccess(_ => auditMove(Seq(messageId), mailboxIds.value, targetIds.value, session))
          .onErrorResume(e => SMono.just[EmailUpdateResult](EmailUpdateFailure(EmailSet.asUnparsed(messageId), e)))
          .switchIfEmpty(SMono.just[EmailUpdateResult](EmailUpdateSuccess(messageId)))
      } else {
        updateFlags(messageId, update, mailboxIds, storedMetaData, session)
          .flatMap {
            case failure: EmailUpdateFailure => SMono.just[EmailUpdateResult](failure)
            case _: EmailUpdateSuccess => updateMailboxIds(messageId, update, mailboxIds, session)
          }
          .onErrorResume(e => SMono.just[EmailUpdateResult](EmailUpdateFailure(EmailSet.asUnparsed(messageId), e)))
          .switchIfEmpty(SMono.just[EmailUpdateResult](EmailUpdateSuccess(messageId)))
      }
    }
  }

  private def updateMailboxIds(messageId: MessageId, update: ValidatedEmailSetUpdate, mailboxIds: MailboxIds, session: MailboxSession): SMono[EmailUpdateResult] =
    if (update.update.isMailboxUpdate) {
      val targetIds = update.mailboxIdsTransformation.apply(mailboxIds)
      SMono(messageIdManager.setInMailboxesReactive(messageId, targetIds.value.asJava, session))
        .`then`(SMono.just[EmailUpdateResult](EmailUpdateSuccess(messageId)))
        .doOnSuccess(_ => auditMove(Seq(messageId), mailboxIds.value, targetIds.value, session))
        .onErrorResume(e => SMono.just[EmailUpdateResult](EmailUpdateFailure(EmailSet.asUnparsed(messageId), e)))
        .switchIfEmpty(SMono.just[EmailUpdateResult](EmailUpdateSuccess(messageId)))
    } else {
      SMono.just[EmailUpdateResult](EmailUpdateSuccess(messageId))
    }

  private def auditMove(messageIds: Iterable[MessageId], fromIds: Iterable[MailboxId], toIds: Iterable[MailboxId], session: MailboxSession): Unit = {
    val from = fromIds.map(_.serialize()).mkString(", ")
    val to = toIds.map(_.serialize()).mkString(", ")
    messageIds.foreach { msgId =>
      AuditTrail.entry()
        .username(() => session.getUser.asString())
        .protocol("JMAP")
        .action("Email/set move")
        .parameters(() => com.google.common.collect.ImmutableMap.of(
          "messageId", msgId.serialize(),
          "from", from,
          "to", to))
        .log("Email moved between mailboxes")
    }
  }

  private def updateFlags(messageId: MessageId, update: ValidatedEmailSetUpdate, mailboxIds: MailboxIds, storedMetaData: List[ComposedMessageIdWithMetaData], session: MailboxSession): SMono[EmailUpdateResult] =
    if (update.update.isFlagUpdate) {
      val flagsUpdate = FlagsDelta.of(update, storedMetaData)
      val targetMailboxIds = ImmutableList.copyOf(mailboxIds.value.asJavaCollection)

      flagsUpdate.validateUserFlagsLimit(storedMetaData)
        .`then`(setFlagsIfAny(flagsUpdate.toRemove, FlagsUpdateMode.REMOVE, messageId, targetMailboxIds, session))
        .`then`(setFlagsIfAny(flagsUpdate.toAdd, FlagsUpdateMode.ADD, messageId, targetMailboxIds, session))
        .`then`(SMono.just[EmailUpdateResult](EmailUpdateSuccess(messageId)))
    } else {
      SMono.just[EmailUpdateResult](EmailUpdateSuccess(messageId))
    }

  private def setFlagsIfAny(flags: Flags, updateMode: FlagsUpdateMode, messageId: MessageId, mailboxIds: ImmutableList[MailboxId], session: MailboxSession): SMono[Unit] =
    if (FlagsDelta.isEmpty(flags)) {
      SMono.empty
    } else {
      SMono(messageIdManager.setFlagsReactive(flags, updateMode, messageId, mailboxIds, session)).`then`()
    }
}

private[method] object EmailTargets {
  val keys: SetTargetResolver.TargetKeys[UnparsedMessageId] =
    SetTargetResolver.TargetKeys("email", _.id.value, serverId => UnparsedMessageId(serverId.value))

  def conflictingUpdateTargets(request: EmailSetRequest, context: ProcessingContext): Either[IllegalArgumentException, Unit] =
    SetTargetResolver.conflictingUpdateTargets(
      targets = request.update.toSeq.flatMap(_.keys),
      localCreationIds = request.create.toSeq.flatMap(_.keys).map(id => ClientId(id.id)).toSet,
      keys = keys,
      context = context)
}
