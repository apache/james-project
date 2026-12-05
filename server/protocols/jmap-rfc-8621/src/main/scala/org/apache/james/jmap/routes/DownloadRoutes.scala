/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 *  http://www.apache.org/licenses/LICENSE-2.0                  *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 ****************************************************************/
package org.apache.james.jmap.routes

import java.io.InputStream
import java.lang.Boolean.{FALSE, TRUE, valueOf}
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.concurrent.Callable
import java.util.function.Consumer
import java.util.stream.Stream
import java.util.{Locale, stream}

import com.google.common.base.CharMatcher
import eu.timepit.refined.numeric.NonNegative
import eu.timepit.refined.refineV
import io.netty.buffer.Unpooled
import io.netty.handler.codec.http.HttpHeaderNames.{CONTENT_LENGTH, CONTENT_TYPE}
import io.netty.handler.codec.http.HttpResponseStatus._
import io.netty.handler.codec.http.{HttpHeaderNames, HttpHeaderValidationUtil, HttpMethod, QueryStringDecoder}
import jakarta.inject.{Inject, Named}
import org.apache.commons.io.output.UnsynchronizedByteArrayOutputStream
import org.apache.james.jmap.HttpConstants.JSON_CONTENT_TYPE
import org.apache.james.jmap.api.model.Size.{Size, sanitizeSize}
import org.apache.james.jmap.api.model.{Upload, UploadId, UploadNotFoundException}
import org.apache.james.jmap.api.upload.UploadService
import org.apache.james.jmap.core.Id.Id
import org.apache.james.jmap.core.{AccountId, Id, ProblemDetails, SessionTranslator}
import org.apache.james.jmap.exceptions.UnauthorizedException
import org.apache.james.jmap.http.Authenticator
import org.apache.james.jmap.http.rfc8621.InjectionKeys
import org.apache.james.jmap.json.ResponseSerializer
import org.apache.james.jmap.mail.{BlobId, MinimalEmailBodyPart, Name}
import org.apache.james.jmap.method.{AccountNotFoundException, ZoneIdProvider}
import org.apache.james.jmap.routes.DownloadRoutes.{BUFFER_SIZE, LOGGER}
import org.apache.james.jmap.{Endpoint, JMAPRoute, JMAPRoutes}
import org.apache.james.mailbox.exception.AttachmentNotFoundException
import org.apache.james.mailbox.model.ContentType.{MediaType, MimeType, SubType}
import org.apache.james.mailbox.model._
import org.apache.james.mailbox.{AttachmentIdFactory, AttachmentManager, MailboxSession, MessageIdManager}
import org.apache.james.metrics.api.{Metric, MetricFactory}
import org.apache.james.mime4j.dom.SingleBody
import org.apache.james.mime4j.message.DefaultMessageWriter
import org.apache.james.util.ReactorUtils
import org.reactivestreams.Publisher
import org.slf4j.{Logger, LoggerFactory}
import play.api.libs.json.Json
import reactor.core.publisher.Mono
import reactor.core.scala.publisher.{SFlux, SMono}
import reactor.core.scheduler.Schedulers
import reactor.netty.http.server.{HttpServerRequest, HttpServerResponse}

import scala.annotation.tailrec
import scala.jdk.CollectionConverters._
import scala.util.{Failure, Success, Try}

object DownloadRoutes {
  val LOGGER: Logger = LoggerFactory.getLogger(classOf[DownloadRoutes])

  val BUFFER_SIZE: Int = 16 * 1024

  // Media types a browser renders passively: neither as a document able to run scripts, nor as an XML document
  private val PASSIVE_MIME_TYPES: Set[String] = Set(
    "text/plain",
    "text/csv",
    "text/calendar",
    "text/vcard",
    "text/markdown",
    "message/rfc822",
    "application/pdf",
    "application/json",
    "application/octet-stream",
    "image/png",
    "image/jpeg",
    "image/jpg",
    "image/pjpeg",
    "image/tiff",
    "image/heic",
    "image/heif",
    "image/gif",
    "image/webp",
    "image/bmp",
    "image/avif",
    "image/apng",
    "image/x-icon",
    "image/vnd.microsoft.icon")
  private val PASSIVE_TOP_LEVEL_TYPES: Set[String] = Set("audio", "video")
  private val TOKEN: String = "[!#$%&'*+.^_`|~0-9a-z-]+"
  private val MIME_TYPE_ESSENCE = s"($TOKEN)/($TOKEN)".r

  // Browsers split a Content-Type on commas and use the last media type that parses (WHATWG Fetch "extract a MIME type"):
  // only a single well formed media type known to be rendered passively can be served inline
  def isActiveContent(contentType: String): Boolean =
    containsSeveralMediaTypes(contentType) || !contentType.split(';').headOption
      .map(_.trim.toLowerCase(Locale.US))
      .exists(isPassiveMimeType)

  // A comma outside of a quoted-string separates media types, as when browsers split the header value
  private def containsSeveralMediaTypes(contentType: String): Boolean = {
    @tailrec
    def loop(index: Int, quoted: Boolean): Boolean =
      if (index >= contentType.length) {
        false
      } else {
        contentType.charAt(index) match {
          case '\\' if quoted => loop(index + 2, quoted)
          case '"' => loop(index + 1, !quoted)
          case ',' if !quoted => true
          case _ => loop(index + 1, quoted)
        }
      }

    loop(0, quoted = false)
  }

  private def isPassiveMimeType(essence: String): Boolean = essence match {
    case MIME_TYPE_ESSENCE(topLevelType, subType) =>
      PASSIVE_MIME_TYPES.contains(essence) || (PASSIVE_TOP_LEVEL_TYPES.contains(topLevelType) && !subType.endsWith("+xml"))
    case _ => false
  }

  // RFC 8187 attr-char, the characters an ext-value carries without percent encoding
  private val ATTR_CHAR: CharMatcher = CharMatcher.inRange('a', 'z')
    .or(CharMatcher.inRange('A', 'Z'))
    .or(CharMatcher.inRange('0', '9'))
    .or(CharMatcher.anyOf("!#$&+-.^_`|~"))

  // RFC 6266: an ASCII name is a quoted-string, any other name a RFC 8187 ext-value preceded by an ASCII approximation (section 4.3)
  def attachmentContentDisposition(rawName: String): String = {
    val name = CharMatcher.javaIsoControl.removeFrom(rawName)
    if (name.isEmpty) {
      "attachment"
    } else if (CharMatcher.ascii.matchesAllOf(name)) {
      "attachment; filename=" + quotedString(name)
    } else {
      "attachment; filename=" + quotedString(asciiApproximation(name)) + "; filename*=UTF-8''" + percentEncode(name)
    }
  }

  private def quotedString(name: String): String =
    "\"" + name.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  private def asciiApproximation(name: String): String =
    CharMatcher.ascii.negate.replaceFrom(
      Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}", ""),
      '_')

  private def percentEncode(name: String): String =
    name.getBytes(StandardCharsets.UTF_8)
      .map(byte => {
        val char = (byte & 0xFF).toChar
        if (ATTR_CHAR.matches(char)) {
          char.toString
        } else {
          "%%%02X".format(byte & 0xFF)
        }
      })
      .mkString
}

sealed trait BlobResolutionResult {
  def asOption: Option[SMono[Blob]]
}
case object NonApplicable extends BlobResolutionResult {
  override def asOption: Option[SMono[Blob]] = None
}
case class Applicable(blob: SMono[Blob]) extends BlobResolutionResult {
  override def asOption: Option[SMono[Blob]] = Some(blob)
}

trait BlobResolver {
  def resolve(blobId: BlobId, mailboxSession: MailboxSession): Publisher[BlobResolutionResult]

  def validateAccess(blobId: BlobId, mailboxSession: MailboxSession): Publisher[java.lang.Boolean]
}

trait Blob {
  def blobId: BlobId
  def contentType: ContentType
  def size: Try[Size]
  def content: InputStream
}

case class BlobNotFoundException(blobId: BlobId) extends RuntimeException
case class ForbiddenException() extends RuntimeException

case class MessageBlob(blobId: BlobId, message: MessageResult) extends Blob {
  override def contentType: ContentType = ContentType.of(MimeType.of(MediaType.of("message"), SubType.of("rfc822")))

  override def size: Try[Size] = refineV[NonNegative](message.getSize) match {
    case Left(e) => Failure(new IllegalArgumentException(e))
    case Right(size) => Success(size)
  }

  override def content: InputStream = message.getFullContent.getInputStream
}

case class UploadedBlob(blobId: BlobId, upload: Upload) extends Blob {
  override def contentType: ContentType = upload.contentType

  override def size: Try[Size] = Success(upload.size)

  override def content: InputStream = upload.content()
}

case class AttachmentBlob(attachmentMetadata: AttachmentMetadata, fileContent: InputStream) extends Blob {
  override def size: Try[Size] = Success(sanitizeSize(attachmentMetadata.getSize))

  override def contentType: ContentType = attachmentMetadata.getType

  override def content: InputStream = fileContent

  override def blobId: BlobId = BlobId.of(attachmentMetadata.getAttachmentId.getId).get
}

case class EmailBodyPartBlob(blobId: BlobId, part: MinimalEmailBodyPart) extends Blob {
  private lazy val writtenBodyContent: Option[UnsynchronizedByteArrayOutputStream] = part.entity.getBody match {
    case _: SingleBody => None
    case body =>
      val writer = new DefaultMessageWriter
      val outputStream = new UnsynchronizedByteArrayOutputStream()
      writer.writeBody(body, outputStream)
      Some(outputStream)
  }

  override def size: Try[Size] = writtenBodyContent match {
    case Some(outputStream) =>
      refineV[NonNegative](outputStream.size().toLong) match {
        case Left(e) => Failure(new IllegalArgumentException(e))
        case Right(s) => Success(s)
      }
    case None => part.size
  }

  override def contentType: ContentType = ContentType.of(part.`type`.value)

  override def content: InputStream = writtenBodyContent match {
    case Some(outputStream) => outputStream.toInputStream
    case None => part.entity.getBody.asInstanceOf[SingleBody].getInputStream
  }
}

class MessageBlobResolver @Inject()(val messageIdFactory: MessageId.Factory,
                                    val messageIdManager: MessageIdManager) extends BlobResolver {
  private def asMessageId(blobId: BlobId): Option[MessageId] =
    Try(messageIdFactory.fromString(blobId.value.value)).toOption

  override def resolve(blobId: BlobId, mailboxSession: MailboxSession): SMono[BlobResolutionResult] = {
    asMessageId(blobId) match {
      case None => SMono.just(NonApplicable)
      case Some(messageId) => SMono.fromPublisher(messageIdManager.getMessagesReactive(List(messageId).asJava, FetchGroup.FULL_CONTENT, mailboxSession))
        .map(message => Applicable(SMono.just(MessageBlob(blobId, message))))
        .switchIfEmpty(SMono.just(NonApplicable))
    }
  }

  override def validateAccess(blobId: BlobId, mailboxSession: MailboxSession): SMono[java.lang.Boolean] =
    asMessageId(blobId) match {
      case None => SMono.just(FALSE)
      case Some(messageId) => SFlux.fromPublisher(messageIdManager.getMessagesReactive(List(messageId).asJava, FetchGroup.MINIMAL, mailboxSession))
        .hasElements
        .map(valueOf)
    }
}

class UploadResolver @Inject()(val uploadService: UploadService) extends BlobResolver {
  private val prefix = "uploads-"

  private def asUploadId(blobId: BlobId): Option[UploadId] =
    Option(blobId.value.value)
      .filter(_.startsWith(prefix))
      .flatMap(value => Try(UploadId.from(value.substring(prefix.length))).toOption)

  override def resolve(blobId: BlobId, mailboxSession: MailboxSession): SMono[BlobResolutionResult] = {
    asUploadId(blobId) match {
      case None => SMono.just(NonApplicable)
      case Some(uploadId) => SMono.fromPublisher(uploadService.retrieve(uploadId, mailboxSession.getUser))
        .map(upload => Applicable(SMono.just(UploadedBlob(blobId, upload))))
        .onErrorResume {
          case _: UploadNotFoundException => SMono.just(NonApplicable)
          case e => SMono.error[BlobResolutionResult](e)
      }
    }
  }

  override def validateAccess(blobId: BlobId, mailboxSession: MailboxSession): SMono[java.lang.Boolean] =
    asUploadId(blobId) match {
      case None => SMono.just(FALSE)
      case Some(uploadId) => SMono.fromPublisher(uploadService.validateAccess(uploadId, mailboxSession.getUser))
    }
}

class AttachmentBlobResolver @Inject()(val attachmentManager: AttachmentManager, val attachmentIdFactory: AttachmentIdFactory) extends BlobResolver {
  private def asAttachmentId(blobId: BlobId): Option[AttachmentId] =
    Try(attachmentIdFactory.from(blobId.value.value)).toOption

  override def resolve(blobId: BlobId, mailboxSession: MailboxSession): SMono[BlobResolutionResult] =
    asAttachmentId(blobId) match {
      case Some(attachmentId) =>
        SMono(attachmentManager.getAttachmentReactive(attachmentId, mailboxSession))
          .map(attachmentMetadata => Applicable(SMono(attachmentManager.loadReactive(attachmentMetadata, mailboxSession))
            .map(content => AttachmentBlob(attachmentMetadata, content))))
          .onErrorResume {
            case e: AttachmentNotFoundException =>  SMono.just(NonApplicable.asInstanceOf[BlobResolutionResult])
            case e => SMono.error[BlobResolutionResult](e)
          }
      case None => SMono.just(NonApplicable)
    }

  override def validateAccess(blobId: BlobId, mailboxSession: MailboxSession): SMono[java.lang.Boolean] =
    asAttachmentId(blobId) match {
      case Some(attachmentId) =>
        SMono(attachmentManager.getAttachmentReactive(attachmentId, mailboxSession))
          .map(_ => TRUE)
          .onErrorResume {
            case _: AttachmentNotFoundException => SMono.just(FALSE)
            case e => SMono.error[java.lang.Boolean](e)
          }
      case None => SMono.just(FALSE)
    }
}

class MessagePartBlobResolver @Inject()(val messageIdFactory: MessageId.Factory,
                                        val messageIdManager: MessageIdManager,
                                        val zoneIdSupplier: ZoneIdProvider) extends BlobResolver {
  private def asMessageAndPartIds(blobId: BlobId): Try[(MessageId, List[BlobId])] = {
    blobId.value.value.split('_').toList match {
      case messageIdString :: tail if tail.nonEmpty => for {
        messageId <- Try(messageIdFactory.fromString(messageIdString))
      } yield {
        (messageId, partsToListOfBlobIds(messageIdString, tail))
      }
      case _ => Failure(BlobNotFoundException(blobId))
    }
  }

  private def partsToListOfBlobIds(messageIdString: String, parts: List[String]): List[BlobId] = parts.foldLeft[List[String]](List(messageIdString)) {
    case (acc, idPart) => acc.headOption.map(prefix => prefix + "_" + idPart).getOrElse(idPart) :: acc
  }.flatMap(s => BlobId.of(s).toOption).take(parts.size).reverse

  override def resolve(blobId: BlobId, mailboxSession: MailboxSession): SMono[BlobResolutionResult] = {
    asMessageAndPartIds(blobId) match {
      case Failure(_) => SMono.just(NonApplicable)
      case Success((messageId, blobIds)) =>
        SMono.fromPublisher(
          messageIdManager.getMessagesReactive(List(messageId).asJava, FetchGroup.FULL_CONTENT, mailboxSession))
          .handle[MinimalEmailBodyPart] {
            case (message, sink) => MinimalEmailBodyPart.ofMessage(None, zoneIdSupplier.get(), BlobId.of(messageId).get, message)
              .fold(sink.error, sink.next)
          }
          .handle[MinimalEmailBodyPart] {
            case (bodyStructure, sink) =>
              blobIds.foldLeft[Option[MinimalEmailBodyPart]](Some(bodyStructure)) {
                case (None, _) => None
                case (Some(nestedBodyStructure), blobId) => nestedBodyStructure.partWithBlobId(blobId)
                    .orElse(nestedBodyStructure.nested(zoneIdSupplier.get()).flatMap(_.partWithBlobId(blobId)))
              }
                .fold(sink.error(BlobNotFoundException(blobId)))(part => sink.next(part))
          }
          .map(blob => Applicable(SMono.just(EmailBodyPartBlob(blobId, blob))))
          .switchIfEmpty(SMono.just(NonApplicable))
    }
  }

  override def validateAccess(blobId: BlobId, mailboxSession: MailboxSession): SMono[java.lang.Boolean] =
    asMessageAndPartIds(blobId) match {
      case Failure(_) => SMono.just(FALSE)
      case Success((messageId, _)) => SFlux.fromPublisher(messageIdManager.getMessagesReactive(List(messageId).asJava, FetchGroup.MINIMAL, mailboxSession))
        .hasElements
        .map(valueOf)
    }
}

class BlobResolvers(blobResolvers: Set[BlobResolver]) {

  @Inject
  def this(blobResolvers: java.util.Set[BlobResolver]) = {
    this(blobResolvers.asScala.toSet)
  }

  def resolve(blobId: BlobId, mailboxSession: MailboxSession): SMono[Blob] =
    SFlux.fromIterable(blobResolvers)
      .concatMap(resolver => resolver.resolve(blobId, mailboxSession))
      .filter {
        case NonApplicable => false
        case _: Applicable => true
      }
      .concatMap(result => result.asOption.getOrElse(SMono.error(BlobNotFoundException(blobId))))
      .next().switchIfEmpty(SMono.error(BlobNotFoundException(blobId)))

  def validateAccess(blobId: BlobId, mailboxSession: MailboxSession): SMono[java.lang.Boolean] =
    SFlux.fromIterable(blobResolvers)
      .concatMap(resolver => resolver.validateAccess(blobId, mailboxSession))
      .filter(_.booleanValue())
      .next()
      .switchIfEmpty(SMono.just(FALSE))
}

class DownloadRoutes @Inject()(@Named(InjectionKeys.RFC_8621) val authenticator: Authenticator,
                               val blobResolvers: BlobResolvers,
                               val sessionTranslator: SessionTranslator,
                               val metricFactory: MetricFactory) extends JMAPRoutes {

  private val accountIdParam: String = "accountId"
  private val blobIdParam: String = "blobId"
  private val nameParam: String = "name"
  private val contentTypeParam: String = "type"
  private val downloadUri = s"/download/{$accountIdParam}/{$blobIdParam}"
  private val pendingDownloadMetric: Metric = metricFactory.generate("jmap_pending_downloads")

  override def routes(): stream.Stream[JMAPRoute] = Stream.of(
    JMAPRoute.builder
      .endpoint(new Endpoint(HttpMethod.GET, downloadUri))
      .action(this.get)
      .corsHeaders,
    JMAPRoute.builder
      .endpoint(new Endpoint(HttpMethod.OPTIONS, downloadUri))
      .action(JMAPRoutes.CORS_CONTROL)
      .noCorsHeaders)

  private def get(request: HttpServerRequest, response: HttpServerResponse): Mono[Void] =
    SMono(authenticator.authenticate(request))
      .flatMap(mailboxSession => getIfOwner(request, response, mailboxSession))
      .onErrorResume {
        case _: ForbiddenException | _: AccountNotFoundException =>
          respondDetails(response, ProblemDetails(status = FORBIDDEN, detail = "You cannot download in others accounts"))
        case e: UnauthorizedException =>
          LOGGER.warn("Unauthorized", e)
          respondDetails(e.addHeaders(response), ProblemDetails(status = UNAUTHORIZED, detail = e.getMessage))
        case _: BlobNotFoundException =>
          respondDetails(response, ProblemDetails(status = NOT_FOUND, detail = "The resource could not be found"))
        case e =>
          LOGGER.error("Unexpected error upon download {}", request.uri(), e)
          respondDetails(response, ProblemDetails(status = INTERNAL_SERVER_ERROR, detail = e.getMessage))
      }
      .subscribeOn(ReactorUtils.BLOCKING_CALL_WRAPPER)
      .asJava()
      .`then`

  private def get(request: HttpServerRequest, response: HttpServerResponse, mailboxSession: MailboxSession): SMono[Unit] =
    BlobId.of(request.param(blobIdParam))
      .fold(e => SMono.error(e),
        blobResolvers.resolve(_, mailboxSession)
          .doOnSubscribe(_ => pendingDownloadMetric.increment()))
      .flatMap(blob => downloadBlob(
        optionalName = queryParam(request, nameParam),
        response = response,
        blobContentType = queryParam(request, contentTypeParam)
          .map(ContentType.of)
          .getOrElse(blob.contentType),
        blob = blob)
        )
      .doOnSuccess(_ => pendingDownloadMetric.decrement())

  private def getIfOwner(request: HttpServerRequest, response: HttpServerResponse, mailboxSession: MailboxSession): SMono[Unit] =
    Id.validate(request.param(accountIdParam)) match {
      case Right(id: Id) => sessionTranslator.delegateIfNeeded(mailboxSession, AccountId(id))
          .flatMap(session => get(request, response, session))
      case Left(throwable: Throwable) => SMono.error(throwable)
    }

  private def downloadBlob(optionalName: Option[String],
                           response: HttpServerResponse,
                           blobContentType: ContentType,
                           blob: Blob): SMono[Unit] = {
    val resourceSupplier: Callable[InputStream] = () => blob.content
    val contentType = sanitizeHeaderValue(blobContentType.asString)
    val sourceSupplier: java.util.function.Function[InputStream, Mono[Void]] = stream => SMono(addContentDispositionHeader(optionalName, contentType)
      .compose(addContentLengthHeader(blob.size))
      .compose(addCacheControlHeader())
      .compose(addContentSecurityHeaders())
      .apply(response)
      .header(CONTENT_TYPE, contentType)
      .status(OK)
      .send(ReactorUtils.toChunks(stream, BUFFER_SIZE)
        .map(Unpooled.wrappedBuffer(_))
        .subscribeOn(Schedulers.boundedElastic()))).asJava()
    val resourceRelease: Consumer[InputStream] = (stream: InputStream) => stream.close()

    SMono.fromPublisher(Mono.using(
        resourceSupplier,
        sourceSupplier,
        resourceRelease))
      .map(_ => ())
  }

  private def addContentDispositionHeader(optionalName: Option[String], contentType: String): HttpServerResponse => HttpServerResponse =
    resp => optionalName.map(addContentDispositionHeaderRegardingEncoding(_, resp))
      .getOrElse {
        if (DownloadRoutes.isActiveContent(contentType)) {
          resp.header("Content-Disposition", "attachment")
        } else {
          resp
        }
      }

  // Blobs are user controlled content served from the JMAP origin: never let the browser sniff them, nor run them as an active document
  private def addContentSecurityHeaders(): HttpServerResponse => HttpServerResponse =
    resp => resp.header("X-Content-Type-Options", "nosniff")
      .header("Content-Security-Policy", "sandbox")

  private def sanitizeHeaderValue(s: String): String =
    if (HttpHeaderValidationUtil.validateValidHeaderValue(s) == -1) {
      s
    } else {
      "application/octet-stream"
    }

  private def addContentLengthHeader(sizeTry: Try[Size]): HttpServerResponse => HttpServerResponse =
    resp => sizeTry
      .map(size => resp.header("Content-Length", size.value.toString))
      .getOrElse(resp)

  private def addCacheControlHeader(): HttpServerResponse => HttpServerResponse =
    resp => resp.header(HttpHeaderNames.CACHE_CONTROL, "private, immutable, max-age=31536000")
      .header(HttpHeaderNames.VARY, HttpHeaderNames.AUTHORIZATION)

  private def addContentDispositionHeaderRegardingEncoding(rawName: String, resp: HttpServerResponse): HttpServerResponse =
    resp.header("Content-Disposition", DownloadRoutes.attachmentContentDisposition(Name.normalize(rawName)))

  private def queryParam(httpRequest: HttpServerRequest, parameterName: String): Option[String] =
    queryParam(parameterName, httpRequest.uri)

  private def queryParam(parameterName: String, uri: String): Option[String] =
    Option(new QueryStringDecoder(uri).parameters.get(parameterName))
      .toList
      .flatMap(_.asScala)
      .headOption
      .filter(_.nonEmpty)

  private def respondDetails(httpServerResponse: HttpServerResponse, details: ProblemDetails): SMono[Unit] =
    if (httpServerResponse.hasSentHeaders) {
      // Download after sending headers. It is impossible to rewrite the status (and fails msking the error). Swallow error to avoid log noise.
      SMono.empty
    } else {
      SMono.fromCallable(() => ResponseSerializer.serialize(details))
        .map(Json.stringify)
        .map(_.getBytes(StandardCharsets.UTF_8))
        .flatMap(bytes =>
          SMono.fromPublisher(httpServerResponse.status(details.status)
            .header(CONTENT_TYPE, JSON_CONTENT_TYPE)
            .header(CONTENT_LENGTH, Integer.toString(bytes.length))
            .sendByteArray(SMono.just(bytes))
            .`then`).map(_ => ()))
    }
}
