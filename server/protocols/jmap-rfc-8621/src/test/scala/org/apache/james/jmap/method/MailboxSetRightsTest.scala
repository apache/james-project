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
import org.apache.james.jmap.core.CapabilityIdentifier.{CapabilityIdentifier, JAMES_SHARES, JMAP_CORE, JMAP_MAIL}
import org.apache.james.jmap.core.{AccountId, Id, SetError}
import org.apache.james.jmap.json.MailboxSerializer
import org.apache.james.jmap.mail.{MailboxPatchObject, MailboxSetRequest, UnparsedMailboxId}
import org.apache.james.mailbox.inmemory.InMemoryId
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources
import org.apache.james.mailbox.model.MailboxACL.Right
import org.apache.james.mailbox.model.{MailboxACL, MailboxId, MailboxPath}
import org.apache.james.mailbox.store.{StoreMailboxManager, StoreSubscriptionManager}
import org.apache.james.mailbox.{MailboxSession, MailboxSessionUtil}
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.{BeforeEach, Test}
import play.api.libs.json.{JsString, JsValue}

class MailboxSetRightsTest {
  private val alice: Username = Username.of("alice@domain.tld")
  private val bob: Username = Username.of("bob@domain.tld")
  private val aliceSession: MailboxSession = MailboxSessionUtil.create(alice)
  private val bobSession: MailboxSession = MailboxSessionUtil.create(bob)
  private val capabilities: Set[CapabilityIdentifier] = Set(JMAP_CORE, JMAP_MAIL, JAMES_SHARES)

  private var mailboxManager: StoreMailboxManager = _
  private var updatePerformer: MailboxSetUpdatePerformer = _
  private var deletePerformer: MailboxSetDeletePerformer = _

  @BeforeEach
  def setUp(): Unit = {
    val resources = InMemoryIntegrationResources.defaultResources()
    mailboxManager = resources.getMailboxManager
    val mailboxIdFactory = new InMemoryId.Factory
    val subscriptionManager = new StoreSubscriptionManager(mailboxManager.getMapperFactory, mailboxManager.getMapperFactory, resources.getEventBus)
    updatePerformer = new MailboxSetUpdatePerformer(new MailboxSerializer(mailboxIdFactory), mailboxManager, subscriptionManager, mailboxIdFactory)
    deletePerformer = new MailboxSetDeletePerformer(mailboxManager, subscriptionManager, mailboxIdFactory)
  }

  @Test
  def renameWithoutTheRightToCreateShouldGetTheSameErrorWhetherTheTargetExistsOrNot(): Unit = {
    val shared = sharedWithBob("shared", Right.Lookup)
    create("secret")

    assertThat(update(shared, Map("name" -> JsString("secret")))).isEqualTo(update(shared, Map("name" -> JsString("absent"))))
  }

  @Test
  def moveWithoutTheRightToCreateShouldGetTheSameErrorWhetherTheTargetExistsOrNot(): Unit = {
    val shared = sharedWithBob("shared", Right.Lookup)
    create("shared.secret")
    val own = mailboxManager.createMailbox(MailboxPath.forUser(bob, "own"), bobSession).get()
    val parent = JsString(shared.serialize())

    assertThat(update(own, Map("parentId" -> parent, "name" -> JsString("secret"))))
      .isEqualTo(update(own, Map("parentId" -> parent, "name" -> JsString("absent"))))
  }

  @Test
  def renameWithTheRightToCreateShouldStillTellThatTheTargetExists(): Unit = {
    val parent = sharedWithBob("shared", Right.Lookup, Right.CreateMailbox)
    create("shared.existing")
    val own = mailboxManager.createMailbox(MailboxPath.forUser(bob, "own"), bobSession).get()

    assertThat(update(own, Map("parentId" -> JsString(parent.serialize()), "name" -> JsString("existing"))).`type`)
      .isEqualTo(SetError.invalidArgumentValue)
  }

  @Test
  def destroyWithoutTheRightToDeleteShouldGetTheSameErrorWhetherTheMailboxHasChildrenOrNot(): Unit = {
    val withChild = sharedWithBob("withChild", Right.Lookup)
    create("withChild.secret")
    val withoutChild = sharedWithBob("withoutChild", Right.Lookup)

    assertThat(destroy(withChild).`type`).isEqualTo(destroy(withoutChild).`type`)
  }

  @Test
  def destroyWithTheRightToDeleteShouldStillTellThatTheMailboxHasChildren(): Unit = {
    val shared = sharedWithBob("shared", Right.Lookup, Right.DeleteMailbox)
    create("shared.child")

    assertThat(destroy(shared).`type`.value).isEqualTo("mailboxHasChild")
  }

  @Test
  def destroyWithoutTheRightToLookupShouldAnswerNotFoundWithoutNamingTheMailbox(): Unit = {
    val hidden = sharedWithBob("hidden", Right.Read)

    val error = destroy(hidden)

    assertThat(error.`type`).isEqualTo(SetError.notFoundValue)
    assertThat(error.description.toString).doesNotContain("#private")
  }

  private def create(name: String): MailboxId = mailboxManager.createMailbox(MailboxPath.forUser(alice, name), aliceSession).get()

  private def sharedWithBob(name: String, rights: Right*): MailboxId = {
    val id = create(name)
    mailboxManager.applyRightsCommand(id, MailboxACL.command().forUser(bob).rights(rights: _*).asAddition(), aliceSession)
    id
  }

  private def update(id: MailboxId, patch: Map[String, JsValue]): SetError =
    updatePerformer.updateMailboxes(bobSession, setRequest.copy(update = Some(Map(unparsed(id) -> MailboxPatchObject(patch)))), capabilities)
      .block().notUpdated(unparsed(id))

  private def destroy(id: MailboxId): SetError =
    deletePerformer.deleteMailboxes(bobSession, setRequest.copy(destroy = Some(Seq(unparsed(id)))), supportSharedMailbox = true)
      .block().retrieveErrors(unparsed(id))

  private def unparsed(id: MailboxId): UnparsedMailboxId = UnparsedMailboxId(Id.validate(id.serialize()).toOption.get)

  private def setRequest: MailboxSetRequest = MailboxSetRequest(AccountId(Id.validate("account").toOption.get), None, None, None, None, None)
}
