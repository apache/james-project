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

package org.apache.james.jmap.method

import org.apache.james.jmap.core.Id.Id
import org.apache.james.jmap.core.{Id, IdOrCreationReference, UTCDate}
import org.apache.james.jmap.mail.{EmailSubmissionCreationId, EmailSubmissionCreationResponse, EmailSubmissionId}
import org.apache.james.jmap.method.EmailSubmissionSetMethod.{CreationFailure, CreationResults, CreationSuccess}
import org.apache.james.mailbox.model.TestMessageId
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class EmailSubmissionCreationResultsTest extends AnyWordSpec with Matchers {
  private def id(value: String): Id = Id.validate(value).toOption.get

  private def reference(value: String): IdOrCreationReference = IdOrCreationReference.validate(value).toOption.get

  private def success(creationId: String, messageId: Long): CreationSuccess = CreationSuccess(
    emailSubmissionCreationId = EmailSubmissionCreationId(id(creationId)),
    emailSubmissionCreationResponse = EmailSubmissionCreationResponse(EmailSubmissionId(id("submission")), UTCDate(java.time.ZonedDateTime.now())),
    messageId = TestMessageId.of(messageId))

  private val results: CreationResults = CreationResults(Seq(success("k1", 1),
    CreationFailure(EmailSubmissionCreationId(id("k2")), new RuntimeException()),
    success("k3", 3), success("k3", 4)))

  "CreationResults" should {
    "resolve the message of a success, the first one for a creation id" in {
      results.resolveMessageId(reference("#k1")) should equal(Right(Some(TestMessageId.of(1))))
      results.resolveMessageId(reference("#k3")) should equal(Right(Some(TestMessageId.of(3))))
    }

    "resolve no message for a failure" in {
      results.resolveMessageId(reference("#k2")) should equal(Right(None))
    }

    "reject an unknown reference" in {
      results.resolveMessageId(reference("#k4")).left.map(_.getMessage) should equal(Left("#k4 cannot be referenced in current method call"))
    }
  }
}
