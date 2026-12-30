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

import org.apache.james.jmap.core.CapabilityIdentifier.{CapabilityIdentifier, JAMES_SHARES}
import org.apache.james.jmap.json.MailboxSerializer
import org.apache.james.mailbox.model.TestId
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsArray, JsNumber, Json}

class SharedWithUpdateTest extends AnyWordSpec with Matchers {
  private val MAX_MESSAGE_LENGTH: Int = 20 * 1024
  private val serializer: MailboxSerializer = new MailboxSerializer(new TestId.Factory)
  private val capabilities: Set[CapabilityIdentifier] = Set(JAMES_SHARES)
  private val invalidRights: JsArray = JsArray(Seq.fill(10000)(JsNumber(0)))

  private def cause(result: Either[PatchUpdateValidationException, Update]): String = result match {
    case Left(InvalidUpdateException(_, cause)) => cause
    case other => fail(s"Unexpected $other")
  }

  "sharedWith updates" should {
    "bound the errors reported for a reset" in {
      cause(SharedWithResetUpdate.parse(serializer, capabilities)(Json.obj("bob@domain.tld" -> invalidRights))).length should be < MAX_MESSAGE_LENGTH
    }

    "bound the errors reported for a partial update" in {
      cause(SharedWithPartialUpdate.parse(serializer, capabilities)("sharedWith/bob@domain.tld", invalidRights)).length should be < MAX_MESSAGE_LENGTH
    }

    "still report the error of a single invalid right" in {
      cause(SharedWithResetUpdate.parse(serializer, capabilities)(Json.obj("bob@domain.tld" -> Json.arr(0)))) should include("bob@domain.tld")
    }
  }
}
