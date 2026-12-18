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

package org.apache.james.transport.matchers;

import java.util.Collection;
import java.util.stream.Stream;

import org.apache.james.core.MailAddress;
import org.apache.mailet.AttributeUtils;
import org.apache.mailet.Mail;
import org.apache.mailet.base.GenericMatcher;

import com.google.common.collect.ImmutableList;

public class AuthorizedSource extends GenericMatcher {
    @Override
    public Collection<MailAddress> match(Mail mail) {
        return Stream.concat(
                Stream.of(
                        Mail.SENT_BY_MAILET_ATTRIBUTE.getName(),
                        Mail.SENT_BY_WEBADMIN_ATTRIBUTE.getName(),
                        SMTPIsAuthNetwork.makeAttribute(true).getName())
                    .map(name -> AttributeUtils
                        .getValueAndCastFromMail(mail, name, Boolean.class)
                        .orElse(false)),
                Stream.of(
                        Mail.SMTP_AUTH_USER,
                        Mail.JMAP_AUTH_USER)
                    .map(name -> mail.getAttribute(name).isPresent()))
            .anyMatch(Boolean::booleanValue)
                ? mail.getRecipients()
                : ImmutableList.of();
    }
}
