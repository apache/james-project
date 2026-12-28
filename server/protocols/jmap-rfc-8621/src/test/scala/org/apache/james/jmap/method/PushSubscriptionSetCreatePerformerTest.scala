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

import java.net.UnknownHostException
import java.time.{Clock, Duration, Instant}

import com.google.common.collect.ImmutableSet
import org.apache.james.core.Username
import org.apache.james.jmap.api.change.TypeStateFactory
import org.apache.james.jmap.api.model.TypeName
import org.apache.james.jmap.api.pushsubscription.PushSubscriptionRepository
import org.apache.james.jmap.change.EmailTypeName
import org.apache.james.jmap.core.{Id, JmapRfc8621Configuration, PushSubscriptionCreationId, PushSubscriptionSetRequest, SetError, UnparsedPushSubscriptionId}
import org.apache.james.jmap.json.PushSubscriptionSerializer
import org.apache.james.jmap.memory.pushsubscription.MemoryPushSubscriptionRepository
import org.apache.james.jmap.method.PushSubscriptionSetCreatePerformer.CreationFailure
import org.apache.james.jmap.pushsubscription.{ForbiddenPushServerAddressException, WebPushClient}
import org.apache.james.mailbox.MailboxSessionUtil
import org.apache.james.utils.UpdatableTickingClock
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.{doReturn, mock, spy, when}
import play.api.libs.json.Json
import reactor.core.scala.publisher.{SFlux, SMono}

class PushSubscriptionSetCreatePerformerTest {
  private val clientId: PushSubscriptionCreationId = PushSubscriptionCreationId(Id.validate("k1").toOption.get)

  @Test
  def forbiddenAndUnknownHostsShouldGetTheSameError(): Unit = {
    val forbidden = CreationFailure(clientId, ForbiddenPushServerAddressException("http://cassandra is targeting a site local address")).asMessageSetError
    val unknown = CreationFailure(clientId, new UnknownHostException("cassandra")).asMessageSetError

    assertThat(forbidden).isEqualTo(unknown)
    assertThat(forbidden.description.description).doesNotContain("cassandra")
  }

  private val bob: Username = Username.of("bob")
  private val typeStateFactory: TypeStateFactory = TypeStateFactory(ImmutableSet.of[TypeName](EmailTypeName))

  private def performer(repository: PushSubscriptionRepository, clock: Clock): PushSubscriptionSetCreatePerformer = {
    val webPushClient: WebPushClient = mock(classOf[WebPushClient])
    when(webPushClient.push(any(), any())).thenReturn(SMono.empty[Unit])

    new PushSubscriptionSetCreatePerformer(repository, new PushSubscriptionSerializer(typeStateFactory),
      new PushSubscriptionSetCreateProcessor(webPushClient), JmapRfc8621Configuration.LOCALHOST_CONFIGURATION.copy(maxPushSubscriptionsPerUser = 2), clock)
  }

  private def create(performer: PushSubscriptionSetCreatePerformer, deviceClientId: String,
                     destroy: Option[Seq[UnparsedPushSubscriptionId]] = None): PushSubscriptionSetCreatePerformer.CreationResults =
    performer.create(PushSubscriptionSetRequest(
      create = Some(Map(clientId -> Json.obj(
        "deviceClientId" -> deviceClientId,
        "url" -> "https://push.example.com/",
        "types" -> Json.arr("Email")))),
      update = None,
      destroy = destroy), MailboxSessionUtil.create(bob)).block()

  @Test
  def createShouldBeRefusedOnceTheMaximumNumberOfSubscriptionsIsReached(): Unit = {
    val clock = new UpdatableTickingClock(Instant.now())
    val repository = new MemoryPushSubscriptionRepository(clock, typeStateFactory)
    val testee = performer(repository, clock)

    assertThat(create(testee, "a").created.size).isEqualTo(1)
    assertThat(create(testee, "b").created.size).isEqualTo(1)

    assertThat(create(testee, "c").notCreated.flatMap(_.get(clientId)).map(_.`type`.value)).isEqualTo(Some(SetError.overQuotaValue.value))
    assertThat(SFlux.fromPublisher(repository.list(bob)).collectSeq().block().size).isEqualTo(2)
  }

  @Test
  def createShouldRemoveTheExpiredSubscriptions(): Unit = {
    val clock = new UpdatableTickingClock(Instant.now())
    val repository = new MemoryPushSubscriptionRepository(clock, typeStateFactory)
    val testee = performer(repository, clock)
    create(testee, "a")
    create(testee, "b")

    clock.setInstant(clock.instant().plus(Duration.ofDays(30)))

    assertThat(create(testee, "c").created.size).isEqualTo(1)
    assertThat(SFlux.fromPublisher(repository.list(bob)).collectSeq().block().size).isEqualTo(1)
  }

  @Test
  def createShouldNotCountTheSubscriptionsDestroyedByTheSameRequest(): Unit = {
    val clock = new UpdatableTickingClock(Instant.now())
    val repository = new MemoryPushSubscriptionRepository(clock, typeStateFactory)
    val testee = performer(repository, clock)
    create(testee, "a")
    create(testee, "b")
    val replaced = SFlux.fromPublisher(repository.list(bob)).collectSeq().block().head.id

    assertThat(create(testee, "c", destroy = Some(Seq(UnparsedPushSubscriptionId.of(replaced)))).created.size).isEqualTo(1)
  }

  @Test
  def createShouldSucceedWhenTheExpiredSubscriptionsCannotBeRemoved(): Unit = {
    val clock = new UpdatableTickingClock(Instant.now())
    val repository = spy(new MemoryPushSubscriptionRepository(clock, typeStateFactory))
    val testee = performer(repository, clock)
    create(testee, "a")
    create(testee, "b")
    doReturn(SMono.error[Void](new RuntimeException("mocked"))).when(repository).revoke(any(), any())

    clock.setInstant(clock.instant().plus(Duration.ofDays(30)))

    assertThat(create(testee, "c").created.size).isEqualTo(1)
  }

  @Test
  def createShouldRemoveTheOtherExpiredSubscriptionsWhenOneCannotBeRemoved(): Unit = {
    val clock = new UpdatableTickingClock(Instant.now())
    val repository = spy(new MemoryPushSubscriptionRepository(clock, typeStateFactory))
    val testee = performer(repository, clock)
    create(testee, "a")
    create(testee, "b")
    val notRemoved = SFlux.fromPublisher(repository.list(bob)).collectSeq().block().head
    doReturn(SMono.error[Void](new RuntimeException("mocked"))).when(repository).revoke(bob, notRemoved.id)

    clock.setInstant(clock.instant().plus(Duration.ofDays(30)))
    create(testee, "c")

    assertThat(SFlux.fromPublisher(repository.list(bob)).collectSeq().block().map(_.deviceClientId.value).toSet)
      .isEqualTo(Set(notRemoved.deviceClientId.value, "c"))
  }
}
