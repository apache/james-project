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

import org.apache.james.jmap.core.AccountId
import org.apache.james.jmap.mail.{MailboxGet, MailboxSetRequest, RemoveEmailsOnDestroy}
import org.apache.james.mailbox.MailboxSession
import org.apache.james.mailbox.inmemory.DomainSharedMailboxesFixture.{SHARED_NAMESPACE, SHARED_OWNER}
import org.apache.james.mailbox.inmemory.{DomainSharedMailboxesFixture, InMemoryId, InMemoryMailboxManager}
import org.apache.james.mailbox.model.MailboxPath
import org.apache.james.mailbox.store.StoreSubscriptionManager
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class MailboxSetDeletePerformerTest {
  private val folder: MailboxPath = MailboxPath.forUser(SHARED_OWNER, "folder")
  // JMAP refuses to destroy Templates itself, a system mailbox
  private val subscribedByDefault: MailboxPath = new MailboxPath(SHARED_NAMESPACE, SHARED_OWNER, "Templates.Sales")

  private var mailboxManager: InMemoryMailboxManager = _
  private var subscriptionManager: StoreSubscriptionManager = _
  private var testee: MailboxSetDeletePerformer = _
  private var session: MailboxSession = _

  @BeforeEach
  def setUp(): Unit = {
    val resources = DomainSharedMailboxesFixture.resources()
    mailboxManager = resources.getMailboxManager
    subscriptionManager = new StoreSubscriptionManager(mailboxManager.getMapperFactory, mailboxManager.getMapperFactory,
      resources.getEventBus, resources.getStoreRightManager)
    testee = new MailboxSetDeletePerformer(mailboxManager, subscriptionManager, new InMemoryId.Factory)
    session = mailboxManager.createSystemSession(SHARED_OWNER)
  }

  @ParameterizedTest
  @ValueSource(booleans = Array(true, false))
  def destroyShouldNotHideAMailboxSubscribedByDefaultWhenRecreated(removeEmails: Boolean): Unit = {
    mailboxManager.createMailbox(subscribedByDefault, session)
    destroy(subscribedByDefault, removeEmails)
    mailboxManager.createMailbox(subscribedByDefault, session)

    assertThat(subscriptionManager.subscriptions(session)).contains(subscribedByDefault)
  }

  @ParameterizedTest
  @ValueSource(booleans = Array(true, false))
  def destroyShouldDeleteTheSubscription(removeEmails: Boolean): Unit = {
    mailboxManager.createMailbox(folder, session)
    subscriptionManager.subscribe(session, folder)
    destroy(folder, removeEmails)

    assertThat(subscriptionManager.subscriptions(session)).isEmpty()
  }

  private def destroy(path: MailboxPath, removeEmails: Boolean): Unit = {
    val request = MailboxSetRequest(accountId = AccountId.from(SHARED_OWNER).toOption.get,
      ifInState = None,
      create = None,
      update = None,
      destroy = Some(Seq(MailboxGet.asUnparsed(mailboxManager.getMailbox(path, session).getId))),
      onDestroyRemoveEmails = Some(RemoveEmailsOnDestroy(removeEmails)))
    val results = testee.deleteMailboxes(session, request, supportSharedMailbox = true).block()

    assertThat(results.destroyed.size).isEqualTo(1)
  }
}
