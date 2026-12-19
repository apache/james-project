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
 * ***************************************************************/

package org.apache.james.jmap.mail

import org.apache.james.core.MailAddress
import org.apache.james.jmap.api.model.{HtmlSignature, Identity, IdentityId, IdentityName, MayDeleteIdentity, TextSignature}
import org.apache.james.jmap.core.Id.Id
import org.apache.james.jmap.core.{AccountId, Id}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class IdentityGetRequestTest extends AnyWordSpec with Matchers {
  private val identities: List[Identity] = List.fill(3)(Identity(id = IdentityId.generate,
    name = IdentityName("Bob"),
    email = new MailAddress("bob@domain.tld"),
    replyTo = None,
    bcc = None,
    textSignature = TextSignature.DEFAULT,
    htmlSignature = HtmlSignature.DEFAULT,
    mayDelete = MayDeleteIdentity(true)))

  private def id(value: String): Id = Id.validate(value).toOption.get

  private def response(ids: Option[List[String]]): IdentityGetResponse =
    IdentityGetRequest(AccountId(id("account")), ids.map(values => IdentityIds(values.map(value => UnparsedIdentityId(id(value))))), None)
      .computeResponse(identities)

  "Identity/get response" should {
    "hold all the identities without ids" in {
      val all = response(None)

      (all.list, all.notFound) should equal((identities, None))
    }

    "hold the requested identities in the order they are listed, and the unknown ids in the order they are requested" in {
      val unknown = IdentityId.generate.id.toString
      val some = response(Some(List("invalid", identities(2).id.id.toString, unknown, identities.head.id.id.toString)))

      some.list should equal(List(identities.head, identities(2)))
      some.notFound.map(_.ids.map(_.id.value)) should equal(Some(List("invalid", unknown)))
    }

    "hold no identity with empty ids" in {
      val none = response(Some(List()))

      (none.list, none.notFound) should equal((List(), None))
    }
  }
}
