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

import org.apache.james.core.{Domain, Username}
import org.apache.james.domainlist.api.DomainList
import org.apache.james.jmap.core.{AccountId, Id, SetError}
import org.apache.james.jmap.delegation.{DelegateCreationId, DelegateSetRequest}
import org.apache.james.mailbox.{DelegatedSendAs, MailboxSessionUtil}
import org.apache.james.user.api.{DelegationStore, UsersRepository, UsersRepositoryException}
import org.apache.james.user.memory.{MemoryDelegationStore, MemoryUsersRepository}
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.{mock, when}
import play.api.libs.json.Json
import reactor.core.publisher.Mono

class DelegateSetCreatePerformerTest {
  private val bob: Username = Username.of("bob@domain.tld")

  @Test
  def usersOfAnotherDomainShouldGetTheSameErrorWhetherTheyExistOrNot(): Unit = {
    val domainList = mock(classOf[DomainList])
    when(domainList.containsDomain(Domain.of("other.tld"))).thenReturn(true)
    val usersRepository = MemoryUsersRepository.withVirtualHosting(domainList)
    usersRepository.addUser(Username.of("existing@other.tld"), "secret")
    val testee = new DelegateSetCreatePerformer(new MemoryDelegationStore, usersRepository, mock(classOf[DelegatedSendAs]))

    assertThat(create(testee, "absent@other.tld")).isEqualTo(create(testee, "existing@other.tld"))
  }

  @Test
  def aFailureToReadTheUsersShouldOnlyFailTheCreation(): Unit = {
    val usersRepository = mock(classOf[UsersRepository])
    when(usersRepository.containsReactive(Username.of("alice@domain.tld"))).thenReturn(Mono.error(new UsersRepositoryException("failure")))
    val testee = new DelegateSetCreatePerformer(new MemoryDelegationStore, usersRepository, mock(classOf[DelegatedSendAs]))

    assertThat(create(testee, "alice@domain.tld").`type`).isEqualTo(SetError.serverFailValue)
  }

  @Test
  def aFailureToReadTheDelegationsShouldOnlyFailTheCreation(): Unit = {
    val delegationStore = mock(classOf[DelegationStore])
    when(delegationStore.authorizedUsers(bob)).thenReturn(Mono.error[Username](new UsersRepositoryException("failure")))
    val testee = new DelegateSetCreatePerformer(delegationStore, mock(classOf[UsersRepository]), mock(classOf[DelegatedSendAs]))

    assertThat(create(testee, "alice@domain.tld").`type`).isEqualTo(SetError.serverFailValue)
  }

  private def create(testee: DelegateSetCreatePerformer, username: String): SetError = {
    val id = DelegateCreationId(Id.validate("k").toOption.get)
    val request = DelegateSetRequest(AccountId(Id.validate("account").toOption.get), Some(Map(id -> Json.obj("username" -> username))), None, None)
    testee.create(request, MailboxSessionUtil.create(bob)).block().notCreated.get(id)
  }
}
