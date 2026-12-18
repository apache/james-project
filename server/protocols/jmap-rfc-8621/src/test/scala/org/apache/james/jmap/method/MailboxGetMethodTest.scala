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
import org.apache.james.core.Username
import org.apache.james.jmap.api.change.Limit
import org.apache.james.jmap.core.CapabilityIdentifier.{JMAP_CORE, JMAP_MAIL}
import org.apache.james.jmap.core.Invocation.{Arguments, MethodCallId, MethodName}
import org.apache.james.jmap.core.{AccountId, Invocation, JmapRfc8621Configuration, Properties, SessionTranslator}
import org.apache.james.jmap.http.MailboxesProvisioner
import org.apache.james.jmap.json.MailboxSerializer
import org.apache.james.jmap.mail.{DefaultNamespaceFactory, Ids, MailboxFactory, MailboxGet, MailboxGetRequest, SortOrderProvider}
import org.apache.james.jmap.memory.change.MemoryMailboxChangeRepository
import org.apache.james.jmap.routes.{ProcessingContext, SessionSupplier}
import org.apache.james.jmap.utils.quotas.{QuotaLoaderWithPreloadedDefaultFactory, QuotaReader}
import org.apache.james.mailbox.inmemory.InMemoryId
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources
import org.apache.james.mailbox.model.{MailboxId, MailboxPath}
import org.apache.james.mailbox.store.StoreSubscriptionManager
import org.apache.james.mailbox.{MailboxManager, MailboxSession}
import org.apache.james.metrics.tests.RecordingMetricFactory
import org.mockito.ArgumentMatchers.{any, eq => eqTo}
import org.mockito.Mockito.{mock, spy, times, verify}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsObject, Json}

class MailboxGetMethodTest extends AnyWordSpec with Matchers {
  private val BOB: Username = Username.of("bob")
  private val PARENT: MailboxPath = MailboxPath.forUser(BOB, "parent")
  private val CHILD: MailboxPath = MailboxPath.forUser(BOB, "parent.child")

  private class Fixture {
    private val resources: InMemoryIntegrationResources = InMemoryIntegrationResources.defaultResources()
    val mailboxManager: MailboxManager = spy[MailboxManager](resources.getMailboxManager)
    private val session: MailboxSession = mailboxManager.createSystemSession(BOB)
    val parentId: MailboxId = resources.getMailboxManager.createMailbox(PARENT, session).get()
    val childId: MailboxId = resources.getMailboxManager.createMailbox(CHILD, session).get()

    private val mapperFactory = resources.getMailboxManager.getMapperFactory
    private val idFactory: InMemoryId.Factory = new InMemoryId.Factory
    private val testee: MailboxGetMethod = new MailboxGetMethod(new MailboxSerializer(idFactory),
      mailboxManager,
      new StoreSubscriptionManager(mapperFactory, mapperFactory, resources.getEventBus),
      new QuotaLoaderWithPreloadedDefaultFactory(resources.getDefaultUserQuotaRootResolver, new QuotaReader(resources.getQuotaManager)),
      idFactory,
      new MailboxFactory(mailboxManager, new DefaultNamespaceFactory, SortOrderProvider.DEFAULT),
      mock(classOf[MailboxesProvisioner]),
      new MemoryMailboxChangeRepository(Limit.of(5)),
      JmapRfc8621Configuration.LOCALHOST_CONFIGURATION,
      new RecordingMetricFactory,
      mock(classOf[SessionSupplier]),
      mock(classOf[SessionTranslator]))

    def getChild(properties: Option[Properties]): JsObject = {
      val accountId: AccountId = AccountId("bob")
      val invocation: Invocation = Invocation(MethodName("Mailbox/get"), Arguments(Json.obj()), MethodCallId("c1"))
      val response = testee.doProcess(Set(JMAP_CORE, JMAP_MAIL),
          InvocationWithContext(invocation, ProcessingContext(Map.empty, Map.empty)),
          session,
          MailboxGetRequest(accountId, Some(Ids(List(MailboxGet.asUnparsed(childId)))), properties))
        .block()
      (response.invocation.arguments.value \ "list" \ 0).as[JsObject]
    }

    def verifyParentReads(count: Int): Unit =
      verify(mailboxManager, times(count)).getMailboxReactive(eqTo(PARENT), any(classOf[MailboxSession]))
  }

  "Mailbox/get by ids" should {
    "not read the parent mailbox when parentId is not requested" in {
      val fixture: Fixture = new Fixture

      fixture.getChild(Some(Properties("totalEmails", "unreadEmails"))) shouldBe
        Json.obj("id" -> fixture.childId.serialize(), "totalEmails" -> 0, "unreadEmails" -> 0)

      fixture.verifyParentReads(0)
    }

    "return the parentId when requested" in {
      val fixture: Fixture = new Fixture

      fixture.getChild(Some(Properties("parentId"))) shouldBe
        Json.obj("id" -> fixture.childId.serialize(), "parentId" -> fixture.parentId.serialize())

      fixture.verifyParentReads(1)
    }

    "return the parentId when properties are omitted" in {
      val fixture: Fixture = new Fixture

      (fixture.getChild(None) \ "parentId").as[String] shouldBe fixture.parentId.serialize()
    }
  }
}
