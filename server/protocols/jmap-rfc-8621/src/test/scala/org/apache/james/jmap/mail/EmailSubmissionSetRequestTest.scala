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

import org.apache.james.jmap.core.Id.Id
import org.apache.james.jmap.core.JmapRfc8621Configuration.LOCALHOST_CONFIGURATION
import org.apache.james.jmap.core.{AccountId, Id, IdOrCreationReference}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsObject, Json}

class EmailSubmissionSetRequestTest extends AnyWordSpec with Matchers {
  private val maxObjectsInSet: Int = LOCALHOST_CONFIGURATION.maxObjectsInSet.value.value.toInt

  private def id(value: String): Id = Id.validate(value).toOption.get

  private def request(createCount: Int, updateReferences: Seq[String] = Seq(), destroyReferences: Seq[String] = Seq()): EmailSubmissionSetRequest =
    EmailSubmissionSetRequest(accountId = AccountId(id("account")),
      create = Some((0 until createCount).map(i => EmailSubmissionCreationId(id(s"k$i")) -> Json.obj()).toMap),
      update = None,
      destroy = None,
      onSuccessUpdateEmail = Some(updateReferences.map(reference => IdOrCreationReference.validate(reference).toOption.get -> (Json.obj(): JsObject)).toMap),
      onSuccessDestroyEmail = Some(destroyReferences.map(reference => IdOrCreationReference.validate(reference).toOption.get).toList))

  "EmailSubmissionSetRequest validation" should {
    "accept references to the creations of the call" in {
      val references = (0 until maxObjectsInSet).map(i => s"#k$i")
      val valid = request(maxObjectsInSet, references, references)

      valid.validate(LOCALHOST_CONFIGURATION) should equal(scala.Right(valid))
    }

    "reject a reference to an unknown creation" in {
      Seq(request(2, updateReferences = Seq("#k1", "#unknown")), request(2, destroyReferences = Seq("#k1", "#unknown")))
        .map(_.validate(LOCALHOST_CONFIGURATION).left.map(_.getMessage))
        .distinct should equal(Seq(Left("#unknown cannot be referenced in current method call")))
    }

    "reject more onSuccessDestroyEmail references than the limit" in {
      request(1, destroyReferences = Seq.fill(maxObjectsInSet)("#k0")).validate(LOCALHOST_CONFIGURATION).isRight should equal(true)
      request(1, destroyReferences = Seq.fill(maxObjectsInSet + 1)("#k0")).validate(LOCALHOST_CONFIGURATION)
        .left.map(_.getClass) should equal(Left(classOf[RequestTooLargeException]))
    }

    "reject more onSuccessUpdateEmail references than the limit, before looking for the creations" in {
      request(maxObjectsInSet, updateReferences = (0 to maxObjectsInSet).map(i => s"#k$i")).validate(LOCALHOST_CONFIGURATION)
        .left.map(_.getClass) should equal(Left(classOf[RequestTooLargeException]))
    }

    "check the number of creations before the references" in {
      request(maxObjectsInSet + 1, Seq("#unknown")).validate(LOCALHOST_CONFIGURATION).left.map(_.getClass) should equal(
        Left(classOf[RequestTooLargeException]))
    }
  }
}
