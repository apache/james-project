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

import eu.timepit.refined.auto._
import jakarta.inject.Inject
import org.apache.james.jmap.core.SetError.SetErrorDescription
import org.apache.james.jmap.core.{JmapRfc8621Configuration, Properties, SetError}
import org.apache.james.mailbox.MailboxSession
import org.apache.mailet.Mail
import reactor.core.scala.publisher.SMono

/**
 * Rejects submissions carrying more recipients than `send.max.rcpt`, with the `tooManyRecipients` SetError
 * defined by RFC 8621 section 7.5. 0 means no limit, as for `maxRcpt` of the SMTP `MaxRcptHandler`.
 *
 * The JMAP counterpart of the SMTP `MaxRcptHandler`.
 */
class MaxRcptEmailSubmissionSetValidation @Inject()(configuration: JmapRfc8621Configuration) extends EmailSubmissionSetValidation {
  private val maxRecipients: Int = configuration.maxRecipientsOnSend

  override def validate(mail: Mail, mailboxSession: MailboxSession): SMono[Option[SetError]] =
    SMono.just(Some(mail.getRecipients.size())
      .filter(count => maxRecipients > 0 && count > maxRecipients)
      .map(count => SetError.tooManyRecipients(
        SetErrorDescription(s"Attempt to send a mail to $count recipients while the maximum is $maxRecipients"),
        maxRecipients,
        Some(Properties("envelope.rcptTo")))))
}
