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

import org.apache.james.core.{MailAddress, Username}
import org.apache.james.events.delivery.InVmEventDelivery
import org.apache.james.events.{InVMEventBus, MemoryEventDeadLetters, RetryBackoffConfiguration}
import org.apache.james.jmap.api.identity.{DefaultIdentitySupplier, IdentityCreationRequest, IdentityRepository}
import org.apache.james.jmap.api.model.{EmailAddress, Identity, IdentityId, IdentityName}
import org.apache.james.jmap.core.Id.Id
import org.apache.james.jmap.core.JmapRfc8621Configuration.LOCALHOST_CONFIGURATION
import org.apache.james.jmap.core.{AccountId, Id, JmapRfc8621Configuration, Properties, SetError}
import org.apache.james.jmap.mail.{IdentityCreationId, IdentitySetRequest, UnparsedIdentityId}
import org.apache.james.jmap.memory.identity.MemoryCustomIdentityDAO
import org.apache.james.jmap.routes.ProcessingContext
import org.apache.james.mailbox.{MailboxSession, MailboxSessionUtil}
import org.apache.james.metrics.tests.RecordingMetricFactory
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.{BeforeEach, Test}
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.{mock, when}
import play.api.libs.json.{JsArray, JsObject, Json}
import reactor.core.scala.publisher.{SFlux, SMono}

class IdentitySetAddressLimitTest {
  private val bob: Username = Username.of("bob@domain.tld")
  private val session: MailboxSession = MailboxSessionUtil.create(bob)
  private val unlimited: JmapRfc8621Configuration = LOCALHOST_CONFIGURATION.copy(maxAddressesInIdentity = 0)

  private var dao: MemoryCustomIdentityDAO = _
  private var repository: IdentityRepository = _

  @BeforeEach
  def setUp(): Unit = {
    val supplier = mock(classOf[DefaultIdentitySupplier])
    when(supplier.userCanSendFrom(any(), any())).thenReturn(SMono.just(true))
    when(supplier.listIdentities(any())).thenReturn(SFlux.empty[Identity])
    dao = new MemoryCustomIdentityDAO(new InVMEventBus(new InVmEventDelivery(new RecordingMetricFactory()), RetryBackoffConfiguration.FAST, new MemoryEventDeadLetters()))
    repository = new IdentityRepository(dao, supplier)
  }

  @ParameterizedTest
  @ValueSource(strings = Array("replyTo", "bcc"))
  def createShouldOnlyRejectTheIdentitiesWithTooManyAddresses(property: String): Unit = {
    val results = create(LOCALHOST_CONFIGURATION, "valid" -> creation(property, 256), "invalid" -> creation(property, 257))

    assertThat(results.created.get.keySet).isEqualTo(Set(creationId("valid")))
    assertThat(results.notCreated.get).isEqualTo(Map(creationId("invalid") -> tooManyAddresses(property)))
  }

  @Test
  def createShouldAcceptAnyNumberOfAddressesWithoutLimit(): Unit =
    assertThat(create(unlimited, "valid" -> creation("bcc", 1000)).notCreated.isEmpty).isTrue

  @ParameterizedTest
  @ValueSource(strings = Array("replyTo", "bcc"))
  def updateShouldRejectTooManyAddresses(property: String): Unit = {
    val id = stored(1)

    assertThat(update(id, Json.obj(property -> addresses(257))).notUpdated).isEqualTo(Map(unparsed(id) -> tooManyAddresses(property)))
    assertThat(update(id, Json.obj(property -> addresses(256))).notUpdated).isEqualTo(Map())
  }

  @Test
  def otherPropertiesOfAnIdentityStoredWithMoreAddressesShouldBeUpdated(): Unit = {
    val id = stored(300)

    assertThat(update(id, Json.obj("name" -> "renamed")).notUpdated).isEqualTo(Map())

    val identity = dao.findByIdentityId(bob, id).block()
    assertThat(identity.name).isEqualTo(IdentityName("renamed"))
    assertThat(identity.replyTo.get.size).isEqualTo(300)
  }

  private def stored(count: Int): IdentityId =
    SMono(dao.save(bob, IdentityCreationRequest(name = None,
      email = bob.asMailAddress(),
      replyTo = Some((0 until count).map(i => EmailAddress(None, new MailAddress(s"user$i@domain.tld"))).toList),
      bcc = None,
      textSignature = None,
      htmlSignature = None))).block().id

  private def create(configuration: JmapRfc8621Configuration, creations: (String, JsObject)*): IdentitySetCreatePerformer.CreationResults =
    new IdentitySetCreatePerformer(repository, configuration)
      .create(request(create = Some(creations.map { case (id, json) => creationId(id) -> json }.toMap)), session)
      .block()

  private def update(id: IdentityId, patch: JsObject): IdentitySetUpdatePerformer.IdentitySetUpdateResults =
    new IdentitySetUpdatePerformer(repository, LOCALHOST_CONFIGURATION)
      .update(request(update = Some(Map(unparsed(id) -> patch))), session, ProcessingContext(Map(), Map()))
      .block()

  private def request(create: Option[Map[IdentityCreationId, JsObject]] = None, update: Option[Map[UnparsedIdentityId, JsObject]] = None): IdentitySetRequest =
    IdentitySetRequest(AccountId(id("account")), create, update, None)

  private def creation(property: String, count: Int): JsObject = Json.obj("email" -> bob.asString(), property -> addresses(count))

  private def addresses(count: Int): JsArray = JsArray((0 until count).map(i => Json.obj("email" -> s"user$i@domain.tld")))

  private def tooManyAddresses(property: String): SetError =
    SetError.invalidArguments(SetError.SetErrorDescription("An identity can not have more than 256 addresses in a property"),
      Some(Properties.toProperties(Set(property))))

  private def id(value: String): Id = Id.validate(value).toOption.get

  private def creationId(value: String): IdentityCreationId = IdentityCreationId(id(value))

  private def unparsed(identityId: IdentityId): UnparsedIdentityId = UnparsedIdentityId(id(identityId.id.toString))
}
