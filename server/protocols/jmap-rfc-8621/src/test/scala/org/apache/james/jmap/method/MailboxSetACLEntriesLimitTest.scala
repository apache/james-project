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

import org.apache.james.core.Username
import org.apache.james.jmap.core.CapabilityIdentifier.{CapabilityIdentifier, JAMES_SHARES, JMAP_CORE, JMAP_MAIL}
import org.apache.james.jmap.core.{AccountId, Id, SetError}
import org.apache.james.jmap.json.MailboxSerializer
import org.apache.james.jmap.mail.{MailboxCreationId, MailboxPatchObject, MailboxSetRequest, UnparsedMailboxId}
import org.apache.james.jmap.routes.{ProcessingContext, SessionSupplier}
import org.apache.james.jmap.utils.quotas.{QuotaLoaderWithPreloadedDefaultFactory, QuotaReader}
import org.apache.james.mailbox.MailboxManager.MailboxSearchFetchType
import org.apache.james.mailbox.inmemory.InMemoryId
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources
import org.apache.james.mailbox.model.MailboxACL.{EntryKey, Rfc4314Rights, Right}
import org.apache.james.mailbox.model.search.MailboxQuery
import org.apache.james.mailbox.model.{MailboxACL, MailboxId, MailboxPath}
import org.apache.james.mailbox.store.{StoreMailboxManager, StoreSubscriptionManager}
import org.apache.james.mailbox.{MailboxSession, MailboxSessionUtil}
import org.apache.james.metrics.tests.RecordingMetricFactory
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.{BeforeEach, Test}
import org.mockito.Mockito.mock
import play.api.libs.json.{JsObject, JsValue, Json}
import reactor.core.scala.publisher.SFlux

import scala.jdk.CollectionConverters._

class MailboxSetACLEntriesLimitTest {
  private val bob: Username = Username.of("bob@domain.tld")
  private val session: MailboxSession = MailboxSessionUtil.create(bob)
  private val rights: Rfc4314Rights = new Rfc4314Rights(Right.Lookup, Right.Read)
  private val capabilities: Set[CapabilityIdentifier] = Set(JMAP_CORE, JMAP_MAIL, JAMES_SHARES)

  private var mailboxManager: StoreMailboxManager = _
  private var createPerformer: MailboxSetCreatePerformer = _
  private var updatePerformer: MailboxSetUpdatePerformer = _

  @BeforeEach
  def setUp(): Unit = {
    val resources = InMemoryIntegrationResources.defaultResources()
    mailboxManager = resources.getMailboxManager
    val mailboxIdFactory = new InMemoryId.Factory
    val serializer = new MailboxSerializer(mailboxIdFactory)
    val subscriptionManager = new StoreSubscriptionManager(mailboxManager.getMapperFactory, mailboxManager.getMapperFactory, resources.getEventBus)
    createPerformer = new MailboxSetCreatePerformer(serializer, mailboxManager, subscriptionManager, mailboxIdFactory,
      new QuotaLoaderWithPreloadedDefaultFactory(resources.getDefaultUserQuotaRootResolver, new QuotaReader(resources.getQuotaManager)),
      new RecordingMetricFactory(), mock(classOf[SessionSupplier]))
    updatePerformer = new MailboxSetUpdatePerformer(serializer, mailboxManager, subscriptionManager, mailboxIdFactory)
  }

  @Test
  def createShouldAcceptEntriesUpToTheLimit(): Unit = {
    assertThat(create(1000).isDefined).isFalse
    assertThat(mailboxNames).containsOnly("created")
  }

  @Test
  def createShouldRefuseEntriesAboveTheLimit(): Unit = {
    assertThat(create(1001).get.`type`).isEqualTo(SetError.invalidPropertiesValue)
    assertThat(mailboxNames).isEmpty()
  }

  @Test
  def resetShouldRefuseEntriesAboveTheLimit(): Unit = {
    val id = mailboxWith(1)

    assertThat(update(id, reset(1001)).get.`type`).isEqualTo(SetError.invalidArgumentValue)
    assertThat(entries(id)).isEqualTo(1)
    assertThat(update(id, reset(1000)).isDefined).isFalse
    assertThat(entries(id)).isEqualTo(1000)
  }

  @Test
  def resetShouldNotGrowAnACLAboveTheLimit(): Unit = {
    val id = mailboxWith(1500)

    assertThat(update(id, reset(1501)).get.`type`).isEqualTo(SetError.invalidArgumentValue)
    assertThat(update(id, reset(1400)).isDefined).isFalse
    assertThat(entries(id)).isEqualTo(1400)
  }

  @Test
  def partialUpdateShouldRefuseAllItsEntriesAboveTheLimit(): Unit = {
    val id = mailboxWith(999)

    assertThat(update(id, partial("new1") ++ partial("new2")).get.`type`).isEqualTo(SetError.invalidArgumentValue)
    assertThat(entries(id)).isEqualTo(999)
    assertThat(update(id, partial("new1")).isDefined).isFalse
    assertThat(entries(id)).isEqualTo(1000)
  }

  @Test
  def partialUpdateShouldChangeAndRemoveTheEntriesOfAnACLAboveTheLimit(): Unit = {
    val id = mailboxWith(1500)

    assertThat(update(id, partial("user1", Json.arr("l"))).isDefined).isFalse
    assertThat(update(id, partial("user2", Json.arr())).isDefined).isFalse
    assertThat(entries(id)).isEqualTo(1499)
    // One entry replaces another one
    assertThat(update(id, partial("user3", Json.arr()) ++ partial("new1")).isDefined).isFalse
    assertThat(update(id, partial("new2")).get.`type`).isEqualTo(SetError.invalidArgumentValue)
    assertThat(entries(id)).isEqualTo(1499)
  }

  @Test
  def aUserThatCanNotChangeTheACLShouldNotKnowThatTheLimitIsReached(): Unit = {
    val id = mailboxWith(1000)

    assertThat(update(id, partial("new1"), MailboxSessionUtil.create(Username.of("user1@domain.tld"))).get.`type`)
      .isEqualTo(SetError.forbiddenValue)
  }

  private def create(size: Int): Option[SetError] = {
    val id = MailboxCreationId(Id.validate("k").toOption.get)
    val request = setRequest.copy(create = Some(Map(id -> Json.obj("name" -> "created", "rights" -> sharees(size)))))
    createPerformer.createMailboxes(session, request, ProcessingContext(Map.empty, Map.empty), supportSharedMailbox = true)
      .block()._1.retrieveErrors.get(id)
  }

  private def update(id: MailboxId, patch: Map[String, JsValue], mailboxSession: MailboxSession = session): Option[SetError] =
    updatePerformer.updateMailboxes(mailboxSession,
        setRequest.copy(update = Some(Map(UnparsedMailboxId(Id.validate(id.serialize()).toOption.get) -> MailboxPatchObject(patch)))), capabilities)
      .block().notUpdated.values.headOption

  private def setRequest: MailboxSetRequest = MailboxSetRequest(AccountId(Id.validate("account").toOption.get), None, None, None, None, None)

  private def reset(size: Int): Map[String, JsValue] = Map("sharedWith" -> sharees(size))

  private def partial(user: String, rights: JsValue = Json.arr("l", "r")): Map[String, JsValue] = Map(s"sharedWith/$user@domain.tld" -> rights)

  private def sharees(size: Int): JsObject = JsObject((0 until size).map(i => s"user$i@domain.tld" -> Json.arr("l", "r")))

  private def mailboxWith(size: Int): MailboxId = {
    val id = mailboxManager.createMailbox(MailboxPath.forUser(bob, "shared"), session).get()
    mailboxManager.setRights(id, new MailboxACL((0 until size).map(i => EntryKey.createUserEntryKey(s"user$i@domain.tld") -> rights).toMap.asJava), session)
    id
  }

  private def entries(id: MailboxId): Int = mailboxManager.listRights(id, session).getEntries.size()

  private def mailboxNames: java.util.List[String] =
    SFlux(mailboxManager.search(MailboxQuery.privateMailboxesBuilder(session).build(), MailboxSearchFetchType.Minimal, session))
      .map(_.getPath.getName)
      .collectSeq().block().asJava
}
