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
import org.apache.james.jmap.core.CapabilityIdentifier.{CapabilityIdentifier, JMAP_CORE, JMAP_MAIL}
import org.apache.james.jmap.core.{AccountId, Id, SetError}
import org.apache.james.jmap.json.MailboxSerializer
import org.apache.james.jmap.mail.{MailboxCreationId, MailboxPatchObject, MailboxSetRequest, UnparsedMailboxId}
import org.apache.james.jmap.routes.{ProcessingContext, SessionSupplier}
import org.apache.james.jmap.utils.quotas.{QuotaLoaderWithPreloadedDefaultFactory, QuotaReader}
import org.apache.james.mailbox.inmemory.InMemoryId
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources
import org.apache.james.mailbox.model.MailboxPath
import org.apache.james.mailbox.store.StoreSubscriptionManager
import org.apache.james.mailbox.{MailboxCountLimit, MailboxSession, MailboxSessionUtil}
import org.apache.james.metrics.tests.RecordingMetricFactory
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import play.api.libs.json.{JsString, Json}

class MailboxSetCountLimitTest {
  private val bob: Username = Username.of("bob@domain.tld")
  private val session: MailboxSession = MailboxSessionUtil.create(bob)
  private val capabilities: Set[CapabilityIdentifier] = Set(JMAP_CORE, JMAP_MAIL)

  @Test
  def renamingInboxAtTheLimitShouldAnswerOverQuota(): Unit = {
    val resources = InMemoryIntegrationResources.defaultResources()
    val mailboxManager = resources.getMailboxManager
    mailboxManager.setMailboxCountLimit(new MailboxCountLimit(1))
    val mailboxIdFactory = new InMemoryId.Factory
    val testee = new MailboxSetUpdatePerformer(new MailboxSerializer(mailboxIdFactory), mailboxManager,
      new StoreSubscriptionManager(mailboxManager.getMapperFactory, mailboxManager.getMapperFactory, resources.getEventBus), mailboxIdFactory)
    val inbox = UnparsedMailboxId(Id.validate(mailboxManager.createMailbox(MailboxPath.inbox(bob), session).get().serialize()).toOption.get)

    val request = MailboxSetRequest(AccountId(Id.validate("account").toOption.get), None, None,
      Some(Map(inbox -> MailboxPatchObject(Map("name" -> JsString("renamed"))))), None, None)

    assertThat(testee.updateMailboxes(session, request, capabilities).block().notUpdated(inbox).`type`)
      .isEqualTo(SetError.overQuotaValue)
  }

  @Test
  def createAtTheLimitShouldAnswerOverQuota(): Unit = {
    val resources = InMemoryIntegrationResources.defaultResources()
    val mailboxManager = resources.getMailboxManager
    mailboxManager.setMailboxCountLimit(new MailboxCountLimit(1))
    val mailboxIdFactory = new InMemoryId.Factory
    val testee = new MailboxSetCreatePerformer(new MailboxSerializer(mailboxIdFactory), mailboxManager,
      new StoreSubscriptionManager(mailboxManager.getMapperFactory, mailboxManager.getMapperFactory, resources.getEventBus), mailboxIdFactory,
      new QuotaLoaderWithPreloadedDefaultFactory(resources.getDefaultUserQuotaRootResolver, new QuotaReader(resources.getQuotaManager)),
      new RecordingMetricFactory(), mock(classOf[SessionSupplier]))
    mailboxManager.createMailbox(MailboxPath.inbox(bob), session)

    val id = MailboxCreationId(Id.validate("k").toOption.get)
    val request = MailboxSetRequest(AccountId(Id.validate("account").toOption.get), None,
      Some(Map(id -> Json.obj("name" -> "created"))), None, None, None)

    assertThat(testee.createMailboxes(session, request, ProcessingContext(Map.empty, Map.empty), supportSharedMailbox = false)
        .block()._1.retrieveErrors(id).`type`)
      .isEqualTo(SetError.overQuotaValue)
    assertThat(mailboxManager.list(session)).containsExactly(MailboxPath.inbox(bob))
  }
}
