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
package org.apache.james.jmap.rfc8621.contract

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.util.UUID

import io.netty.handler.codec.http.HttpHeaderNames.ACCEPT
import io.restassured.RestAssured._
import io.restassured.http.ContentType.JSON
import net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson
import org.apache.http.HttpStatus.{SC_BAD_REQUEST, SC_OK}
import org.apache.james.GuiceJamesServer
import org.apache.james.core.Username
import org.apache.james.jmap.core.ResponseObject.SESSION_STATE
import org.apache.james.jmap.http.UserCredential
import org.apache.james.jmap.rfc8621.contract.EchoMethodContract._
import org.apache.james.jmap.rfc8621.contract.Fixture._
import org.apache.james.jmap.rfc8621.contract.tags.CategoryTags
import org.apache.james.utils.DataProbeImpl
import org.junit.jupiter.api.{BeforeEach, Tag, Test}
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

object EchoMethodContractContext {
  val currentUsername: java.util.concurrent.atomic.AtomicReference[Username] = new java.util.concurrent.atomic.AtomicReference[Username]()
}

object EchoMethodContract {
  private val REQUEST_OBJECT_WITH_UNSUPPORTED_METHOD: String =
    """{
      |  "using": [
      |    "urn:ietf:params:jmap:core"
      |  ],
      |  "methodCalls": [
      |    [
      |      "Core/echo",
      |      {
      |        "arg1": "arg1data",
      |        "arg2": "arg2data"
      |      },
      |      "c1"
      |    ],
      |    [
      |      "error",
      |      {
      |        "type": "unknownMethod"
      |      },
      |      "notsupport"
      |    ]
      |  ]
      |}""".stripMargin

  private val RESPONSE_OBJECT_WITH_UNSUPPORTED_METHOD: String =
    s"""{
      |  "sessionState": "${SESSION_STATE.value}",
      |  "methodResponses": [
      |    [
      |      "Core/echo",
      |      {
      |        "arg1": "arg1data",
      |        "arg2": "arg2data"
      |      },
      |      "c1"
      |    ],
      |    [
      |      "error",
      |      {
      |        "type": "unknownMethod"
      |      },
      |      "notsupport"
      |    ]
      |  ]
      |}""".stripMargin

  private def echoRequest(arguments: String, charset: Charset): Array[Byte] =
    s"""{"using":["urn:ietf:params:jmap:core"],"methodCalls":[["Core/echo",$arguments,"c1"]]}""".getBytes(charset)
}

trait EchoMethodContract {
  import EchoMethodContractContext.currentUsername

  def bobUsername: Username = currentUsername.get()

  @BeforeEach
  def setUp(server: GuiceJamesServer): Unit = {
    currentUsername.set(Username.fromLocalPartWithDomain(s"bob${UUID.randomUUID().toString.replace("-", "").take(8)}", DOMAIN))
    server.getProbe(classOf[DataProbeImpl])
      .fluent()
      .addDomain(DOMAIN.asString())
      .addUser(bobUsername.asString(), BOB_PASSWORD)

    requestSpecification = baseRequestSpecBuilder(server)
        .setAuth(authScheme(UserCredential(bobUsername, BOB_PASSWORD)))
      .build
  }

  @Test
  def echoShouldRejectNormalAndResultReferenceArgumentCollisions(): Unit = {
    val response = `given`()
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(
        """{
          |  "using":["urn:ietf:params:jmap:core"],
          |  "methodCalls":[
          |    ["Core/echo",{"ids":["x"]},"c0"],
          |    ["Core/echo",{"ids":["y"],"#ids":{"resultOf":"c0","name":"Core/echo","path":"/ids"}},"c1"],
          |    ["Core/echo",{"#ids":{"resultOf":"c0","name":"Core/echo","path":"/ids"}},"c2"]
          |  ]
          |}""".stripMargin)
      .when()
      .post()
      .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract()
      .asString()

    assertThatJson(response).isEqualTo(
      s"""{
         |  "sessionState":"${SESSION_STATE.value}",
         |  "methodResponses":[
         |    ["Core/echo",{"ids":["x"]},"c0"],
         |    ["error",{"type":"invalidArguments","description":"$${json-unit.ignore}"},"c1"],
         |    ["Core/echo",{"ids":["x"]},"c2"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  def requestHoldingTooManyKeysSharingAHashCodeShouldBeRejected(): Unit = {
    // "Aa" and "BB" share their hash code, hence so do their combinations
    val createdIds: String = (0 until 2000)
      .map(i => (0 until 11).map(bit => if ((i >> bit & 1) == 0) "Aa" else "BB").mkString("\"", "", "\":\"id\""))
      .mkString(",")

    val response: String = `given`()
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(s"""{"using":["urn:ietf:params:jmap:core"],"methodCalls":[["Core/echo",{},"c1"]],"createdIds":{$createdIds}}""")
    .when()
      .post()
    .`then`
      .statusCode(SC_BAD_REQUEST)
      .extract()
      .body()
      .asString()

    assertThatJson(response)
      .isEqualTo(
        """{
          |  "status": 400,
          |  "type": "urn:ietf:params:jmap:error:notRequest",
          |  "detail": "${json-unit.ignore}"
          |}""".stripMargin)
  }

  @Test
  def deeplyNestedArgumentsShouldBeRejectedWithoutFailingTheOtherCalls(): Unit = {
    val nested: String = "[" * 900 + "]" * 900

    val response: String = `given`()
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(
        s"""{
           |  "using":["urn:ietf:params:jmap:core"],
           |  "methodCalls":[
           |    ["Core/echo",{"nested":$nested},"c0"],
           |    ["Core/echo",{"ids":["x"]},"c1"]
           |  ]
           |}""".stripMargin)
    .when()
      .post()
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract()
      .asString()

    assertThatJson(response).isEqualTo(
      s"""{
         |  "sessionState":"${SESSION_STATE.value}",
         |  "methodResponses":[
         |    ["error",{"type":"invalidArguments","description":"The objects and arrays of the arguments are nested over more than 64 levels"},"c0"],
         |    ["Core/echo",{"ids":["x"]},"c1"]
         |  ]
         |}""".stripMargin)
  }

  @Test
  @Tag(CategoryTags.BASIC_FEATURE)
  def echoMethodShouldRespondOKWithRFC8621VersionAndSupportedMethod(): Unit = {

    val response: String = `given`()
        .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
        .body(ECHO_REQUEST_OBJECT)
      .when()
        .post()
      .`then`
        .statusCode(SC_OK)
        .contentType(JSON)
      .extract()
        .body()
        .asString()

    assertThatJson(response).isEqualTo(ECHO_RESPONSE_OBJECT)
  }

  @Test
  def apiShouldRejectBigRequests(): Unit = {
    val response: String = `given`()
        .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
        .body(BIG_ECHO_REQUEST_OBJECT)
      .when()
        .post()
      .`then`
        .statusCode(SC_BAD_REQUEST)
        .contentType(JSON)
      .extract()
        .body()
        .asString()

    assertThatJson(response).isEqualTo(
      """{
        |    "type": "urn:ietf:params:jmap:error:limit",
        |    "status": 400,
        |    "limit": "maxSizeRequest",
        |    "detail": "Request size is exceeded. Was 10000192 but maximum allowed is 10000000"
        |}""".stripMargin)
  }

  @Test
  def apiShouldAcceptNonAsciiCharactersEncodedInUTF8(): Unit = {
    val response: String = `given`()
        .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
        .contentType("application/json; charset=UTF-8")
        .body(echoRequest("""{"clé":"été"}""", UTF_8))
      .when()
        .post()
      .`then`
        .statusCode(SC_OK)
        .contentType(JSON)
      .extract()
        .body()
        .asString()

    assertThatJson(response)
      .inPath("methodResponses[0]")
      .isEqualTo("""["Core/echo",{"clé":"été"},"c1"]""")
  }

  @ParameterizedTest
  @ValueSource(strings = Array(
    """{"arg1":"été"}""",
    """{"clé":"arg1data"}"""))
  def apiShouldRejectRequestsThatAreNotValidUTF8(arguments: String): Unit = {
    val response: String = `given`()
        .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
        .contentType("application/json; charset=UTF-8")
        .body(echoRequest(arguments, ISO_8859_1))
      .when()
        .post()
      .`then`
        .statusCode(SC_BAD_REQUEST)
        .contentType(JSON)
      .extract()
        .body()
        .asString()

    assertThatJson(response).isEqualTo(
      """{
        |    "type": "urn:ietf:params:jmap:error:notJSON",
        |    "status": 400,
        |    "detail": "${json-unit.ignore}"
        |}""".stripMargin)
  }

  @Test
  def apiShouldRejectTooManyCalls(): Unit = {
    val response: String = `given`()
        .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
        .body(TOO_MANY_CALLS_ECHO_REQUEST_OBJECT)
      .when()
        .post()
      .`then`
        .statusCode(SC_BAD_REQUEST)
        .contentType(JSON)
      .extract()
        .body()
        .asString()

    assertThatJson(response).isEqualTo(
      """{
        |    "type": "urn:ietf:params:jmap:error:limit",
        |    "status": 400,
        |    "limit": "maxCallsInRequest",
        |    "detail": "Request call count limit is exceeded. Was 17 but maximum allowed is 16"
        |}""".stripMargin)
  }

  @Test
  def echoMethodShouldRespondWithRFC8621VersionAndUnsupportedMethod(): Unit = {
    val response: String = `given`()
        .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
        .body(REQUEST_OBJECT_WITH_UNSUPPORTED_METHOD)
      .when()
        .post()
      .`then`
        .statusCode(SC_OK)
        .contentType(JSON)
      .extract()
        .body()
        .asString()

    assertThatJson(response).isEqualTo(RESPONSE_OBJECT_WITH_UNSUPPORTED_METHOD)
  }

  @Test
  def echoMethodShouldReturnUnknownMethodWhenMissingCoreCapability(): Unit = {
    val response = `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(ECHO_REQUEST_OBJECT_WITHOUT_CORE_CAPABILITY)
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
         |      "description": "Missing capability(ies): urn:ietf:params:jmap:core"
         |    },
         |    "c1"]]
         |}""".stripMargin)
  }
}
