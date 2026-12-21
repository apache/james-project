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

import org.apache.james.core.Username
import org.apache.james.jmap.core.{JmapRfc8621Configuration, SetError}
import org.apache.james.mailbox.MailboxSessionUtil
import org.apache.james.server.core.MailImpl
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class MaxRcptEmailSubmissionSetValidationTest {
  private def validate(recipients: Int, configuration: JmapRfc8621Configuration = JmapRfc8621Configuration.LOCALHOST_CONFIGURATION): Option[SetError] = {
    val mail = MailImpl.builder()
      .name("mail")
      .sender("bob@domain.tld")
      .addRecipients((1 to recipients).map(i => s"rcpt$i@domain.tld"): _*)
      .build()
    new MaxRcptEmailSubmissionSetValidation(configuration)
      .validate(mail, MailboxSessionUtil.create(Username.of("bob@domain.tld")))
      .block()
  }

  @Test
  def shouldAcceptTheMaximumNumberOfRecipients(): Unit =
    assertThat(validate(1000).isEmpty).isTrue

  @Test
  def shouldRejectMoreRecipientsThanTheMaximum(): Unit = {
    val setError = validate(1001).get

    assertThat(setError.`type`.value).isEqualTo("tooManyRecipients")
    assertThat(setError.maxRecipients.get).isEqualTo(1000)
  }

  @Test
  def shouldAcceptAnyNumberOfRecipientsWhenTheMaximumIsZero(): Unit =
    assertThat(validate(2001, JmapRfc8621Configuration.LOCALHOST_CONFIGURATION.copy(maxRecipientsOnSend = 0)).isEmpty).isTrue
}
