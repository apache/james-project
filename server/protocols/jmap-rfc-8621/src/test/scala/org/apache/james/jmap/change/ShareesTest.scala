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

package org.apache.james.jmap.change

import org.apache.james.core.Username
import org.apache.james.jmap.api.model.AccountId
import org.apache.james.mailbox.acl.UnionMailboxACLResolver
import org.apache.james.mailbox.model.MailboxACL
import org.apache.james.mailbox.model.MailboxACL.{EntryKey, Rfc4314Rights, Right}
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

import scala.jdk.CollectionConverters._
import scala.util.Random

class ShareesTest {
  private val owner: Username = Username.of("owner@james.org")
  private val keys: Seq[EntryKey] = Seq("alice@james.org", "bob@james.org", "Bob@james.org", "cedric@james.org", "owner@james.org",
      "$group", "$anyone", "anyone", "authenticated", "owner")
    .flatMap(name => Seq(name, "-" + name))
    .map(EntryKey.deserialize)

  @Test
  def fromShouldKeepTheUsersHoldingTheRight(): Unit = {
    val random: Random = new Random(42)
    val resolver: UnionMailboxACLResolver = new UnionMailboxACLResolver()

    (1 to 5000).foreach(_ => {
      val acl: MailboxACL = randomACL(random)
      val users: List[Username] = acl.getEntries.keySet.asScala
        .filter(key => !key.isNegative && key.getNameType == MailboxACL.NameType.user)
        .map(key => Username.of(key.getName))
        .toList
      def holding(right: Right): List[AccountId] = users
        .filter(resolver.resolveRights(_, acl, owner).contains(right))
        .map(AccountId.fromUsername)

      val sharees: Sharees = Sharees.from(acl, owner)

      assertThat(sharees.aclSharees.asJava).containsExactlyInAnyOrderElementsOf(users.map(AccountId.fromUsername).asJava)
      assertThat(sharees.mailboxSharees.asJava).containsExactlyInAnyOrderElementsOf(holding(Right.Lookup).asJava)
      assertThat(sharees.emailSharees).isEqualTo(holding(Right.Read).toSet.asJava)
    })
  }

  private def randomACL(random: Random): MailboxACL =
    new MailboxACL((1 to random.nextInt(8))
      .map(_ => keys(random.nextInt(keys.size)) -> new Rfc4314Rights(Right.values().filter(_ => random.nextBoolean()): _*))
      .toMap
      .asJava)
}
