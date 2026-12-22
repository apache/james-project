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

package org.apache.james.jmap.mail

import java.util.UUID

import cats.implicits._
import org.apache.james.core.MailAddress
import org.apache.james.jmap.core.Id.Id
import org.apache.james.jmap.core.Properties.toProperties
import org.apache.james.jmap.core.SetError.SetErrorDescription
import org.apache.james.jmap.core.{AccountId, Id, IdOrCreationReference, JmapRfc8621Configuration, SetError, TargetIdCompanion, UTCDate, UuidState}
import org.apache.james.jmap.method.{EmailSubmissionCreationParseException, ValidableRequest, WithAccountId}
import org.apache.james.mailbox.model.MessageId
import play.api.libs.json.JsObject

object EmailSubmissionId {
  def generate: EmailSubmissionId = EmailSubmissionId(Id.validate(UUID.randomUUID().toString).toOption.get)
}

object ParameterName {
  val holdFor: ParameterName = ParameterName("holdFor")
  val holdUntil: ParameterName = ParameterName("holdUntil")
}
case class EmailSubmissionCreationId(id: Id)
object UnparsedEmailSubmissionId extends TargetIdCompanion[UnparsedEmailSubmissionId]("UnparsedEmailSubmissionId", new UnparsedEmailSubmissionId(_), _.id) {
  def apply(id: Id): UnparsedEmailSubmissionId = fromId(id)
}

case class UnparsedEmailSubmissionId(id: IdOrCreationReference)

case class EmailSubmissionSetRequest(accountId: AccountId,
                                     create: Option[Map[EmailSubmissionCreationId, JsObject]],
                                     update: Option[Map[UnparsedEmailSubmissionId, JsObject]],
                                     destroy: Option[List[UnparsedEmailSubmissionId]],
                                     onSuccessUpdateEmail: Option[Map[IdOrCreationReference, JsObject]],
                                     onSuccessDestroyEmail: Option[List[IdOrCreationReference]]) extends WithAccountId with ValidableRequest {
  def implicitEmailSetRequest(messageIdResolver: IdOrCreationReference => Either[IllegalArgumentException, Option[MessageId]]): Either[IllegalArgumentException, Option[EmailSetRequest]] =
    for {
      update <- resolveOnSuccessUpdateEmail(messageIdResolver)
      destroy <- resolveOnSuccessDestroyEmail(messageIdResolver)
    } yield {
      if (update.exists(_.nonEmpty) || destroy.exists(_.nonEmpty)) {
        Some(EmailSetRequest(
          accountId = accountId,
          create = None,
          update = update,
          destroy = destroy.map(DestroyIds(_))))
      } else {
        None
      }
    }

  def resolveOnSuccessUpdateEmail(messageIdResolver: IdOrCreationReference => Either[IllegalArgumentException, Option[MessageId]]): Either[IllegalArgumentException, Option[Map[UnparsedMessageId, JsObject]]]=
    onSuccessUpdateEmail.map(map => map.toList
        .map {
          case (creationId, json) => messageIdResolver.apply(creationId).map(msgIdOption => (msgIdOption, json))
        }
        .filter(e => e.isLeft || e.toOption.get._1.isDefined)
        .map(e => e.map { case (msgIdOption, json) => (EmailSet.asUnparsed(msgIdOption.get), json) })
        .sequence
        .map(list => list.toMap))
      .sequence

  def resolveOnSuccessDestroyEmail(messageIdResolver: IdOrCreationReference => Either[IllegalArgumentException, Option[MessageId]]): Either[IllegalArgumentException, Option[List[UnparsedMessageId]]]=
    onSuccessDestroyEmail.map(list => list
        .map(creationId => messageIdResolver.apply(creationId))
        .filter(e => e.isLeft || e.toOption.get.isDefined)
        .map(e => e.map { case (msgIdOption) => EmailSet.asUnparsed(msgIdOption.get) })
        .sequence)
      .sequence

  def validate(configuration: JmapRfc8621Configuration): Either[Exception, EmailSubmissionSetRequest] = {
    val supportedCreationIds: Set[EmailSubmissionCreationId] = create.getOrElse(Map()).keySet

    for {
      _ <- validateIdCount(configuration)
      _ <- validateReferenceCount("onSuccessUpdateEmail", onSuccessUpdateEmail.map(_.size), configuration)
      _ <- validateReferenceCount("onSuccessDestroyEmail", onSuccessDestroyEmail.map(_.size), configuration)
      _ <- validateOnSuccessUpdateEmail(supportedCreationIds)
      _ <- validateOnSuccessDestroyEmail(supportedCreationIds)
    } yield {
      this
    }
  }

  private def validateIdCount(configuration: JmapRfc8621Configuration): Either[Exception, EmailSubmissionSetRequest] = {
    val idCount = create.map(_.size).getOrElse(0) + update.map(_.size).getOrElse(0) + destroy.map(_.size).getOrElse(0)
    if (idCount > configuration.maxObjectsInSet.value.value) {
      Left(RequestTooLargeException(s"Too many items in a set request ${this.getClass}. " +
        s"Got $idCount items instead of maximum ${configuration.maxObjectsInSet.value}."))
    } else {
      scala.Right(this)
    }
  }

  // Counted apart from the creations: each creation can be referenced by both properties
  private def validateReferenceCount(property: String, count: Option[Int], configuration: JmapRfc8621Configuration): Either[Exception, EmailSubmissionSetRequest] =
    if (count.exists(_ > configuration.maxObjectsInSet.value.value)) {
      Left(RequestTooLargeException(s"Too many items in $property of a set request ${this.getClass}. " +
        s"Got ${count.get} items instead of maximum ${configuration.maxObjectsInSet.value}."))
    } else {
      scala.Right(this)
    }

  private def validateOnSuccessDestroyEmail(supportedCreationIds: Set[EmailSubmissionCreationId]) : Either[IllegalArgumentException, EmailSubmissionSetRequest] =
    onSuccessDestroyEmail.getOrElse(List())
      .map(id => validate(id, supportedCreationIds))
      .sequence
      .map(_ => this)


  private def validateOnSuccessUpdateEmail(supportedCreationIds: Set[EmailSubmissionCreationId]) : Either[IllegalArgumentException, EmailSubmissionSetRequest] =
    onSuccessUpdateEmail.getOrElse(Map())
      .keys
      .toList
      .map(id => validate(id, supportedCreationIds))
      .sequence
      .map(_ => this)

  private def validate(creationId: IdOrCreationReference, supportedCreationIds: Set[EmailSubmissionCreationId]): Either[IllegalArgumentException, EmailSubmissionCreationId] = {
    if (creationId.value.startsWith("#")) {
      Id.validate(creationId.value.substring(1))
        .flatMap(id => if (supportedCreationIds.contains(EmailSubmissionCreationId(id))) {
          scala.Right(EmailSubmissionCreationId(id))
        } else {
          Left(new IllegalArgumentException(s"${creationId.value} cannot be referenced in current method call"))
        })
    } else {
      Left(new IllegalArgumentException(s"${creationId.value} cannot be retrieved as storage for EmailSubmission is not yet implemented"))
    }
  }
}

case class EmailSubmissionSetResponse(accountId: AccountId,
                                      newState: UuidState,
                                      created: Option[Map[EmailSubmissionCreationId, EmailSubmissionCreationResponse]],
                                      notCreated: Option[Map[EmailSubmissionCreationId, SetError]],
                                      notUpdated: Option[Map[UnparsedEmailSubmissionId, SetError]] = None,
                                      notDestroyed: Option[Map[UnparsedEmailSubmissionId, SetError]] = None)

case class EmailSubmissionId(value: Id)

case class EmailSubmissionCreationResponse(id: EmailSubmissionId, sendAt: UTCDate)
case class ParameterName(value: String) extends AnyVal
case class ParameterValue(value: String) extends AnyVal
case class EmailSubmissionAddress(email: MailAddress, parameters: Option[Map[ParameterName, Option[ParameterValue]]] = Option.empty)

case class Envelope(mailFrom: EmailSubmissionAddress, rcptTo: List[EmailSubmissionAddress])

object EmailSubmissionCreationRequest {
  private val assignableProperties = Set("emailId", "envelope", "identityId", "onSuccessUpdateEmail")

  def validateProperties(jsObject: JsObject): Either[EmailSubmissionCreationParseException, JsObject] =
    jsObject.keys.diff(assignableProperties) match {
      case unknownProperties if unknownProperties.nonEmpty =>
        Left(EmailSubmissionCreationParseException(SetError.invalidArguments(
          SetErrorDescription("Some unknown properties were specified"),
          Some(toProperties(unknownProperties.toSet)))))
      case _ => scala.Right(jsObject)
    }
}

case class EmailSubmissionCreationRequest(emailId: MessageId,
                                          identityId: Option[Id],
                                          envelope: Option[Envelope])

