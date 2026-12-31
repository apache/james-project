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

package org.apache.james.jmap.mail

import eu.timepit.refined.types.string.NonEmptyString
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class SpecificHeaderRequestTest {
  private def isValid(property: String): Boolean =
    SpecificHeaderRequest.from(NonEmptyString.unsafeFrom(property))
      .fold(_ => false, _.validate.isRight)

  @ParameterizedTest
  @ValueSource(strings = Array(
    "header:From:asDate",
    "header:from:asDate",
    "header:From:asDate:all",
    "header:To:asMessageIds",
    "header:Cc:asURLs",
    "header:Date:asAddresses",
    "header:Date:asGroupedAddresses",
    "header:Message-Id:asDate",
    "header:Message-ID:asDate",
    "header:References:asAddresses",
    "header:From:asText",
    "header:Date:asText",
    "header:Subject:asDate",
    "header:Comments:asAddresses",
    "header:Keywords:asMessageIds",
    "header:Resent-From:asDate",
    "header:Resent-Date:asAddresses",
    "header:Resent-Message-ID:asText",
    "header:Received:asText",
    "header:Return-Path:asAddresses",
    "header:List-Help:asDate",
    "header:list-post:asText"))
  def validateShouldRejectForbiddenForms(property: String): Unit =
    assertThat(isValid(property)).isFalse

  @ParameterizedTest
  @ValueSource(strings = Array(
    "header:From",
    "header:From:asRaw",
    "header:From:asAddresses",
    "header:To:asGroupedAddresses:all",
    "header:Date:asDate",
    "header:Message-ID:asMessageIds",
    "header:Subject:asText",
    "header:Resent-Reply-To:asAddresses",
    "header:Resent-Date:asDate",
    "header:Resent-Message-ID:asMessageIds",
    "header:Received:asRaw",
    "header:List-Help:asURLs",
    "header:List-Id:asText",
    "header:List-Id:asURLs",
    "header:X-Custom:asDate"))
  def validateShouldAcceptAllowedForms(property: String): Unit =
    assertThat(isValid(property)).isTrue

  private def isValidForLegacyClients(property: String): Boolean =
    SpecificHeaderRequest.from(NonEmptyString.unsafeFrom(property))
      .fold(_ => false, _.validateForLegacyClients.isRight)

  @ParameterizedTest
  @ValueSource(strings = Array(
    "header:From:asDate",
    "header:From:asDate:all",
    "header:To:asMessageIds",
    "header:Cc:asURLs",
    "header:Date:asAddresses",
    "header:Date:asGroupedAddresses",
    "header:Message-Id:asDate",
    "header:References:asAddresses"))
  def validateForLegacyClientsShouldRejectTheFormsEmailSetAlwaysRejected(property: String): Unit =
    assertThat(isValidForLegacyClients(property)).isFalse

  @ParameterizedTest
  @ValueSource(strings = Array(
    "header:From:asAddresses",
    "header:from:asDate",
    "header:From:asText",
    "header:Date:asText",
    "header:Subject:asDate",
    "header:Resent-From:asDate",
    "header:Received:asText",
    "header:List-Help:asDate",
    "header:X-Custom:asDate"))
  def validateForLegacyClientsShouldAcceptTheOtherForms(property: String): Unit =
    assertThat(isValidForLegacyClients(property)).isTrue
}
