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

package org.apache.james.jmap.method

import org.apache.james.jmap.core.Id.Id
import org.apache.james.jmap.core.{AccountId, Id, JmapRfc8621Configuration, MaxObjectsInSet, UnsignedInt}
import org.apache.james.jmap.delegation.{DelegateSetRequest, UnparsedDelegateId}
import org.apache.james.jmap.mail.RequestTooLargeException
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class SetRequestTest extends AnyWordSpec with Matchers {
  private def id(value: String): Id = Id.validate(value).toOption.get

  "SetRequest validation" should {
    "reject more items than maxObjectsInSet even when maxObjectsInGet is higher" in {
      val configuration = JmapRfc8621Configuration("http://127.0.0.1", "ws://127.0.0.1",
        maxObjectsInSet = MaxObjectsInSet(UnsignedInt.liftOrThrow(2)))
      val request = DelegateSetRequest(AccountId(id("account")), None, None,
        Some(Seq(UnparsedDelegateId(id("1")), UnparsedDelegateId(id("2")), UnparsedDelegateId(id("3")))))

      request.validate(configuration).left.toOption.get shouldBe a[RequestTooLargeException]
    }

    "accept up to maxObjectsInSet items" in {
      val configuration = JmapRfc8621Configuration("http://127.0.0.1", "ws://127.0.0.1",
        maxObjectsInSet = MaxObjectsInSet(UnsignedInt.liftOrThrow(2)))
      val request = DelegateSetRequest(AccountId(id("account")), None, None,
        Some(Seq(UnparsedDelegateId(id("1")), UnparsedDelegateId(id("2")))))

      request.validate(configuration).isRight shouldBe true
    }
  }
}
