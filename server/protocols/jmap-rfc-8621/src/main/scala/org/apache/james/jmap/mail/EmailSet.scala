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
package org.apache.james.jmap.mail

import java.nio.charset.{StandardCharsets, Charset => NioCharset}
import java.util
import java.util.Date
import java.util.concurrent.atomic.AtomicLong

import cats.implicits._
import com.google.common.net.MediaType
import com.google.common.net.MediaType.{HTML_UTF_8, PLAIN_TEXT_UTF_8}
import eu.timepit.refined
import org.apache.james.core.MailAddress
import org.apache.james.jmap.api.model.Size.Size
import org.apache.james.jmap.api.model.{EmailAddress, EmailerName}
import org.apache.james.jmap.core.Id.{Id, IdConstraint}
import org.apache.james.jmap.core.{AccountId, IdOrCreationReference, SetError, TargetIdCompanion, UTCDate, UuidState}
import org.apache.james.jmap.mail.Disposition.INLINE
import org.apache.james.jmap.mail.EmailCreationRequest.KEYWORD_DRAFT
import org.apache.james.jmap.method.{SetRequest, WithAccountId}
import org.apache.james.jmap.routes.{AttachmentBlob, Blob, BlobNotFoundException, BlobResolvers, UploadedBlob}
import org.apache.james.mailbox.MailboxSession
import org.apache.james.mailbox.model.{Cid, MessageId}
import org.apache.james.mime4j.codec.EncoderUtil.Usage
import org.apache.james.mime4j.codec.{DecodeMonitor, EncoderUtil}
import org.apache.james.mime4j.dom.address.{AddressList, MailboxList, Mailbox => Mime4jMailbox}
import org.apache.james.mime4j.dom.field.{ContentIdField, ContentTypeField, FieldName}
import org.apache.james.mime4j.dom.{Entity, Message}
import org.apache.james.mime4j.field.{ContentIdFieldImpl, Fields}
import org.apache.james.mime4j.message.{BodyPartBuilder, MultipartBuilder}
import org.apache.james.mime4j.stream.{Field, NameValuePair, RawField}
import org.apache.james.mime4j.util.MimeUtil
import org.apache.james.util.ReactorUtils
import org.apache.james.util.html.HtmlTextExtractor
import org.slf4j.{Logger, LoggerFactory}
import play.api.libs.json.JsObject
import reactor.core.scala.publisher.{SFlux, SMono}

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._
import scala.util.{Right, Try, Using}

case class EmailBlobsNotFoundException(blobIds: List[BlobId]) extends RuntimeException

case class AttachmentsTooLargeException(maximumSize: Long) extends RuntimeException(
  s"Attachments of this email exceed the maximum allowed total size of $maximumSize bytes (maxSizeAttachmentsPerEmail)")

case class TooManyAttachmentsException(actualCount: Int, maximumCount: Int) extends RuntimeException(
  s"This email has $actualCount attachments while the maximum allowed is $maximumCount")

case class EmailCreationLimits(maxAttachments: Int, maxSizeAttachments: Long)

object AttachmentsSizeBudget {
  // Arrays cannot be much bigger than this
  private val MAX_READ: Long = Integer.MAX_VALUE - 8
}

/**
 * Running total of the blobs that one Email/set creation embeds (attachments, every reference counted,
 * and blob based text/html bodies).
 *
 * The size advertised by the blob is checked before anything is read, and the content is read bounded by the
 * remaining budget, so that a wrong advertised size does not make us read more than the limit.
 */
class AttachmentsSizeBudget(maximumSize: Long) {
  private val consumed: AtomicLong = new AtomicLong(0L)

  def read(blob: Blob): Array[Byte] = {
    blob.size.toOption.foreach(size => ensureFits(consumed.get() + size.value))
    val remaining: Long = maximumSize - consumed.get()
    val content: Array[Byte] = Using.resource(blob.content)(_.readNBytes(Math.min(remaining + 1, AttachmentsSizeBudget.MAX_READ).toInt))
    ensureFits(consumed.addAndGet(content.length))
    content
  }

  private def ensureFits(total: Long): Unit =
    if (total > maximumSize) {
      throw AttachmentsTooLargeException(maximumSize)
    }
}

object EmailSet {
  def asUnparsed(messageId: MessageId): UnparsedMessageId = refined.refineV[IdConstraint](messageId.serialize()) match {
    case Left(e) => throw new IllegalArgumentException(e)
    case scala.Right(value) => UnparsedMessageId(value)
  }

  def parse(messageIdFactory: MessageId.Factory)(unparsed: UnparsedMessageId): Try[MessageId] =
    Try(messageIdFactory.fromString(unparsed.id.value))
}

case class EmailCreationId(id: Id)
object UnparsedMessageId extends TargetIdCompanion[UnparsedMessageId]("UnparsedMessageId", new UnparsedMessageId(_), _.id) {
  def apply(id: Id): UnparsedMessageId = fromId(id)
}

case class UnparsedMessageId(id: IdOrCreationReference)

object SubType {
  val HTML_SUBTYPE = "html"
  val MIXED_SUBTYPE = "mixed"
  val RELATED_SUBTYPE = "related"
  val ALTERNATIVE_SUBTYPE = "alternative"
}

case class ClientPartId(id: Id)

case class ClientBody(partId: Option[ClientPartId],
                      blobId: Option[BlobId],
                      `type`: Type,
                      specificHeaders: List[EmailHeader])

case class ClientBodyWithoutHeaders(partId: Option[ClientPartId],
                                    blobId: Option[BlobId],
                                    `type`: Type) {
  def withHeaders(specificHeaders: List[EmailHeader]): ClientBody =
    ClientBody(partId, blobId, `type`, specificHeaders)
}

case class ClientEmailBodyValueWithoutHeaders(value: String,
                                              isEncodingProblem: Option[IsEncodingProblem],
                                              isTruncated: Option[IsTruncated]) {
  def withHeaders(specificHeaders: List[EmailHeader]): ClientEmailBodyValue =
    ClientEmailBodyValue(value, isEncodingProblem, isTruncated, specificHeaders)
}

case class ClientEmailBodyValue(value: String,
                                isEncodingProblem: Option[IsEncodingProblem],
                                isTruncated: Option[IsTruncated],
                                @deprecated("specificHeaders should be set on EmailBodyPart as RFC8621") specificHeaders: List[EmailHeader])

case class ClientBodyPart(value: String, specificHeaders: List[EmailHeader])

object ClientCid {
  def of(entity: Entity): Option[Cid] =
    Option(entity.getHeader.getField(FieldName.CONTENT_ID))
      .flatMap {
        case contentIdField: ContentIdField => Cid.parser().relaxed().unwrap().parse(contentIdField.getId).toScala
        case _ => None
      }
}

case class ClientCid(value: String) {
  def asField: Field = ContentIdFieldImpl.PARSER.parse(new RawField("Content-ID", value), DecodeMonitor.SILENT)
}

case class Attachment(blobId: BlobId,
                      `type`: Type,
                      name: Option[Name],
                      charset: Option[Charset],
                      disposition: Option[Disposition],
                      language: Option[Languages],
                      location: Option[Location],
                      cid: Option[ClientCid]) {

  def isInline: Boolean = disposition.contains(INLINE)
}

case class UncheckedEmail(value: String) extends AnyVal

object UncheckedEmailAddress {
  def from(addressList: AddressList): List[UncheckedEmailAddress] = Option(addressList)
    .map(addressList => from(addressList.flatten()))
    .getOrElse(List())

  def from(addressList: MailboxList): List[UncheckedEmailAddress] =
    addressList.asScala
      .toList
      .filter(address => !address.getAddress.equals(">"))  // Temporary fix for https://github.com/linagora/james-project/issues/5086
      .map(mailbox => UncheckedEmailAddress(
        name = Option(mailbox.getName).map(EmailerName.from),
        email = UncheckedEmail(mailbox.getAddress)))
}
case class UncheckedEmailAddress(name: Option[EmailerName], email: UncheckedEmail) {
  def asMime4JMailbox: Mime4jMailbox = {
    // Split at the last '@': a quoted local part can hold '@', and draft addresses need not be valid ones
    val atIndex = email.value.lastIndexOf('@')
    val (localPart, domainPart) = if (atIndex < 0) {
      (email.value, "")
    } else {
      (email.value.substring(0, atIndex), email.value.substring(atIndex + 1))
    }
    new Mime4jMailbox(name.map(_.value).orNull, localPart, domainPart)
  }

  def validate: Either[IllegalArgumentException, EmailAddress] =
    Try(new MailAddress(email.value))
      .map(email => EmailAddress(name, email))
      .toEither match {
      case scala.Right(value) => scala.Right(value)
      case Left(e) => Left(new IllegalArgumentException(s"Invalid email address `${email.value}`", e))
    }
}

case class UncheckedAddressesHeaderValue(value: List[UncheckedEmailAddress]) {
  def asMime4JMailboxList: Option[List[Mime4jMailbox]] = Some(value.map(_.asMime4JMailbox)).filter(_.nonEmpty)

  def validate: Either[IllegalArgumentException, AddressesHeaderValue] = value.map(_.validate)
    .sequence
    .map(l => AddressesHeaderValue(l))
}

case class InvalidEmailCreationPropertiesException(properties: Set[String], description: String) extends IllegalArgumentException(description)

object EmailCreationRequest {
  private val LOGGER: Logger = LoggerFactory.getLogger(classOf[EmailCreationRequest])

  val KEYWORD_DRAFT: Keyword = org.apache.james.jmap.mail.Keyword("$draft")

  private val SPECIFIC_HEADER_PREFIX: String = "header:"
  private val BODY_STRUCTURE: String = "bodyStructure"
  private val SUPPORTED_PROPERTIES: Set[String] = Set("mailboxIds", "messageId", "references", "inReplyTo", "from", "to",
    "cc", "bcc", "sender", "replyTo", "subject", "sentAt", "keywords", "receivedAt", "htmlBody", "textBody", "bodyValues",
    "attachments")

  def validateProperties(creationRequest: JsObject): Either[InvalidEmailCreationPropertiesException, JsObject] = {
    val properties: Set[String] = creationRequest.keys.toSet

    if (properties.contains(BODY_STRUCTURE)) {
      Left(InvalidEmailCreationPropertiesException(Set(BODY_STRUCTURE),
        "'bodyStructure' is not supported on Email/set create, use 'textBody', 'htmlBody' and 'attachments' instead"))
    } else {
      validateKnownProperties(creationRequest, properties)
    }
  }

  private def validateKnownProperties(creationRequest: JsObject, properties: Set[String]): Either[InvalidEmailCreationPropertiesException, JsObject] = {
    val unknownProperties: Set[String] = properties
      .filterNot(SUPPORTED_PROPERTIES.contains)
      .filterNot(_.startsWith(SPECIFIC_HEADER_PREFIX))

    if (unknownProperties.isEmpty) {
      Right(creationRequest)
    } else {
      Left(InvalidEmailCreationPropertiesException(unknownProperties,
        s"Unknown or unsupported properties on Email/set create: ${unknownProperties.toList.sorted.mkString(", ")}"))
    }
  }
}
case class EmailCreationRequest(mailboxIds: MailboxIds,
                                messageId: Option[MessageIdsHeaderValue],
                                references: Option[MessageIdsHeaderValue],
                                inReplyTo: Option[MessageIdsHeaderValue],
                                from: Option[UncheckedAddressesHeaderValue],
                                to: Option[UncheckedAddressesHeaderValue],
                                cc: Option[UncheckedAddressesHeaderValue],
                                bcc: Option[UncheckedAddressesHeaderValue],
                                sender: Option[UncheckedAddressesHeaderValue],
                                replyTo: Option[UncheckedAddressesHeaderValue],
                                subject: Option[Subject],
                                sentAt: Option[UTCDate],
                                keywords: Option[Keywords],
                                receivedAt: Option[UTCDate],
                                htmlBody: Option[List[ClientBody]],
                                textBody: Option[List[ClientBody]],
                                bodyValues: Option[Map[ClientPartId, ClientEmailBodyValue]],
                                specificHeaders: List[EmailHeader],
                                attachments: Option[List[Attachment]]) {

  def toMime4JMessage(blobResolvers: BlobResolvers,
                      htmlTextExtractor: HtmlTextExtractor,
                      mailboxSession: MailboxSession,
                      limits: EmailCreationLimits): SMono[Message] = {
    val attachmentCount: Int = attachments.map(_.size).getOrElse(0)
    if (attachmentCount > limits.maxAttachments) {
      SMono.error(TooManyAttachmentsException(attachmentCount, limits.maxAttachments))
    } else {
      buildMessage(blobResolvers, htmlTextExtractor, mailboxSession, new AttachmentsSizeBudget(limits.maxSizeAttachments))
        .onErrorResume {
          case e: BlobNotFoundException => missingBlobIds(e.blobId, blobResolvers, mailboxSession)
            .flatMap(blobIds => SMono.error[Message](EmailBlobsNotFoundException(blobIds)))
          case e => SMono.error[Message](e)
        }
    }
  }

  // RFC 8621 section 4.6: blobNotFound lists every missing blobId, while building the message stops at the first one
  private def missingBlobIds(firstMissing: BlobId, blobResolvers: BlobResolvers, mailboxSession: MailboxSession): SMono[List[BlobId]] =
    SFlux.fromIterable(referencedBlobIds.filterNot(_ == firstMissing))
      .concatMap(blobId => blobResolvers.resolve(blobId, mailboxSession)
        .map[Option[BlobId]] {
          // the content of an attachment is already open once resolved. Failing to close it does not make the blob missing.
          case attachment: AttachmentBlob =>
            Try(attachment.content.close())
            None
          case _ => None
        }
        .onErrorResume {
          case _: BlobNotFoundException => SMono.just[Option[BlobId]](Some(blobId))
          case e =>
            // this blob may well exist: log the failure, and answer with the blobs known to be missing
            EmailCreationRequest.LOGGER.warn("Failed to look up blob {} while listing the missing blobs of an Email/set create", blobId.value.value, e)
            SMono.just[Option[BlobId]](None)
        })
      .collectSeq()
      .map(otherMissing => firstMissing +: otherMissing.flatten.toList)

  private def referencedBlobIds: List[BlobId] =
    ((htmlBody.toList ++ textBody.toList).flatten.flatMap(_.blobId) ++ attachments.toList.flatten.map(_.blobId)).distinct

  private def buildMessage(blobResolvers: BlobResolvers,
                           htmlTextExtractor: HtmlTextExtractor,
                           mailboxSession: MailboxSession,
                           sizeBudget: AttachmentsSizeBudget): SMono[Message] = {

    val baseMessageBuilderPublisher: SMono[Message.Builder] = SMono.fromCallable(() => {
        val builder: Message.Builder = Message.Builder.of
        references.flatMap(_.asString).map(new RawField("References", _)).foreach(builder.setField)
        inReplyTo.flatMap(_.asString).map(new RawField("In-Reply-To", _)).foreach(builder.setField)
        subject.foreach(value => builder.setSubject(value.value))
        val maybeFrom: Option[List[Mime4jMailbox]] = from.flatMap(_.asMime4JMailboxList)
        maybeFrom.map(_.asJava).foreach(builder.setFrom)
        to.flatMap(_.asMime4JMailboxList).map(_.asJava).foreach(builder.setTo)
        cc.flatMap(_.asMime4JMailboxList).map(_.asJava).foreach(builder.setCc)
        bcc.flatMap(_.asMime4JMailboxList).map(_.asJava).foreach(builder.setBcc)
        sender.flatMap(_.asMime4JMailboxList).map(_.asJava).map(Fields.addressList(FieldName.SENDER, _)).foreach(builder.setField)
        replyTo.flatMap(_.asMime4JMailboxList).map(_.asJava).foreach(builder.setReplyTo)
        builder.setDate(sentAt.map(_.asUTC).map(_.toInstant).map(Date.from).getOrElse(new Date()))
        builder.setField(new RawField(FieldName.MESSAGE_ID, messageId.flatMap(_.asString).getOrElse(generateUniqueMessageId(maybeFrom))))
        validateSpecificHeaders(builder)
          .map(_ => {
            specificHeaders.flatMap(_.asFields).foreach(builder.addField)
            builder
          })
      })
      .flatMap(_.fold(SMono.error, SMono.just))

    for {
      maybeHtmlBody  <- validateHtmlBody(blobResolvers, mailboxSession, sizeBudget).map(Some(_)).switchIfEmpty(SMono.just(None))
      maybeTextBody  <- validateTextBody(blobResolvers, mailboxSession, sizeBudget).map(Some(_)).switchIfEmpty(SMono.just(None))
      messageBuilder <- baseMessageBuilderPublisher
      multipartBody  <- attachments match {
        case None | Some(Nil) => SMono.just(createAlternativeBody(maybeHtmlBody, maybeTextBody, htmlTextExtractor))
        case Some(attachmentList) => createMultipartWithAttachments(maybeHtmlBody, maybeTextBody, attachmentList, blobResolvers, htmlTextExtractor, mailboxSession, sizeBudget)
      }
    } yield {
      messageBuilder.setBody(multipartBody)
      messageBuilder.build()
    }
  }

  private def generateUniqueMessageId(fromAddress: Option[List[Mime4jMailbox]]): String =
    MimeUtil.createUniqueMessageId(fromAddress.flatMap(_.headOption).map(_.getDomain).orNull)

  private def createAlternativeBody(htmlBody: Option[ClientBodyPart], textBody: Option[ClientBodyPart], htmlTextExtractor: HtmlTextExtractor): MultipartBuilder = {
    val alternativeBuilder = MultipartBuilder.create(SubType.ALTERNATIVE_SUBTYPE)
    val replacement: ClientBodyPart = textBody.getOrElse(ClientBodyPart(
      htmlTextExtractor.toPlainText(htmlBody.map(_.value).getOrElse("")),
      htmlBody.map(_.specificHeaders).getOrElse(List())))
    addBodypart(alternativeBuilder, replacement, PLAIN_TEXT_UTF_8, StandardCharsets.UTF_8)
    htmlBody.foreach(text => addBodypart(alternativeBuilder, text, HTML_UTF_8, StandardCharsets.UTF_8))

    alternativeBuilder
  }

  private def addBodypart(multipartBuilder: MultipartBuilder, body: ClientBodyPart, mediaType: MediaType, charset: NioCharset): MultipartBuilder = {
    val bodyPartBuilder = BodyPartBuilder.create.setBody(body.value, charset)
      .setContentType(mediaType.withoutParameters().toString, new NameValuePair("charset", charset.name))
      .setContentTransferEncoding("quoted-printable")

    body.specificHeaders
      .flatMap(_.asFields)
      .foreach(field => bodyPartBuilder.addField(field))

    multipartBuilder.addBodyPart(bodyPartBuilder)
  }

  private def createMultipartWithAttachments(maybeHtmlBody: Option[ClientBodyPart],
                                             maybeTextBody: Option[ClientBodyPart],
                                             attachments: List[Attachment],
                                             blobResolvers: BlobResolvers,
                                             htmlTextExtractor: HtmlTextExtractor,
                                             mailboxSession: MailboxSession,
                                             sizeBudget: AttachmentsSizeBudget): SMono[MultipartBuilder] =
    SFlux.fromIterable(attachments)
      .concatMap(loadWithMetadata(blobResolvers, mailboxSession, sizeBudget), ReactorUtils.LOW_CONCURRENCY)
      .collectSeq()
      .map(list => {
        (list.filter(_.isInline), list.filter(!_.isInline)) match {
          case (Nil, normalAttachments) => createMixedBody(maybeHtmlBody, maybeTextBody, normalAttachments.toList, htmlTextExtractor)
          case (inlineAttachments, Nil) => createRelatedBody(maybeHtmlBody, maybeTextBody, inlineAttachments.toList, htmlTextExtractor)
          case (inlineAttachments, normalAttachments) => createMixedRelatedBody(maybeHtmlBody, maybeTextBody, inlineAttachments.toList, normalAttachments.toList, htmlTextExtractor)
        }
      })

  private def loadWithMetadata(blobResolvers: BlobResolvers, mailboxSession: MailboxSession, sizeBudget: AttachmentsSizeBudget)(attachment: Attachment): SMono[LoadedAttachment] =
    blobResolvers.resolve(attachment.blobId, mailboxSession)
      .map(blob => LoadedAttachment(attachment, blob, sizeBudget.read(blob)))

  private def createMixedRelatedBody(maybeHtmlBody: Option[ClientBodyPart],
                                     maybeTextBody: Option[ClientBodyPart],
                                     inlineAttachments: List[LoadedAttachment],
                                     normalAttachments: List[LoadedAttachment],
                                     htmlTextExtractor: HtmlTextExtractor): MultipartBuilder = {
    val mixedMultipartBuilder = MultipartBuilder.create(SubType.MIXED_SUBTYPE)
    val relatedMultipartBuilder = MultipartBuilder.create(SubType.RELATED_SUBTYPE)
    relatedMultipartBuilder.addBodyPart(BodyPartBuilder.create().setBody(createAlternativeBody(maybeHtmlBody, maybeTextBody, htmlTextExtractor).build))
    inlineAttachments.foldLeft(relatedMultipartBuilder) {
      case (acc, loadedAttachment) =>
        acc.addBodyPart(toBodypartBuilder(loadedAttachment))
        acc
    }

    mixedMultipartBuilder.addBodyPart(BodyPartBuilder.create().setBody(relatedMultipartBuilder.build))

    normalAttachments.foldLeft(mixedMultipartBuilder) {
      case (acc, loadedAttachment) =>
        acc.addBodyPart(toBodypartBuilder(loadedAttachment))
        acc
    }
  }

  private def createMixedBody(maybeHtmlBody: Option[ClientBodyPart], maybeTextBody: Option[ClientBodyPart], normalAttachments: List[LoadedAttachment], htmlTextExtractor: HtmlTextExtractor) = {
    val mixedMultipartBuilder = MultipartBuilder.create(SubType.MIXED_SUBTYPE)
    mixedMultipartBuilder.addBodyPart(BodyPartBuilder.create().setBody(createAlternativeBody(maybeHtmlBody, maybeTextBody, htmlTextExtractor).build))
    normalAttachments.foldLeft(mixedMultipartBuilder) {
      case (acc, loadedAttachment) =>
        acc.addBodyPart(toBodypartBuilder(loadedAttachment))
        acc
    }
  }

  private def createRelatedBody(maybeHtmlBody: Option[ClientBodyPart], maybeTextBody: Option[ClientBodyPart], inlineAttachments: List[LoadedAttachment], htmlTextExtractor: HtmlTextExtractor) = {
    val relatedMultipartBuilder = MultipartBuilder.create(SubType.RELATED_SUBTYPE)
    relatedMultipartBuilder.addBodyPart(BodyPartBuilder.create().setBody(createAlternativeBody(maybeHtmlBody, maybeTextBody, htmlTextExtractor).build))
    inlineAttachments.foldLeft(relatedMultipartBuilder) {
      case (acc, loadedAttachment) =>
        acc.addBodyPart(toBodypartBuilder(loadedAttachment))
        acc
    }
    relatedMultipartBuilder
  }

  private def toBodypartBuilder(loadedAttachment: LoadedAttachment) = {
    val bodypartBuilder = BodyPartBuilder.create()
    val attachment = loadedAttachment.attachment
    val blob = loadedAttachment.blob
    bodypartBuilder.setBody(loadedAttachment.content, attachment.`type`.value)
      .setField(contentTypeField(attachment, blob))
      .setContentDisposition(attachment.disposition.getOrElse(Disposition.ATTACHMENT).value)
      .setContentTransferEncoding("base64")
    attachment.cid.map(_.asField).foreach(bodypartBuilder.addField)
    attachment.location.map(_.asField).foreach(bodypartBuilder.addField)
    attachment.language.map(_.asField).foreach(bodypartBuilder.addField)
    bodypartBuilder
  }

  private def contentTypeField(attachment: Attachment, blob: Blob): ContentTypeField = {
    val typeAsField: ContentTypeField = blob.contentType.asMime4J
    val parameters = new util.LinkedHashMap[String, String](typeAsField.getParameters)
    parameters.keySet.removeIf(name => name.equalsIgnoreCase("name") || name.equalsIgnoreCase("charset"))

    attachment.charset.map(c => c.value).orElse(Option(typeAsField.getCharset))
      .foreach(charset => parameters.put("charset", charset))

    val field = Fields.contentType(typeAsField.getMimeType, parameters)
    attachment.name.map(name => withName(field, name)).getOrElse(field)
  }

  // Mail clients decode an RFC 2047 encoded word in the name parameter. Fields.contentType(String, Map) cannot carry it:
  // it writes a value starting with "=?" as an encoded word of the whole value, so that it reads back literally.
  private def withName(field: ContentTypeField, name: Name): ContentTypeField =
    Fields.contentType(field.getBody + "; " +
      EncoderUtil.encodeHeaderParameter("name", EncoderUtil.encodeEncodedWord(name.value, Usage.TEXT_TOKEN)))

  private def validateHtmlBody(blobResolvers: BlobResolvers, mailboxSession: MailboxSession, sizeBudget: AttachmentsSizeBudget): SMono[ClientBodyPart] =
    htmlBody match {
      case None => SMono.empty
      case Some(html :: Nil) if !html.`type`.value.equals("text/html") => SMono.error(new IllegalArgumentException("Expecting htmlBody type to be text/html"))
      case Some(html :: Nil) => retrieveCorrespondingBody(html, blobResolvers, mailboxSession, sizeBudget)
        .switchIfEmpty(SMono.error(new IllegalArgumentException("Expecting bodyValues to contain the part specified in htmlBody")))
      case _ => SMono.error(new IllegalArgumentException("Expecting htmlBody to contains only 1 part"))
    }

  private def validateTextBody(blobResolvers: BlobResolvers, mailboxSession: MailboxSession, sizeBudget: AttachmentsSizeBudget): SMono[ClientBodyPart] =
    textBody match {
      case None => SMono.empty
      case Some(text :: Nil) if !text.`type`.value.equals("text/plain") => SMono.error(new IllegalArgumentException("Expecting htmlBody type to be text/html"))
      case Some(text :: Nil) => retrieveCorrespondingBody(text, blobResolvers, mailboxSession, sizeBudget)
        .switchIfEmpty(SMono.error(new IllegalArgumentException("Expecting bodyValues to contain the part specified in textBody")))
      case _ => SMono.error(new IllegalArgumentException("Expecting textBody to contains only 1 part"))
    }

  def validateRequest: Either[IllegalArgumentException, EmailCreationRequest] = validateEmailAddressHeader

  def validateEmailAddressHeader: Either[IllegalArgumentException, EmailCreationRequest] = keywords match {
    case Some(k) if k.keywords.contains(KEYWORD_DRAFT) => scala.Right(this)
    case _ => doValidateEmailAddressHeader()
  }

  private def doValidateEmailAddressHeader(): Either[IllegalArgumentException, EmailCreationRequest] = {
    val addressesHeaderInvalid: Map[String, IllegalArgumentException] = Map("from" -> from, "to" -> to, "cc" -> cc, "bcc" -> bcc, "sender" -> sender, "replyTo" -> replyTo)
      .map {
        case (name, maybeAddresses) => (name, maybeAddresses.map(_.validate))
      }.collect { case (name, Some(addresses)) => (name, addresses) }
      .collect { case (name, scala.Left(exception)) => (name, exception) }

    addressesHeaderInvalid match {
      case invalid if invalid.nonEmpty => Left(new IllegalArgumentException(s"/${addressesHeaderInvalid.map { case (name, exception) => s"$name: ${exception.getMessage}" }.mkString(", ")}"))
      case _ => scala.Right(this)
    }
  }

  private def retrieveCorrespondingBody(clientBody: ClientBody,
                                        blobResolvers: BlobResolvers,
                                        mailboxSession: MailboxSession,
                                        sizeBudget: AttachmentsSizeBudget): SMono[ClientBodyPart] =
    (clientBody.partId, clientBody.blobId) match {
      case (None, None) => SMono.error(new IllegalArgumentException("Expecting either partId or blobId to be defined"))
      case (Some(_), Some(_)) => SMono.error(new IllegalArgumentException("Expecting only one of partId or blobId to be defined"))
      case (Some(_), None) => retrieveCorrespondingBodyFromPartId(clientBody)
      case (None, Some(_)) => retrieveCorrespondingBodyFromBlobId(clientBody, blobResolvers, mailboxSession, sizeBudget)
    }

  private def retrieveCorrespondingBodyFromBlobId(clientBody: ClientBody,
                                                  blobResolvers: BlobResolvers,
                                                  mailboxSession: MailboxSession,
                                                  sizeBudget: AttachmentsSizeBudget): SMono[ClientBodyPart] = {
    SMono.justOrEmpty(clientBody.blobId)
      .flatMap(blobResolvers.resolve(_, mailboxSession))
      .flatMap {
        case uploadedBlob: UploadedBlob =>
          val mimeType: String = uploadedBlob.contentType.mimeType().asString()
          if (mimeType == "text/plain" || mimeType == "text/html") {
            val charset = uploadedBlob.contentType.charset().orElse(StandardCharsets.UTF_8)
            val content = new String(sizeBudget.read(uploadedBlob), charset)
            SMono.just(ClientBodyPart(content, clientBody.specificHeaders))
          } else {
            SMono.error(new IllegalArgumentException("Blob: Unsupported content type. Expecting text/plain or text/html"))
          }
        case _ => SMono.error(new IllegalArgumentException("Blob resolution failed or blob type is invalid"))
      }
  }

  private def retrieveCorrespondingBodyFromPartId(clientBody: ClientBody): SMono[ClientBodyPart] =
    bodyValues.getOrElse(Map())
      .get(clientBody.partId.get) match {
      case Some(part) if part.isTruncated.exists(_.value) => SMono.error(new IllegalArgumentException("Expecting isTruncated to be false"))
      case Some(part) if part.isEncodingProblem.exists(_.value) => SMono.error(new IllegalArgumentException("Expecting isEncodingProblem to be false"))
      case Some(part) if part.specificHeaders.nonEmpty && clientBody.specificHeaders.nonEmpty => SMono.error(new IllegalArgumentException("Could not set specific headers on both EmailBodyPart and EmailBodyValue"))
      case Some(part) => SMono.just(ClientBodyPart(part.value, Option(clientBody.specificHeaders).filter(_.nonEmpty).getOrElse(part.specificHeaders)))
      case None => SMono.empty
    }

  private def validateSpecificHeaders(message: Message.Builder): Either[IllegalArgumentException, Unit] = {
    specificHeaders.map(header => {
      if (Option(message.getField(header.name.value)).isDefined) {
        Left(new IllegalArgumentException(s"${header.name.value} was already defined by convenience headers"))
      } else if (header.name.value.startsWith("Content-")) {
        Left(new IllegalArgumentException(s"Header fields beginning with `Content-` MUST NOT be specified on the Email object, only on EmailBodyPart objects."))
      } else {
        scala.Right(())
      }
    }).sequence.map(_ => ())
  }
}

case class LoadedAttachment(attachment: Attachment, blob: Blob, content: Array[Byte]) {
  def isInline: Boolean = attachment.isInline
}

case class DestroyIds(value: Seq[UnparsedMessageId])

case class EmailSetRequest(accountId: AccountId,
                           create: Option[Map[EmailCreationId, JsObject]],
                           update: Option[Map[UnparsedMessageId, JsObject]],
                           destroy: Option[DestroyIds]) extends WithAccountId with SetRequest {
  override def idCount: Int = create.map(_.size).getOrElse(0) + update.map(_.size).getOrElse(0) + destroy.map(_.value).map(_.size).getOrElse(0)
}

case class EmailSetResponse(accountId: AccountId,
                            oldState: Option[UuidState],
                            newState: UuidState,
                            created: Option[Map[EmailCreationId, EmailCreationResponse]],
                            notCreated: Option[Map[EmailCreationId, SetError]],
                            updated: Option[Map[MessageId, Unit]],
                            notUpdated: Option[Map[UnparsedMessageId, SetError]],
                            destroyed: Option[DestroyIds],
                            notDestroyed: Option[Map[UnparsedMessageId, SetError]])

case class EmailSetUpdate(keywords: Option[Keywords],
                          keywordsToAdd: Option[Keywords],
                          keywordsToRemove: Option[Keywords],
                          mailboxIds: Option[MailboxIds],
                          mailboxIdsToAdd: Option[MailboxIds],
                          mailboxIdsToRemove: Option[MailboxIds]) {
  def validate: Either[IllegalArgumentException, ValidatedEmailSetUpdate] = {
    if (mailboxIds.isDefined && (mailboxIdsToAdd.isDefined || mailboxIdsToRemove.isDefined)) {
      Left(new IllegalArgumentException("Partial update and reset specified for mailboxIds"))
    } else if (keywords.isDefined && (keywordsToAdd.isDefined || keywordsToRemove.isDefined)) {
      Left(new IllegalArgumentException("Partial update and reset specified for keywords"))
    } else if (mailboxIds.exists(_.value.isEmpty)) {
      Left(new EmailWithoutMailboxException())
    } else {
      val mailboxIdsIdentity: Function[MailboxIds, MailboxIds] = ids => ids
      val mailboxIdsAddition: Function[MailboxIds, MailboxIds] = mailboxIdsToAdd
        .map(toBeAdded => (ids: MailboxIds) => ids ++ toBeAdded)
        .getOrElse(mailboxIdsIdentity)
      val mailboxIdsRemoval: Function[MailboxIds, MailboxIds] = mailboxIdsToRemove
        .map(toBeRemoved => (ids: MailboxIds) => ids -- toBeRemoved)
        .getOrElse(mailboxIdsIdentity)
      val mailboxIdsReset: Function[MailboxIds, MailboxIds] = mailboxIds
        .map(toReset => (_: MailboxIds) => toReset)
        .getOrElse(mailboxIdsIdentity)
      val mailboxIdsTransformation: Function[MailboxIds, MailboxIds] = mailboxIdsAddition
        .compose(mailboxIdsRemoval)
        .compose(mailboxIdsReset)

      val keywordsIdentity: Function[Keywords, Keywords] = keywords => keywords
      val keywordsAddition: Function[Keywords, Keywords] = keywordsToAdd
        .map(toBeAdded => (keywords: Keywords) => keywords ++ toBeAdded)
        .getOrElse(keywordsIdentity)
      val keywordsRemoval: Function[Keywords, Keywords] = keywordsToRemove
        .map(toBeRemoved => (keywords: Keywords) => keywords -- toBeRemoved)
        .getOrElse(keywordsIdentity)
      val keywordsReset: Function[Keywords, Keywords] = keywords
        .map(toReset => (_: Keywords) => toReset)
        .getOrElse(keywordsIdentity)
      val keywordsTransformation: Function[Keywords, Keywords] = keywordsAddition
        .compose(keywordsRemoval)
        .compose(keywordsReset)

      Right(ValidatedEmailSetUpdate(keywordsTransformation, mailboxIdsTransformation, this))
    }
  }

  def isOnlyMove: Boolean = mailboxIds.isDefined && mailboxIds.get.value.size == 1 &&
    keywords.isEmpty && keywordsToAdd.isEmpty && keywordsToRemove.isEmpty

  def isOnlyFlagAddition: Boolean = keywordsToAdd.isDefined && keywordsToRemove.isEmpty && mailboxIds.isEmpty &&
    mailboxIdsToAdd.isEmpty && mailboxIdsToRemove.isEmpty

  def isOnlyFlagRemoval: Boolean = keywordsToRemove.isDefined && keywordsToAdd.isEmpty && mailboxIds.isEmpty &&
    mailboxIdsToAdd.isEmpty && mailboxIdsToRemove.isEmpty

  def isFlagUpdate: Boolean = keywords.isDefined || keywordsToAdd.isDefined || keywordsToRemove.isDefined

  def isMailboxUpdate: Boolean = mailboxIds.isDefined || mailboxIdsToAdd.isDefined || mailboxIdsToRemove.isDefined
}

case class ValidatedEmailSetUpdate private[mail](keywordsTransformation: Function[Keywords, Keywords],
                                           mailboxIdsTransformation: Function[MailboxIds, MailboxIds],
                                           update: EmailSetUpdate)

class EmailUpdateValidationException() extends IllegalArgumentException

// RFC 8621 section 4.1.1: an Email in the mail store MUST belong to one or more Mailboxes at all times
class EmailWithoutMailboxException() extends IllegalArgumentException("An email must belong to at least one mailbox: use destroy to delete it")

case class InvalidEmailPropertyException(property: String, cause: String) extends EmailUpdateValidationException

case class InvalidEmailUpdateException(property: String, cause: String) extends EmailUpdateValidationException

case class EmailCreationResponse(id: MessageId, blobId: Option[BlobId], threadId: ThreadId, size: Size)

