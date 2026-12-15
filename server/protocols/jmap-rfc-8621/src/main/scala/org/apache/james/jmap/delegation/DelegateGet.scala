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

package org.apache.james.jmap.delegation

import java.util.UUID

import eu.timepit.refined.auto._
import org.apache.james.core.Username
import org.apache.james.jmap.core.Id.Id
import org.apache.james.jmap.core.{AccountId, Id, IdOrCreationReference, Properties}
import org.apache.james.jmap.method.{GetRequest, WithAccountId}
import play.api.libs.json.{Format, JsError, JsString, JsSuccess}

import scala.util.Try

object DelegateGet {
  val allProperties: Properties = Properties("id", "username", "sendAs")
  val idProperty: Properties = Properties("id")
  def propertiesFiltered(requestedProperties: Properties): Properties = idProperty ++ requestedProperties
}

object UnparsedDelegateId {
  def apply(id: Id): UnparsedDelegateId = new UnparsedDelegateId(IdOrCreationReference.fromId(id))

  /** Accepts a creation reference of a maximal length id, and keeps accepting any legacy Id, such as a bare '#'. */
  def validate(value: String): Either[IllegalArgumentException, UnparsedDelegateId] =
    IdOrCreationReference.validate(value)
      .orElse(Id.validate(value).map(IdOrCreationReference.fromId))
      .map(new UnparsedDelegateId(_))

  implicit val format: Format[UnparsedDelegateId] = Format(
    {
      case JsString(value) => validate(value).fold(e => JsError(e.getMessage), JsSuccess(_))
      case _ => JsError("UnparsedDelegateId needs to be represented by a JsString")
    },
    id => JsString(id.id.value))
}

case class UnparsedDelegateId(id: IdOrCreationReference) {
  def parse: Either[IllegalArgumentException, DelegationId] =
    Try(UUID.fromString(id.value))
      .map(DelegationId(_))
      .toEither
      .left.map({
      case e: IllegalArgumentException => e
      case e => new IllegalArgumentException(e)
    })
}

case class DelegateIds(value: List[UnparsedDelegateId])

case class DelegateGetRequest(accountId: AccountId,
                              ids: Option[DelegateIds],
                              properties: Option[Properties]) extends WithAccountId with GetRequest {
  override def idCount: Option[Int] = ids.map(_.value).map(_.size)
}
// sendAs: whether the delegatee can send mails as the delegator, or only on behalf of it (disclosing itself in Sender)
case class Delegate(id: DelegationId,
                    username: Username,
                    sendAs: Boolean) {
  def delegationIdAsId(): Id = Id.validate(id.serialize) match {
    case Right(value) => value
    case Left(error) => throw error
  }
}

case class DelegateNotFound(value: Set[UnparsedDelegateId])

object DelegateGetResult {
  def from(delegates: Seq[Delegate], requestIds: Option[Set[UnparsedDelegateId]]): DelegateGetResult =
    requestIds match {
      case None => DelegateGetResult(delegates)
      case Some(value) => DelegateGetResult(
        list = delegates.filter(delegate => value.contains(UnparsedDelegateId(delegate.delegationIdAsId()))),
        notFound = DelegateNotFound(value.diff(delegates.map(delegate => UnparsedDelegateId(delegate.delegationIdAsId())).toSet)))
    }
}

case class DelegateGetResult(list: Seq[Delegate],
                             notFound: DelegateNotFound = DelegateNotFound(Set())) {
  def asResponse(accountId: AccountId): DelegateGetResponse =
    DelegateGetResponse(accountId, list, notFound)

}

case class DelegateGetResponse(accountId: AccountId,
                               list: Seq[Delegate],
                               notFound: DelegateNotFound = DelegateNotFound(Set()))
