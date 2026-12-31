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

package org.apache.james.jmap.core

import com.google.common.collect.ImmutableList
import org.apache.commons.configuration2.PropertiesConfiguration
import org.apache.commons.configuration2.convert.DefaultListDelimiterHandler
import org.apache.james.jmap.pushsubscription.VapidTestFixture
import org.apache.james.rrt.api.RecipientValidator
import org.apache.james.rrt.api.RecipientValidator.RecipientRewriteTableCheck
import org.assertj.core.api.Assertions.{assertThat, assertThatThrownBy}
import org.assertj.core.api.ThrowableAssert
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.{CsvSource, ValueSource}

class JmapRfc8621ConfigurationTest {
  private def configurationWith(properties: (String, String)*): JmapRfc8621Configuration = {
    val underlying = new PropertiesConfiguration()
    // James reads jmap.properties with a comma list delimiter, see PropertiesProvider
    underlying.setListDelimiterHandler(new DefaultListDelimiterHandler(','))
    properties.foreach { case (key, value) => underlying.addProperty(key, value) }
    JmapRfc8621Configuration.from(underlying)
  }

  @Test
  def recipientValidationShouldBeDisabledByDefault(): Unit =
    assertThat(configurationWith().validateRecipientsOnSend).isFalse

  @Test
  def recipientValidationShouldBeEnabledWhenConfigured(): Unit =
    assertThat(configurationWith("send.validate.rcpt" -> "true").validateRecipientsOnSend).isTrue

  @Test
  def recipientValidationPolicyShouldDefaultToMappingExists(): Unit =
    assertThat(configurationWith("send.validate.rcpt" -> "true").recipientValidationPolicy)
      .isEqualTo(RecipientValidator.Policy.DEFAULT)

  @Test
  def recipientValidationPolicyShouldBeReadFromItsSubKeys(): Unit =
    assertThat(configurationWith(
      "send.validate.rcpt" -> "true",
      "send.validate.rcpt.enableRecipientRewriteTable" -> "false",
      "send.validate.rcpt.recipientRewriteTableCheck" -> "allMappingsValid").recipientValidationPolicy)
      .isEqualTo(new RecipientValidator.Policy(false, RecipientRewriteTableCheck.ALL_TARGETS_HAVE_LOCAL_MAILBOX))

  @Test
  def shouldThrowOnUnsupportedRecipientRewriteTableCheck(): Unit =
    assertThatThrownBy(() => configurationWith("send.validate.rcpt.recipientRewriteTableCheck" -> "invalid"))
      .hasMessageContaining("unsupported value 'invalid'")

  @Test
  def requestLimitsShouldHaveDefaultValues(): Unit = {
    assertThat(configurationWith().requestObjectMaxKeys).isEqualTo(1024)
    assertThat(configurationWith().requestMaxTokens).isEqualTo(250000)
  }

  @Test
  def maxKeysInObjectShouldNotBeLowerThanTheNumberOfObjectsOfACall(): Unit =
    assertThat(configurationWith("request.object.max.keys" -> "20").maxKeysInObject).isEqualTo(500)

  @Test
  def requestLimitsShouldBeReadWhenConfigured(): Unit = {
    val configuration = configurationWith("request.object.max.keys" -> "2048", "request.max.tokens" -> "1000000")

    assertThat(configuration.requestObjectMaxKeys).isEqualTo(2048)
    assertThat(configuration.requestMaxTokens).isEqualTo(1000000)
  }

  @ParameterizedTest
  @CsvSource(Array(
    "set.max.size,100,250000",
    "set.max.size,5000,2500000",
    "get.max.size,1000,500000",
    "get.max.size,9007199254740991,2147483647"))
  def defaultRequestMaxTokensShouldFollowTheNumberOfObjectsOfACall(property: String, value: String, expected: Int): Unit =
    assertThat(configurationWith(property -> value).requestMaxTokens).isEqualTo(expected)

  @ParameterizedTest
  @CsvSource(Array("request.object.max.keys,0", "request.object.max.keys,-1", "request.max.tokens,0", "request.max.tokens,-1"))
  def requestLimitsShouldBePositive(property: String, value: String): Unit =
    assertThatThrownBy(() => configurationWith(property -> value))
      .hasMessage(s"`$property` must be positive")

  @Test
  def maxRecipientsOnSendShouldBe1000ByDefault(): Unit =
    assertThat(configurationWith().maxRecipientsOnSend).isEqualTo(1000)

  @ParameterizedTest
  @CsvSource(Array("0", "50"))
  def maxRecipientsOnSendShouldBeReadWhenConfigured(value: String): Unit =
    assertThat(configurationWith("send.max.rcpt" -> value).maxRecipientsOnSend).isEqualTo(value.toInt)

  @Test
  def maxRecipientsOnSendShouldNotBeNegative(): Unit =
    assertThatThrownBy(() => configurationWith("send.max.rcpt" -> "-1"))
      .hasMessage("`send.max.rcpt` must be positive, or 0")

  @ParameterizedTest
  @CsvSource(Array("0", "50"))
  def maxAddressesInIdentityShouldBeReadWhenConfigured(value: String): Unit =
    assertThat(configurationWith("identity.max.addresses" -> value).maxAddressesInIdentity).isEqualTo(value.toInt)

  @Test
  def maxAddressesInIdentityShouldBe256ByDefault(): Unit =
    assertThat(configurationWith().maxAddressesInIdentity).isEqualTo(256)

  @Test
  def maxAddressesInIdentityShouldNotBeNegative(): Unit =
    assertThatThrownBy(() => configurationWith("identity.max.addresses" -> "-1"))
      .hasMessage("`identity.max.addresses` must be positive, or 0")

  @Test
  def forbiddenHeaderFormsShouldBeToleratedByDefault(): Unit =
    assertThat(configurationWith().tolerateForbiddenHeaderForms).isTrue

  @ParameterizedTest
  @ValueSource(booleans = Array(true, false))
  def tolerateForbiddenHeaderFormsShouldBeReadWhenConfigured(value: Boolean): Unit =
    assertThat(configurationWith("email.forbidden.header.forms.tolerated" -> value.toString).tolerateForbiddenHeaderForms).isEqualTo(value)

  @Test
  def vapidShouldBeAbsentByDefault(): Unit =
    assertThat(configurationWith().vapid.isDefined).isFalse

  @Test
  def vapidShouldBeReadWhenConfigured(): Unit = {
    val configuration = configurationWith(
      "webpush.vapid.public.key" -> VapidTestFixture.PUBLIC_KEY,
      "webpush.vapid.private.key" -> VapidTestFixture.PRIVATE_KEY,
      "webpush.vapid.subject" -> "mailto:postmaster@example.com")

    assertThat(configuration.vapid.map(_.applicationServerKey).orNull).isEqualTo(VapidTestFixture.PUBLIC_KEY)
    assertThat(configuration.webPushConfiguration.vapid.flatMap(_.subject).orNull).isEqualTo("mailto:postmaster@example.com")
  }

  @Test
  def shouldThrowWhenOnlyOneVapidKeyIsConfigured(): Unit =
    assertThatThrownBy(() => configurationWith("webpush.vapid.public.key" -> VapidTestFixture.PUBLIC_KEY)).asInstanceOf[ThrowableAssert[Throwable]]
      .isInstanceOf(classOf[IllegalArgumentException])
      .hasMessageContaining("both its public and its private key")

  @Test
  def extraValidationsShouldBeEmptyByDefault(): Unit =
    assertThat(configurationWith().extraEmailSubmissionValidations).isEmpty

  @Test
  def extraValidationsShouldBeReadAsAList(): Unit =
    assertThat(configurationWith("send.extra.validations" -> "com.a.First,com.b.Second").extraEmailSubmissionValidations)
      .isEqualTo(ImmutableList.of("com.a.First", "com.b.Second"))
}
