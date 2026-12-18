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

package org.apache.james.jmap.utils.quotas

import java.util.concurrent.ConcurrentLinkedQueue

import org.apache.james.core.Username
import org.apache.james.core.quota.{QuotaCountLimit, QuotaCountUsage, QuotaSizeLimit, QuotaSizeUsage}
import org.apache.james.jmap.core.CapabilityIdentifier
import org.apache.james.jmap.mail.{Mailbox, Quotas}
import org.apache.james.mailbox.model.{MailboxPath, Quota => ModelQuota, QuotaRoot => ModelQuotaRoot}
import org.apache.james.mailbox.quota.QuotaManager
import org.apache.james.mailbox.quota.QuotaManager.{Quotas => ModelQuotas}
import org.apache.james.mailbox.store.quota.DefaultUserQuotaRootResolver
import org.apache.james.mailbox.{MailboxSession, MailboxSessionUtil}
import org.reactivestreams.Publisher
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import reactor.core.publisher.{Mono, Sinks}
import reactor.core.scala.publisher.SFlux

import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters._

class QuotaLoaderWithPreloadedDefaultTest extends AnyWordSpec with Matchers {
  private val BOB: Username = Username.of("bob")
  private val ALICE: Username = Username.of("alice")
  private val ANDRE: Username = Username.of("andre")
  private val SESSION: MailboxSession = MailboxSessionUtil.create(BOB)

  // Uses as many messages as there are characters in the quota root, records the reads, and can hold them until released
  private class RecordingQuotaManager extends QuotaManager {
    private val recorded: ConcurrentLinkedQueue[String] = new ConcurrentLinkedQueue[String]()

    private val released: Sinks.Empty[Void] = Sinks.empty[Void]()
    @volatile private var gate: Mono[Void] = Mono.empty[Void]()

    def reads: Seq[String] = recorded.asScala.toSeq

    def hold(): Unit = gate = released.asMono()

    def release(): Unit = released.tryEmitEmpty().orThrow()

    override def getMessageQuota(quotaRoot: ModelQuotaRoot): ModelQuota[QuotaCountLimit, QuotaCountUsage] = quotas(quotaRoot).getMessageQuota

    override def getStorageQuota(quotaRoot: ModelQuotaRoot): ModelQuota[QuotaSizeLimit, QuotaSizeUsage] = quotas(quotaRoot).getStorageQuota

    override def getQuotas(quotaRoot: ModelQuotaRoot): ModelQuotas = quotas(quotaRoot)

    override def getQuotasReactive(quotaRoot: ModelQuotaRoot): Publisher[ModelQuotas] =
      gate.doOnSubscribe(_ => recorded.add(quotaRoot.getValue))
        .`then`(Mono.fromCallable(() => quotas(quotaRoot)))

    private def quotas(quotaRoot: ModelQuotaRoot): ModelQuotas = new ModelQuotas(
      ModelQuota.builder[QuotaCountLimit, QuotaCountUsage]()
        .used(QuotaCountUsage.count(quotaRoot.getValue.length))
        .computedLimit(QuotaCountLimit.unlimited())
        .build(),
      ModelQuota.builder[QuotaSizeLimit, QuotaSizeUsage]()
        .used(QuotaSizeUsage.size(0))
        .computedLimit(QuotaSizeLimit.unlimited())
        .build())
  }

  private def factory(quotaManager: QuotaManager): QuotaLoaderWithPreloadedDefaultFactory =
    new QuotaLoaderWithPreloadedDefaultFactory(new DefaultUserQuotaRootResolver(null, null), new QuotaReader(quotaManager))

  private def usedMessages(quotas: Quotas): Long = quotas.quotas.values.head.quota(Quotas.Message).used.value

  "QuotaLoaderWithPreloadedDefault" should {
    "read the quotas of each owner once" in {
      val quotaManager: RecordingQuotaManager = new RecordingQuotaManager
      val loader: QuotaLoader = factory(quotaManager).loadFor(SESSION).block()
      val paths: Seq[MailboxPath] = Seq(BOB, ALICE, ANDRE)
        .flatMap(owner => (1 to 20).map(i => MailboxPath.forUser(owner, s"shared$i")))

      quotaManager.hold()
      val pendingQuotas: Future[Seq[(Username, Long)]] = SFlux.fromIterable(paths)
        .flatMap(path => loader.getQuotas(path).map(quotas => path.getUser -> usedMessages(quotas)), maxConcurrency = 60)
        .collectSeq()
        .toFuture
      // All the mailboxes were asked for at this point, while no read completed
      quotaManager.release()

      val usedByOwner: Map[Username, Set[Long]] = Await.result(pendingQuotas, 10.seconds)
        .groupMap(_._1)(_._2)
        .view.mapValues(_.toSet).toMap

      usedByOwner shouldBe Map(
        BOB -> Set("#private&bob".length.toLong),
        ALICE -> Set("#private&alice".length.toLong),
        ANDRE -> Set("#private&andre".length.toLong))
      quotaManager.reads.sorted shouldBe Seq("#private&alice", "#private&andre", "#private&bob")
    }

    "read no quota when they are not returned" in {
      val quotaManager: RecordingQuotaManager = new RecordingQuotaManager

      factory(quotaManager).loadFor(SESSION, Mailbox.allProperties -- Mailbox.propertiesForCapabilities(CapabilityIdentifier.JAMES_QUOTA))
        .flatMap(_.getQuotas(MailboxPath.forUser(ALICE, "shared")))
        .block()
        .quotas shouldBe empty

      quotaManager.reads shouldBe empty
    }

    "read the quotas when they are returned" in {
      val quotaManager: RecordingQuotaManager = new RecordingQuotaManager

      factory(quotaManager).loadFor(SESSION, Mailbox.allProperties)
        .flatMap(_.getQuotas(MailboxPath.forUser(ALICE, "shared")))
        .block()
        .quotas should not be empty
    }
  }
}
