/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 *  http://www.apache.org/licenses/LICENSE-2.0                  *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 ****************************************************************/

package org.apache.james.jmap.rfc8621.contract

import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic

import com.google.common.hash.Hashing
import io.netty.handler.codec.http.HttpHeaderNames.ACCEPT
import io.restassured.RestAssured.{`given`, requestSpecification}
import io.restassured.http.ContentType.JSON
import net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson
import org.apache.http.HttpStatus.SC_OK
import org.apache.james.GuiceJamesServer
import org.apache.james.core.Username
import org.apache.james.jmap.core.ResponseObject.SESSION_STATE
import org.apache.james.jmap.core.UuidState.INSTANCE
import org.apache.james.jmap.http.UserCredential
import org.apache.james.jmap.rfc8621.contract.Fixture._
import org.apache.james.jmap.rfc8621.contract.tags.CategoryTags
import org.apache.james.utils.DataProbeImpl
import org.junit.jupiter.api.{BeforeEach, Tag, Test}

object VacationResponseSetMethodContract {
  case class TestContext(bobUsername: Username, bobAccountId: String)

  val currentContext: atomic.AtomicReference[TestContext] = new atomic.AtomicReference[TestContext]()
}

trait VacationResponseSetMethodContract {
  import VacationResponseSetMethodContract.{TestContext, currentContext}

  def bobUsername: Username = currentContext.get().bobUsername
  def bobAccountId: String = currentContext.get().bobAccountId

  private def accountId(username: Username): String =
    Hashing.sha256().hashString(username.asString(), StandardCharsets.UTF_8).toString

  @BeforeEach
  def setUp(server: GuiceJamesServer): Unit = {
    val uniqueSuffix = UUID.randomUUID().toString.replace("-", "").take(8)
    val bob = Username.fromLocalPartWithDomain(s"bob$uniqueSuffix", DOMAIN)
    currentContext.set(TestContext(
      bobUsername = bob,
      bobAccountId = accountId(bob)))

    server.getProbe(classOf[DataProbeImpl])
      .fluent
      .addDomain(DOMAIN.asString)
      .addUser(bob.asString, BOB_PASSWORD)

    requestSpecification = baseRequestSpecBuilder(server)
      .setAuth(authScheme(UserCredential(bob, BOB_PASSWORD)))
      .build
  }

  @Test
  def vacationResponseSetShouldFailWhenWrongAccountId(server: GuiceJamesServer): Unit = {
    val request =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "unknownAccountId",
         |      "update": {
         |        "singleton": {
         |          "isEnabled": true,
         |          "fromDate": "2014-10-30T14:12:00Z",
         |          "toDate": "2014-11-30T14:12:00Z",
         |          "subject": "I am in vacation",
         |          "textBody": "I'm currently enjoying life. Please disturb me later",
         |          "htmlBody": "I'm currently enjoying <b>life</b>. <br/>Please disturb me later"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}
         |""".stripMargin

    val response =  `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
        |  "sessionState": "${SESSION_STATE.value}",
        |  "methodResponses": [
        |    ["error", {
        |      "type": "accountNotFound"
        |    }, "c1"]
        |  ]
        |}""".stripMargin)
  }

  @Test
  def updateShouldBeForbiddenForADelegateeRestrictedToSendingOnBehalf(server: GuiceJamesServer): Unit = {
    val delegatee = Username.fromLocalPartWithDomain(s"david${UUID.randomUUID().toString.replace("-", "").take(8)}", DOMAIN)
    server.getProbe(classOf[DataProbeImpl]).addUser(delegatee.asString, delegatee.asString)
    val delegation = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(
        s"""{
           |  "using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
           |  "methodCalls": [["Delegate/set", {
           |    "accountId": "$bobAccountId",
           |    "create": {"d1": {"username": "${delegatee.asString}", "sendAs": false}}
           |  }, "c1"]]
           |}""".stripMargin)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .extract
      .body
      .asString
    assertThatJson(delegation).inPath("methodResponses[0][1].created.d1").isObject

    val response = `given`(baseRequestSpecBuilder(server)
        .setAuth(authScheme(UserCredential(delegatee, delegatee.asString)))
        .addHeader(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
        .build)
      .body(
        s"""{
           |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail", "urn:ietf:params:jmap:vacationresponse"],
           |  "methodCalls": [["VacationResponse/set", {
           |    "accountId": "$bobAccountId",
           |    "update": {"singleton": {"isEnabled": true, "subject": "Any", "textBody": "Written by the delegatee"}}
           |  }, "c1"]]
           |}""".stripMargin)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .extract
      .body
      .asString

    assertThatJson(response).inPath("methodResponses[0][1].notUpdated.singleton.type").isEqualTo("forbidden")
  }

  @Test
  @Tag(CategoryTags.BASIC_FEATURE)
  def updateShouldSucceed(): Unit = {
    val request =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "update": {
         |        "singleton": {
         |          "isEnabled": true,
         |          "fromDate": "2014-10-30T14:12:00Z",
         |          "toDate": "2014-11-30T14:12:00Z",
         |          "subject": "I am in vacation",
         |          "textBody": "I'm currently enjoying life. Please disturb me later",
         |          "htmlBody": "I'm currently enjoying <b>life</b>. <br/>Please disturb me later"
         |        }
         |      }
         |    }, "c1"],
         |    ["VacationResponse/get", {
         |      "accountId": "$bobAccountId",
         |      "ids": ["singleton"]
         |    }, "c2"]
         |  ]
         |}
         |""".stripMargin

    val response = `given`
        .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
        .body(request)
      .when
        .post
      .`then`
        .log().ifValidationFails()
        .statusCode(SC_OK)
        .contentType(JSON)
        .extract
        .body
        .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |"sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "newState": "${INSTANCE.value}",
         |      "updated": {
         |        "singleton": {}
         |      }
         |    }, "c1"],
         |    ["VacationResponse/get", {
         |      "accountId": "$bobAccountId",
         |      "state": "${INSTANCE.value}",
         |      "list": [
         |        {
         |          "id": "singleton",
         |          "isEnabled": true,
         |          "fromDate": "2014-10-30T14:12:00Z",
         |          "toDate": "2014-11-30T14:12:00Z",
         |          "subject": "I am in vacation",
         |          "textBody": "I'm currently enjoying life. Please disturb me later",
         |          "htmlBody": "I'm currently enjoying <b>life</b>. <br/>Please disturb me later"
         |        }
         |      ],
         |      "notFound": []
         |     }, "c2"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  def updateShouldNoopWhenEmptyPatchObject(): Unit = {
    val request1 =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "update": {
         |        "singleton": {
         |          "isEnabled": true,
         |          "fromDate": "2014-10-30T14:12:00Z",
         |          "toDate": "2014-11-30T14:12:00Z",
         |          "subject": "I am in vacation",
         |          "textBody": "I'm currently enjoying life. Please disturb me later",
         |          "htmlBody": "I'm currently enjoying <b>life</b>. <br/>Please disturb me later"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}
         |""".stripMargin

    `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request1)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)

    val request2 =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "update": {
         |        "singleton": {}
         |      }
         |    }, "c1"],
         |    ["VacationResponse/get", {
         |      "accountId": "$bobAccountId",
         |      "ids": ["singleton"]
         |    }, "c2"]
         |  ]
         |}
         |""".stripMargin

    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request2)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |"sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "newState": "${INSTANCE.value}",
         |      "updated": {
         |        "singleton": {}
         |      }
         |    }, "c1"],
         |    ["VacationResponse/get", {
         |      "accountId": "$bobAccountId",
         |      "state": "${INSTANCE.value}",
         |      "list": [
         |        {
         |          "id": "singleton",
         |          "isEnabled": true,
         |          "fromDate": "2014-10-30T14:12:00Z",
         |          "toDate": "2014-11-30T14:12:00Z",
         |          "subject": "I am in vacation",
         |          "textBody": "I'm currently enjoying life. Please disturb me later",
         |          "htmlBody": "I'm currently enjoying <b>life</b>. <br/>Please disturb me later"
         |        }
         |      ],
         |      "notFound": []
         |     }, "c2"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  def partialUpdateShouldSucceed(): Unit = {
    val request =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "update": {
         |        "singleton": {
         |          "htmlBody": "I'm currently enjoying <b>life</b>. <br/>Please disturb me later"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}
         |""".stripMargin

    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |"sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "newState": "${INSTANCE.value}",
         |      "updated": {
         |        "singleton": {}
         |      }
         |    }, "c1"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  def partialUpdateShouldNotAffectOtherFields(): Unit = {
    val request1 =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "update": {
         |        "singleton": {
         |          "isEnabled": true,
         |           "fromDate": "2014-10-30T14:12:00Z",
         |           "toDate": "2014-11-30T14:12:00Z",
         |           "subject": "I am in vacation",
         |           "textBody": "I'm currently enjoying life. Please disturb me later",
         |           "htmlBody": ""
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}
         |""".stripMargin

    `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request1)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)

    val request2 =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "update": {
         |        "singleton": {
         |          "htmlBody": "I'm currently enjoying <b>life</b>. <br/>Please disturb me later"
         |        }
         |      }
         |    }, "c1"],
         |    ["VacationResponse/get", {
         |      "accountId": "$bobAccountId",
         |      "ids": ["singleton"]
         |    }, "c2"]
         |  ]
         |}
         |""".stripMargin

    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request2)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |"sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "newState": "${INSTANCE.value}",
         |      "updated": {
         |        "singleton": {}
         |      }
         |    }, "c1"],
         |    ["VacationResponse/get", {
         |      "accountId": "$bobAccountId",
         |      "state": "${INSTANCE.value}",
         |      "list": [
         |        {
         |          "id": "singleton",
         |          "isEnabled": true,
         |          "fromDate": "2014-10-30T14:12:00Z",
         |          "toDate": "2014-11-30T14:12:00Z",
         |          "subject": "I am in vacation",
         |          "textBody": "I'm currently enjoying life. Please disturb me later",
         |          "htmlBody": "I'm currently enjoying <b>life</b>. <br/>Please disturb me later"
         |        }
         |      ],
         |      "notFound": []
         |    }, "c2"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  def updateShouldFailWhenInvalidKey(): Unit = {
    val request =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "update": {
         |        "invalid": {
         |          "htmlBody": "I'm currently enjoying <b>life</b>. <br/>Please disturb me later"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}
         |""".stripMargin

    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |  "sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "newState": "${INSTANCE.value}",
         |      "notUpdated": {
         |        "invalid": {
         |          "type": "invalidArguments",
         |          "description": "id invalid must be singleton"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  def updateShouldFailWhenIdIsPresent(): Unit = {
    val request =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "update": {
         |        "singleton": {
         |          "id": "singleton",
         |          "htmlBody": "I'm currently enjoying <b>life</b>. <br/>Please disturb me later"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}
         |""".stripMargin

    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |  "sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "newState": "${INSTANCE.value}",
         |      "notUpdated": {
         |        "singleton": {
         |          "type": "invalidArguments",
         |          "description": "id is server-set thus cannot be changed"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  def updateShouldFailWhenInvalidDate(): Unit = {
    val request =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "update": {
         |        "singleton": {
         |          "fromDate": "2014/12/30"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}
         |""".stripMargin

    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |  "sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "newState": "${INSTANCE.value}",
         |      "notUpdated": {
         |        "singleton": {
         |          "type": "invalidArguments",
         |          "description": "java.time.format.DateTimeParseException: Text '2014/12/30' could not be parsed at index 4"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  def updateShouldFailWhenFromDateIsMoreRecentThanToDate(): Unit = {
    val request =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "update": {
         |        "singleton": {
         |          "fromDate": "2014-11-30T14:12:00Z",
         |          "toDate": "2014-10-30T14:12:00Z"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}
         |""".stripMargin

    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |  "sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "newState": "${INSTANCE.value}",
         |      "notUpdated": {
         |        "singleton": {
         |          "type": "invalidArguments",
         |          "description": "fromDate must be older than toDate"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  def updateShouldNoopWhenEmptyMap(): Unit = {
    val request =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "update": {}
         |    },
         |    "c1"]
         |  ]
         |}
         |""".stripMargin

    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |  "sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "newState": "${INSTANCE.value}"
         |    }, "c1"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  def updateShouldFailWhenMultiplePatchObjects(): Unit = {
    val request =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "update": {
         |        "singleton": {
         |          "htmlBody": "I'm currently enjoying <b>life</b>. <br/>Please disturb me later"
         |        },
         |        "singleton2": {
         |          "htmlBody": "I'm currently enjoying <b>life</b>. <br/>Please disturb me later"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}
         |""".stripMargin

    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |  "sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "newState": "${INSTANCE.value}",
         |      "updated": {
         |        "singleton": {}
         |      },
         |      "notUpdated": {
         |        "singleton2": {
         |          "type": "invalidArguments",
         |         "description": "id singleton2 must be singleton"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  def createShouldFail(): Unit = {
    val request =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "create": {
         |        "singleton": {
         |          "htmlBody": "I'm currently enjoying <b>life</b>. <br/>Please disturb me later"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}
         |""".stripMargin

    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |  "sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "newState": "${INSTANCE.value}",
         |      "notCreated": {
         |        "singleton": {
         |          "type": "invalidArguments",
         |          "description": "'create' is not supported on singleton objects"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  def destroyShouldFail(): Unit = {
    val request =
      s"""
         |{
         |  "using": [ "urn:ietf:params:jmap:core",
         |    "urn:ietf:params:jmap:mail",
         |    "urn:ietf:params:jmap:vacationresponse" ],
         |  "methodCalls": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "destroy": ["singleton"]
         |    }, "c1"]
         |  ]
         |}
         |""".stripMargin

    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request)
    .when
      .post
    .`then`
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |  "sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [
         |    ["VacationResponse/set", {
         |      "accountId": "$bobAccountId",
         |      "newState": "${INSTANCE.value}",
         |      "notDestroyed": {
         |        "singleton": {
         |          "type": "invalidArguments",
         |          "description": "'destroy' is not supported on singleton objects"
         |        }
         |      }
         |    }, "c1"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  def vacationSetShouldReturnUnknownMethodWhenMissingOneCapability(): Unit = {
    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(s"""{
               |  "using": ["urn:ietf:params:jmap:core",
               |    "urn:ietf:params:jmap:mail"],
               |  "methodCalls": [[
               |     "VacationResponse/set",
               |     {
               |       "accountId": "$bobAccountId",
               |       "update": {
               |         "singleton": {}
               |       }
               |     },
               |     "c1"]]
               |}""".stripMargin)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |  "sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [[
         |    "error",
         |    {
         |      "type": "unknownMethod",
         |      "description": "Missing capability(ies): urn:ietf:params:jmap:vacationresponse"
         |    },
         |    "c1"]]
         |}""".stripMargin)
  }

  @Test
  def vacationSetShouldReturnUnknownMethodWhenMissingAllCapabilities(): Unit = {
    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(s"""{
               |  "using": [],
               |  "methodCalls": [[
               |     "VacationResponse/set",
               |     {
               |       "accountId": "$bobAccountId",
               |       "update": {
               |         "singleton": {}
               |       }
               |     },
               |     "c1"]]
               |}""".stripMargin)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response).isEqualTo(
      s"""{
         |  "sessionState": "${SESSION_STATE.value}",
         |  "methodResponses": [[
         |    "error",
         |    {
         |      "type": "unknownMethod",
         |      "description": "Missing capability(ies): urn:ietf:params:jmap:core, urn:ietf:params:jmap:vacationresponse"
         |    },
         |    "c1"]]
         |}""".stripMargin)
  }
}
