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

import java.net.URI
import java.security.KeyPair
import java.security.interfaces.ECPublicKey
import java.time.format.DateTimeFormatter
import java.time.{Instant, ZonedDateTime}
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer
import java.util.{Base64, UUID}

import com.google.common.collect.ImmutableSet
import com.google.crypto.tink.subtle.EllipticCurves.CurveType
import com.google.crypto.tink.subtle.{EllipticCurves, Random}
import com.google.inject.AbstractModule
import com.google.inject.multibindings.Multibinder
import io.netty.handler.codec.http.HttpHeaderNames.ACCEPT
import io.restassured.RestAssured.{`given`, requestSpecification}
import io.restassured.http.ContentType.JSON
import io.restassured.path.json.JsonPath
import jakarta.inject.Inject
import net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson
import net.javacrumbs.jsonunit.core.Option.IGNORING_ARRAY_ORDER
import org.apache.http.HttpStatus.SC_OK
import org.apache.james.GuiceJamesServer
import org.apache.james.core.Username
import org.apache.james.jmap.api.model.{DeviceClientId, PushSubscription, PushSubscriptionCreationRequest, PushSubscriptionId, PushSubscriptionServerURL, TypeName}
import org.apache.james.jmap.api.pushsubscription.PushSubscriptionRepository
import org.apache.james.jmap.change.{EmailDeliveryTypeName, EmailTypeName, MailboxTypeName}
import org.apache.james.jmap.core.ResponseObject.SESSION_STATE
import org.apache.james.jmap.core.UTCDate
import org.apache.james.jmap.http.UserCredential
import org.apache.james.jmap.rfc8621.contract.Fixture.{ACCEPT_RFC8621_VERSION_HEADER, BOB_PASSWORD, DOMAIN, authScheme, baseRequestSpecBuilder}
import org.apache.james.jmap.rfc8621.contract.PushSubscriptionSetMethodContract.{TIME_FORMATTER, TestContext}
import org.apache.james.jmap.rfc8621.contract.probe.TypeStateProbe
import org.apache.james.jmap.rfc8621.contract.tags.CategoryTags
import org.apache.james.utils.{DataProbeImpl, GuiceProbe, UpdatableTickingClock}
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.SoftAssertions
import org.awaitility.Awaitility
import org.junit.jupiter.api.{BeforeEach, Tag, Test}
import org.mockserver.integration.ClientAndServer
import org.mockserver.model.HttpRequest.request
import org.mockserver.model.HttpResponse.response
import org.mockserver.model.NottableString.string
import org.mockserver.model.{HttpRequest, HttpResponse}
import play.api.libs.json.Json
import reactor.core.scala.publisher.SMono

import scala.jdk.CollectionConverters._

object PushSubscriptionSetMethodContract {
  case class TestContext(bobUsername: Username)
  val currentContext: AtomicReference[TestContext] = new AtomicReference[TestContext]()

  val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssX")
}
class PushSubscriptionProbe @Inject()(pushSubscriptionRepository: PushSubscriptionRepository) extends GuiceProbe {
  def createPushSubscription(username: Username, url: PushSubscriptionServerURL, deviceId: DeviceClientId, types: Seq[TypeName]): PushSubscription =
    SMono(pushSubscriptionRepository.save(username, PushSubscriptionCreationRequest(
      deviceClientId = deviceId,
      url = url,
      types = Some(types))))
      .block()

  def retrievePushSubscription(username: Username, id: PushSubscriptionId): PushSubscription =
    SMono(pushSubscriptionRepository.get(username, ImmutableSet.of(id))).block()

  def validatePushSubscription(username: Username, id: PushSubscriptionId): Void =
    SMono(pushSubscriptionRepository.validateVerificationCode(username, id)).block()
}

class PushSubscriptionProbeModule extends AbstractModule {
  override def configure(): Unit = {
    Multibinder.newSetBinder(binder(), classOf[GuiceProbe])
      .addBinding()
      .to(classOf[PushSubscriptionProbe])
  }
}

trait PushSubscriptionSetMethodContract {
  def bobUsername: Username = PushSubscriptionSetMethodContract.currentContext.get().bobUsername

  private lazy val awaitAtMostTenSeconds = Awaitility.`with`
    .await.atMost(10, TimeUnit.SECONDS)

  @BeforeEach
  def setUp(server: GuiceJamesServer, pushServer: ClientAndServer, clock: UpdatableTickingClock): Unit = {
    val uniqueSuffix = UUID.randomUUID().toString.replace("-", "").take(8)
    val bob = Username.fromLocalPartWithDomain(s"bob$uniqueSuffix", DOMAIN)
    PushSubscriptionSetMethodContract.currentContext.set(TestContext(bobUsername = bob))
    clock.setInstant(Instant.now())

    server.getProbe(classOf[DataProbeImpl])
      .fluent()
      .addDomain(DOMAIN.asString())
      .addUser(bob.asString(), BOB_PASSWORD)

    requestSpecification = baseRequestSpecBuilder(server)
      .setAuth(authScheme(UserCredential(bob, BOB_PASSWORD)))
      .addHeader(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .build()

    pushServer
      .when(request
        .withPath("/subscribe")
        .withMethod("POST")
        .withHeader(string("Content-type"), string("application/json charset=utf-8")))
      .respond(response
        .withStatusCode(201))
  }

  private def getPushServerUrl(pushServer: ClientAndServer) : String =
    s"http://127.0.0.1:${pushServer.getLocalPort}/subscribe"

  @Test
  def createdIdsShouldIncludeSuccessfulPushSubscriptions(pushServer: ClientAndServer): Unit = {
    val request =
      s"""{
         |  "using": ["urn:ietf:params:jmap:core"],
         |  "createdIds": {"initial": "initial-server"},
         |  "methodCalls": [
         |    ["PushSubscription/set", {
         |      "create": {
         |        "subscription": {"deviceClientId": "created-ids-device", "url": ${Json.toJson(getPushServerUrl(pushServer))}},
         |        "failed": {"deviceClientId": "invalid", "url": "invalid"}
         |      }
         |    }, "subscribe"]
         |  ]
         |}""".stripMargin

    val response = `given`
      .body(request)
      .post().`then`()
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract()

    val subscribeArgumentsPath = "methodResponses.find { it[2] == 'subscribe' }[1]"
    val subscriptionId = response.path[String](s"$subscribeArgumentsPath.created.subscription.id")
    val subscriptionResult = response.path[java.util.Map[String, Object]](subscribeArgumentsPath)
    val createdIds = response.path[java.util.Map[String, String]]("createdIds")

    assertThatJson(subscriptionResult).isEqualTo(
      s"""{
         |  "created": {
         |    "subscription": {"id": ${Json.toJson(subscriptionId)}, "expires": "$${json-unit.any-string}"}
         |  },
         |  "notCreated": {
         |    "failed": {"type": "invalidArguments", "description": "'/url' property is not valid"}
         |  }
         |}""".stripMargin)
    assertThatJson(createdIds).isEqualTo(
      s"""{
         |  "initial": "initial-server",
         |  "subscription": ${Json.toJson(subscriptionId)}
         |}""".stripMargin)
  }

  @Test
  def setMethodShouldNotRequireAccountId(): Unit = {
    val request: String =
      """{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "create": {
        |                "4f29": {
        |                  "deviceClientId": "a889-ffea-910",
        |                  "url": "https://example.com/push/?device=X8980fc&client=12c6d086",
        |                  "types": ["Mailbox"]
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
  }

  @Test
  def setMethodShouldFailWhenMissingCapability(): Unit = {
    val request: String =
      """{
        |    "using": [],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "create": {
        |                "4f29": {
        |                  "deviceClientId": "a889-ffea-910",
        |                  "url": "https://example.com/push/?device=X8980fc&client=12c6d086",
        |                  "types": ["Mailbox"]
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "error",
           |            {
           |                "type": "unknownMethod",
           |                "description": "Missing capability(ies): urn:ietf:params:jmap:core"
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def updateShouldModifyTypes(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName))

    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "update": {
         |                "${pushSubscription.id.serialise}": {
         |                  "types": ["Mailbox", "Email"]
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "updated": {
           |                    "${pushSubscription.id.serialise}": {}
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)

    assertThat(probe.retrievePushSubscription(bobUsername, pushSubscription.id).types.asJava)
      .containsExactlyInAnyOrder(MailboxTypeName, EmailTypeName)
  }

  @Test
  def updateWithMissingTypesPropertyShouldNotUpdateTypes(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName))

    val validExpiresString = UTCDate(ZonedDateTime.now().plusDays(1)).asUTC.format(TIME_FORMATTER)
    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "update": {
         |                "${pushSubscription.id.serialise}": {
         |                 "expires": "$validExpiresString"
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "updated": {
           |                    "${pushSubscription.id.serialise}": {}
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)

    // Types are not updated
    assertThat(probe.retrievePushSubscription(bobUsername, pushSubscription.id).types.asJava)
      .containsOnly(MailboxTypeName)
  }

  @Test
  def updateShouldAcceptNullTypesAndUpdateToAllTypes(server: GuiceJamesServer): Unit = {
    val subscriptionProbe = server.getProbe(classOf[PushSubscriptionProbe])
    val typeStateProbe = server.getProbe(classOf[TypeStateProbe])
    val pushSubscription = subscriptionProbe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName))

    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "update": {
         |                "${pushSubscription.id.serialise}": {
         |                  "types": null
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "updated": {
           |                    "${pushSubscription.id.serialise}": {}
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)

    // All types are registered
    assertThat(subscriptionProbe.retrievePushSubscription(bobUsername, pushSubscription.id).types.asJava)
      .containsExactlyInAnyOrderElementsOf(typeStateProbe.typesNames())
  }

  @Test
  def updateShouldRejectUnknownTypes(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName))

    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "update": {
         |                "${pushSubscription.id.serialise}": {
         |                  "types": ["Mailbox", "Unknown"]
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notUpdated":{
           |                    "${pushSubscription.id.serialise}":{
           |                        "type":"invalidArguments",
           |                        "description":"Unknown typeName Unknown",
           |                        "properties":["types"]
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def updateShouldRejectBadTypes(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName))

    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "update": {
         |                "${pushSubscription.id.serialise}": {
         |                  "types": 36
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notUpdated":{
           |                    "${pushSubscription.id.serialise}":{
           |                        "type":"invalidArguments",
           |                        "description":"Expecting an array of JSON strings as an argument",
           |                        "properties":["types"]
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def updateShouldRejectBadType(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName))

    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "update": {
         |                "${pushSubscription.id.serialise}": {
         |                  "types": ["Email", 36]
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notUpdated":{
           |                    "${pushSubscription.id.serialise}":{
           |                        "type":"invalidArguments",
           |                        "description":"Expecting an array of JSON strings as an argument",
           |                        "properties":["types"]
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setCreateShouldAcceptNullTypesPropertyInCreationRequest(server: GuiceJamesServer, pushServer: ClientAndServer): Unit = {
    val subscriptionProbe = server.getProbe(classOf[PushSubscriptionProbe])
    val typeStateProbe = server.getProbe(classOf[TypeStateProbe])

    val request: String =
      s"""{
        |    "using": [
        |        "urn:ietf:params:jmap:core"
        |    ],
        |    "methodCalls": [
        |        [
        |            "PushSubscription/set",
        |            {
        |                "create": {
        |                    "4f29": {
        |                        "deviceClientId": "a889-ffea-910",
        |                        "url": "${getPushServerUrl(pushServer)}",
        |                        "expires": "${UTCDate(ZonedDateTime.now().plusDays(1)).asUTC.format(TIME_FORMATTER)}"
        |                    }
        |                }
        |            },
        |            "c1"
        |        ]
        |    ]
        |}""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "created": {
           |                    "4f29": {
           |                        "id": "$${json-unit.ignore}",
           |                        "expires": "$${json-unit.ignore}"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)

    // All types are registered
    val subscriptionId: PushSubscriptionId = PushSubscriptionId.parse(JsonPath.from(response)
      .getString("methodResponses[0][1].created.4f29.id")).toOption.get
    assertThat(subscriptionProbe.retrievePushSubscription(bobUsername, subscriptionId).types.asJava)
      .containsExactlyInAnyOrderElementsOf(typeStateProbe.typesNames())
  }

  @Test
  def setMethodShouldNotCreatedWhenTypesPropertyIsEmpty(): Unit = {
    val request: String =
      """{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "create": {
        |                "4f29": {
        |                  "deviceClientId": "a889-ffea-910",
        |                  "url": "https://example.com/push/?device=X8980fc&client=12c6d086",
        |                  "types": []
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notCreated": {
           |                    "4f29": {
           |                        "type": "invalidArguments",
           |                        "description": "types must not be empty"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def getShouldReturnEmptyWhenNone(): Unit = {
    val request: String =
      """{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [ [ "PushSubscription/get", { }, "c1" ] ]
        |}""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/get",
           |            {
           |                "list": []
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def getShouldReturnAllRecords(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription1 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName))
    val pushSubscription2 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d087"),
        types = Seq(EmailTypeName))

    val request: String =
      """{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [ [ "PushSubscription/get", { }, "c1" ] ]
        |}""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .withOptions(IGNORING_ARRAY_ORDER)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/get",
           |            {
           |                "list": [
           |                    {
           |                        "verificationCode": null,
           |                        "id": "${pushSubscription1.id.serialise}",
           |                        "deviceClientId": "12c6d086",
           |                        "expires": "${UTCDate(pushSubscription1.expires.value).asUTC.format(TIME_FORMATTER)}",
           |                        "types": ["Mailbox"]
           |                    },
           |                    {
           |                        "verificationCode": null,
           |                        "id": "${pushSubscription2.id.serialise}",
           |                        "deviceClientId": "12c6d087",
           |                        "expires": "${UTCDate(pushSubscription2.expires.value).asUTC.format(TIME_FORMATTER)}",
           |                        "types": ["Email"]
           |                    }
           |                ]
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def getShouldReturnValidatedVerificationCode(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription1 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName))
    probe.validatePushSubscription(bobUsername, pushSubscription1.id)

    val request: String =
      """{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [ [ "PushSubscription/get", { }, "c1" ] ]
        |}""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/get",
           |            {
           |                "list": [
           |                    {
           |                        "id": "${pushSubscription1.id.serialise}",
           |                        "deviceClientId": "12c6d086",
           |                        "expires": "${UTCDate(pushSubscription1.expires.value).asUTC.format(TIME_FORMATTER)}",
           |                        "verificationCode": "${pushSubscription1.verificationCode.value}",
           |                        "types": ["Mailbox"]
           |                    }
           |                ]
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def getShouldNotReturnExpiredSubscriptionAndTriggerTheDeletion(server: GuiceJamesServer, clock: UpdatableTickingClock): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription1 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName))
    probe.validatePushSubscription(bobUsername, pushSubscription1.id)

    clock.setInstant(ZonedDateTime.now().plusDays(100).toInstant)

    assertThatJson(`given`
      .body("""{
              |    "using": ["urn:ietf:params:jmap:core"],
              |    "methodCalls": [ [ "PushSubscription/get", { }, "c1" ] ]
              |}""".stripMargin)
      .when
        .post
      .`then`
        .statusCode(SC_OK)
        .contentType(JSON)
        .extract
        .body
        .asString)
        .isEqualTo(
          s"""{
             |    "sessionState": "${SESSION_STATE.value}",
             |    "methodResponses": [
             |        [
             |            "PushSubscription/get",
             |            {
             |                "list": []
             |            },
             |            "c1"
             |        ]
             |    ]
             |}""".stripMargin)

    assertThat(probe.retrievePushSubscription(bobUsername, pushSubscription1.id))
      .isNull()
  }

  @Test
  def getByIdShouldReturnRecords(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription1 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName))
    val pushSubscription2 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL),
        deviceId = DeviceClientId("12c6d087"),
        types = Seq(EmailTypeName))
    val pushSubscription3 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL),
        deviceId = DeviceClientId("12c6d088"),
        types = Seq(EmailTypeName))

    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [ [ "PushSubscription/get", {
         |       "ids": ["${pushSubscription1.id.serialise}", "${pushSubscription2.id.serialise}"]
         |     }, "c1" ] ]
         |}""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .withOptions(IGNORING_ARRAY_ORDER)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/get",
           |            {
           |                "list": [
           |                    {
           |                        "verificationCode": null,
           |                        "id": "${pushSubscription1.id.serialise}",
           |                        "deviceClientId": "12c6d086",
           |                        "expires": "${UTCDate(pushSubscription1.expires.value).asUTC.format(TIME_FORMATTER)}",
           |                        "types": ["Mailbox"]
           |                    },
           |                    {
           |                        "verificationCode": null,
           |                        "id": "${pushSubscription2.id.serialise}",
           |                        "deviceClientId": "12c6d087",
           |                        "expires": "${UTCDate(pushSubscription2.expires.value).asUTC.format(TIME_FORMATTER)}",
           |                        "types": ["Email"]
           |                    }
           |                ]
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def getByIdShouldReturnEmptyWhenEmpty(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription1 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName))

    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [ [ "PushSubscription/get", {
         |       "ids": []
         |     }, "c1" ] ]
         |}""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/get",
           |            {
           |                "list": []
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def getByIdShouldReturnNotFound(): Unit = {
    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [ [ "PushSubscription/get", {
         |       "ids": ["notFound"]
         |     }, "c1" ] ]
         |}""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/get",
           |            {
           |                "notFound": ["notFound"],
           |                "list": []
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def getShouldFilterProperties(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription1 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName))
    val pushSubscription2 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d087"),
        types = Seq(EmailTypeName))

    val request: String =
      """{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [ [ "PushSubscription/get", { "properties": ["types", "verificationCode"] }, "c1" ] ]
        |}""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .withOptions(IGNORING_ARRAY_ORDER)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/get",
           |            {
           |                "list": [
           |                    {
           |                        "id": "${pushSubscription1.id.serialise}",
           |                        "verificationCode": null, "types": ["Mailbox"]
           |                    },
           |                    {
           |                        "id": "${pushSubscription2.id.serialise}",
           |                        "verificationCode": null, "types": ["Email"]
           |                    }
           |                ]
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }


  @Test
  def setMethodShouldNotCreatedWhenInvalidURLProperty(): Unit = {
    val request: String =
      """{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "create": {
        |                "4f29": {
        |                  "deviceClientId": "a889-ffea-910",
        |                  "url": "invalid",
        |                  "types": ["Mailbox"]
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notCreated": {
           |                    "4f29": {
           |                        "type": "invalidArguments",
           |                        "description": "'/url' property is not valid"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setMethodShouldNotCreatedWhenCreationRequestHasVerificationCodeProperty(): Unit = {
    val request: String =
      """{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "create": {
        |                "4f29": {
        |                  "deviceClientId": "a889-ffea-910",
        |                  "url": "https://example.com/push/?device=X8980fc&client=12c6d086",
        |                  "types": ["Mailbox"],
        |                  "verificationCode": "abc"
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notCreated": {
           |                    "4f29": {
           |                        "type": "invalidArguments",
           |                        "description": "Some server-set properties were specified",
           |                        "properties": [
           |                            "verificationCode"
           |                        ]
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setMethodShouldNotCreatedWhenCreationRequestHasIdProperty(): Unit = {
    val request: String =
      """{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "create": {
        |                "4f29": {
        |                  "deviceClientId": "a889-ffea-910",
        |                  "url": "https://example.com/push/?device=X8980fc&client=12c6d086",
        |                  "types": ["Mailbox"],
        |                  "id": "abc"
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notCreated": {
           |                    "4f29": {
           |                        "type": "invalidArguments",
           |                        "description": "Some server-set properties were specified",
           |                        "properties": [
           |                            "id"
           |                        ]
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setMethodShouldNotCreatedWhenInValidExpiresProperty(): Unit = {
    val invalidExpire: String = UTCDate(ZonedDateTime.now().minusDays(1)).asUTC.format(TIME_FORMATTER)
    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "create": {
         |                "4f29": {
         |                  "deviceClientId": "a889-ffea-910",
         |                  "url": "https://example.com/push/?device=X8980fc&client=12c6d086",
         |                  "expires": "$invalidExpire",
         |                  "types": ["Mailbox"]
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notCreated": {
           |                    "4f29": {
           |                        "type": "invalidArguments",
           |                        "description": "`$invalidExpire` expires must be greater than now",
           |                        "properties": ["expires"]
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setMethodShouldNotCreatedWhenInValidTypesProperty(): Unit = {
    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "create": {
         |                "4f29": {
         |                  "deviceClientId": "a889-ffea-910",
         |                  "url": "https://example.com/push/?device=X8980fc&client=12c6d086",
         |                  "types": ["invalid"]
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notCreated": {
           |                    "4f29": {
           |                        "type": "invalidArguments",
           |                        "description": "'/types(0)' property is not valid: Unknown typeName invalid"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setMethodShouldNotCreatedWhenDeviceClientIdExists(pushServer: ClientAndServer): Unit = {
    val request: String =
      s"""{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "create": {
        |                "4f29": {
        |                  "deviceClientId": "a889-ffea-910",
        |                  "url": "${getPushServerUrl(pushServer)}",
        |                  "types": ["Mailbox"]
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notCreated": {
           |                    "4f29": {
           |                        "type": "invalidArguments",
           |                        "description": "`a889-ffea-910` deviceClientId must be unique"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setMethodShouldAcceptValidExpiresProperty(pushServer: ClientAndServer): Unit = {
    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "create": {
         |                "4f29": {
         |                  "deviceClientId": "a889-ffea-910",
         |                  "url": "${getPushServerUrl(pushServer)}",
         |                  "expires": "${UTCDate(ZonedDateTime.now().plusDays(1)).asUTC.format(TIME_FORMATTER)}",
         |                  "types": ["Mailbox"]
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "created": {
           |                    "4f29": {
           |                        "id": "$${json-unit.ignore}",
           |                        "expires": "$${json-unit.ignore}"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setMethodShouldCreatedWhenValidRequest(pushServer: ClientAndServer): Unit = {
    val request: String =
      s"""{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "create": {
        |                "4f29": {
        |                  "deviceClientId": "a889-ffea-910",
        |                  "url": "${getPushServerUrl(pushServer)}",
        |                  "types": ["Mailbox"]
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "created": {
           |                    "4f29": {
           |                        "id": "$${json-unit.ignore}",
           |                        "expires": "$${json-unit.ignore}"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setMethodShouldCreatedSeveralValidCreationRequest(pushServer: ClientAndServer): Unit = {
    val request: String =
      s"""{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "create": {
        |                "4f28": {
        |                  "deviceClientId": "a889-ffea-910",
        |                  "url": "${getPushServerUrl(pushServer)}",
        |                  "types": ["Mailbox"]
        |                },
        |                "4f29": {
        |                  "deviceClientId": "a889-ffea-912",
        |                  "url": "${getPushServerUrl(pushServer)}",
        |                  "types": ["Email"]
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "created": {
           |                    "4f28": {
           |                        "id": "$${json-unit.ignore}",
           |                        "expires": "$${json-unit.ignore}"
           |                    },
           |                    "4f29": {
           |                        "id": "$${json-unit.ignore}",
           |                        "expires": "$${json-unit.ignore}"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setMethodShouldSuccessWhenMixCase(pushServer: ClientAndServer): Unit = {
    val request: String =
      s"""{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "create": {
        |                "4f28": {
        |                  "deviceClientId": "a889-ffea-910",
        |                  "url": "${getPushServerUrl(pushServer)}",
        |                  "types": ["Mailbox"]
        |                },
        |                "4f29": {
        |                  "deviceClientId": "a889-ffea-912",
        |                  "url": "${getPushServerUrl(pushServer)}",
        |                  "types": ["invalid"]
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "created": {
           |                    "4f28": {
           |                        "id": "$${json-unit.ignore}",
           |                        "expires": "$${json-unit.ignore}"
           |                    }
           |                },
           |                "notCreated": {
           |                    "4f29": {
           |                        "type": "invalidArguments",
           |                        "description": "'/types(0)' property is not valid: Unknown typeName invalid"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def updateShouldValidateVerificationCode(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))

    val request: String =
      s"""{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "update": {
        |                "${pushSubscription.id.serialise}": {
        |                  "verificationCode": "${pushSubscription.verificationCode.value}"
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "updated": {
           |                    "${pushSubscription.id.serialise}": {}
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)

    assertThat(probe.retrievePushSubscription(bobUsername, pushSubscription.id).validated).isTrue
  }

  @Test
  def setMethodShouldRejectInvalidKey(): Unit = {
    val request: String =
      """{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "create": {
        |                "4f29": {
        |                  "deviceClientId": "a889-ffea-910",
        |                  "url": "https://example.com/push/?device=X8980fc&client=12c6d086",
        |                  "types": ["Mailbox"],
        |                  "keys": {
        |                    "p256dh": "QmFkIGtleQo",
        |                    "auth": "YXV0aCBzZWNyZXQK"
        |                  }
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notCreated": {
           |                    "4f29": {
           |                        "type": "invalidArguments",
           |                        "description": "java.security.spec.InvalidKeySpecException: java.security.InvalidKeyException: Unable to decode key"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setMethodShouldAcceptValidKey(pushServer: ClientAndServer): Unit = {
    val request: String =
      s"""{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "create": {
        |                "4f29": {
        |                  "deviceClientId": "a889-ffea-910",
        |                  "url": "${getPushServerUrl(pushServer)}",
        |                  "types": ["Mailbox"],
        |                  "keys": {
        |                    "p256dh": "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE5ozzvKUAB7GIfJ44eG-sxEcjT1O2jtk9QVD-MzFOH988CAPlSdkitm16NsMxUWksq6qGwu-r6zT7GCM9oGPXtQ==",
        |                    "auth": "Z7B0LmM6iTZD85EWtNRwIg=="
        |                  }
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "created": {
           |                    "4f29": {
           |                        "id": "$${json-unit.ignore}",
           |                        "expires": "$${json-unit.ignore}"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def updateMixed(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription1 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d081"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))
    val pushSubscription2 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d082"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))
    val pushSubscription3 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d083"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))
    val pushSubscription4 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d084"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))

    val request: String =
      s"""{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "update": {
        |                "${pushSubscription1.id.serialise}": {
        |                  "verificationCode": "${pushSubscription1.verificationCode.value}"
        |                },
        |                "${pushSubscription2.id.serialise}": {
        |                  "verificationCode": "wrong"
        |                },
        |                "${pushSubscription3.id.serialise}": {
        |                  "verificationCode": "${pushSubscription3.verificationCode.value}"
        |                },
        |                "${pushSubscription4.id.serialise}": {
        |                  "verificationCode": "wrongAgain"
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "updated": {
           |                    "${pushSubscription1.id.serialise}": {},
           |                    "${pushSubscription3.id.serialise}": {}
           |                },
           |                "notUpdated": {
           |                    "${pushSubscription2.id.serialise}": {
           |                        "type": "invalidProperties",
           |                        "description": "Wrong verification code",
           |                        "properties": [
           |                            "verificationCode"
           |                        ]
           |                    },
           |                    "${pushSubscription4.id.serialise}": {
           |                        "type": "invalidProperties",
           |                        "description": "Wrong verification code",
           |                        "properties": [
           |                            "verificationCode"
           |                        ]
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)

    SoftAssertions.assertSoftly(softly => {
      softly.assertThat(probe.retrievePushSubscription(bobUsername, pushSubscription1.id).validated).isTrue
      softly.assertThat(probe.retrievePushSubscription(bobUsername, pushSubscription2.id).validated).isFalse
      softly.assertThat(probe.retrievePushSubscription(bobUsername, pushSubscription3.id).validated).isTrue
      softly.assertThat(probe.retrievePushSubscription(bobUsername, pushSubscription4.id).validated).isFalse
    })
  }

  @Test
  def updateShouldNotValidateVerificationCodeWhenWrong(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))

    val request: String =
      s"""{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "update": {
        |                "${pushSubscription.id.serialise}": {
        |                  "verificationCode": "wrong"
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notUpdated": {
           |                    "${pushSubscription.id.serialise}": {
           |                        "type": "invalidProperties",
           |                        "description": "Wrong verification code",
           |                        "properties": [
           |                            "verificationCode"
           |                        ]
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)

    assertThat(probe.retrievePushSubscription(bobUsername, pushSubscription.id).validated).isFalse
  }

  @Test
  def updateValidExpiresShouldSucceed(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))

    val validExpiresString = UTCDate(ZonedDateTime.now().plusDays(1)).asUTC.format(TIME_FORMATTER)
    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "update": {
         |                "${pushSubscription.id.serialise}": {
         |                 "expires": "$validExpiresString"
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "updated": {
           |                    "${pushSubscription.id.serialise}": {}
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)

    assertThat(probe.retrievePushSubscription(bobUsername, pushSubscription.id)
      .expires.value.format(TIME_FORMATTER))
      .isEqualTo(validExpiresString)
  }

  @Test
  def updateInvalidExpiresStringShouldFail(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))

    val invalidExpiresString = "whatever"
    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "update": {
         |                "${pushSubscription.id.serialise}": {
         |                 "expires": "$invalidExpiresString"
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |	"sessionState": "${SESSION_STATE.value}",
           |	"methodResponses": [
           |		[
           |			"PushSubscription/set",
           |			{
           |				"notUpdated": {
           |					"${pushSubscription.id.serialise}": {
           |						"type": "invalidArguments",
           |						"description": "This string can not be parsed to UTCDate",
           |						"properties": ["expires"]
           |					}
           |				}
           |			},
           |			"c1"
           |		]
           |	]
           |}""".stripMargin)
  }

  @Test
  def updateWithBiggerExpiresThanServerLimitShouldSetToServerLimitAndExplicitlyReturned(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))

    val biggerExpiresString = UTCDate(ZonedDateTime.now().plusDays(10)).asUTC.format(TIME_FORMATTER)
    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "update": {
         |                "${pushSubscription.id.serialise}": {
         |                 "expires": "$biggerExpiresString"
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    val fixedExpires = probe.retrievePushSubscription(bobUsername, pushSubscription.id)
      .expires.value.format(TIME_FORMATTER)

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "updated": {
           |                    "${pushSubscription.id.serialise}": {
           |                        "expires": "$fixedExpires"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def updateOutdatedExpiresShouldFail(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))

    val invalidExpiresString = UTCDate(ZonedDateTime.now().minusDays(1)).asUTC.format(TIME_FORMATTER)
    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "update": {
         |                "${pushSubscription.id.serialise}": {
         |                 "expires": "$invalidExpiresString"
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |	"sessionState": "${SESSION_STATE.value}",
           |	"methodResponses": [
           |		[
           |			"PushSubscription/set",
           |			{
           |				"notUpdated": {
           |					"${pushSubscription.id.serialise}": {
           |						"type": "invalidArguments",
           |						"description": "`$invalidExpiresString` expires must be greater than now",
           |						"properties": ["expires"]
           |					}
           |				}
           |			},
           |			"c1"
           |		]
           |	]
           |}""".stripMargin)
  }

  @Test
  def updateShouldFailWhenUnknownProperty(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL()),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))

    val request: String =
      s"""{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "update": {
        |                "${pushSubscription.id.serialise}": {
        |                  "unknown": "whatever"
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notUpdated": {
           |                    "${pushSubscription.id.serialise}": {
           |                        "description":"unknown property do not exist thus cannot be updated",
           |                        "properties":["unknown"],
           |                        "type":"invalidArguments"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)

    assertThat(probe.retrievePushSubscription(bobUsername, pushSubscription.id).validated).isFalse
  }

  @Test
  def updateShouldFailWhenInvalidId(): Unit = {
    val request: String =
      s"""{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "update": {
        |                "bad": {
        |                  "verificationCode": "anyValue"
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notUpdated": {
           |                    "bad": {
           |                        "type": "invalidArguments",
           |                        "description": "Invalid UUID string: bad"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def updateShouldFailWhenNotFound(): Unit = {
    val id = UUID.randomUUID().toString
    val request: String =
      s"""{
        |    "using": ["urn:ietf:params:jmap:core"],
        |    "methodCalls": [
        |      [
        |        "PushSubscription/set",
        |        {
        |            "update": {
        |                "$id": {
        |                  "verificationCode": "anyValue"
        |                }
        |              }
        |        },
        |        "c1"
        |      ]
        |    ]
        |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notUpdated": {
           |                    "$id": {
           |                        "type": "notFound",
           |                        "description": null
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setMethodCreateShouldCallVerificationToPushServer(pushServer: ClientAndServer): Unit = {
    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "create": {
         |                "4f29": {
         |                  "deviceClientId": "a889-ffea-910",
         |                  "url": "${getPushServerUrl(pushServer)}",
         |                  "types": ["Mailbox"]
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val pushSubscriptionId: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .extract()
      .jsonPath()
      .get("methodResponses[0][1].created.4f29.id")

    awaitAtMostTenSeconds.untilAsserted { () =>
      val bodyAssert: Consumer[HttpRequest] = request => assertThatJson(request.getBodyAsString)
        .isEqualTo(
          s"""{
             |    "@type": "PushVerification",
             |    "pushSubscriptionId": "$pushSubscriptionId",
             |    "verificationCode": "$${json-unit.any-string}"
             |}""".stripMargin)

      assertThat(pushServer.retrieveRecordedRequests(HttpRequest.request().withPath("/subscribe")).toSeq.asJava)
        .anySatisfy(bodyAssert)
    }
  }

  @Test
  def setMethodCreateShouldNotCreatedWhenCallVerificationToPushServerHasError(pushServer: ClientAndServer): Unit = {
    pushServer
      .when(HttpRequest.request
        .withPath("/invalid")
        .withMethod("POST"))
      .respond(HttpResponse.response
        .withStatusCode(500))

    val pushServerUrl = s"http://127.0.0.1:${pushServer.getLocalPort}/invalid"
    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "create": {
         |                "4f29": {
         |                  "deviceClientId": "a889-ffea-910",
         |                  "url": "$pushServerUrl",
         |                  "types": ["Mailbox"]
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notCreated": {
           |                    "4f29": {
           |                        "type": "serverFail",
           |                        "description": "Error when call to Push Server: code 500. "
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setMethodCreateShouldNotSaveSubscriptionEntryWhenCallVerificationToPushServerHasError(pushServer: ClientAndServer): Unit = {
    pushServer
      .when(HttpRequest.request
        .withPath("/invalid")
        .withMethod("POST"))
      .respond(HttpResponse.response
        .withStatusCode(500))

    val deviceId: String = "a889-ffea-910"
    val invalidPushServerUrl: String = s"http://127.0.0.1:${pushServer.getLocalPort}/invalid"

    `given`
      .body(
        s"""{
           |    "using": ["urn:ietf:params:jmap:core"],
           |    "methodCalls": [
           |      [
           |        "PushSubscription/set",
           |        {
           |            "create": {
           |                "4f29": {
           |                  "deviceClientId": "$deviceId",
           |                  "url": "$invalidPushServerUrl",
           |                  "types": ["Mailbox"]
           |                }
           |              }
           |        },
           |        "c1"
           |      ]
           |    ]
           |  }""".stripMargin)
    .when
      .post
    .`then`
      .statusCode(SC_OK)

    val response: String = `given`
      .body(
        s"""{
           |    "using": ["urn:ietf:params:jmap:core"],
           |    "methodCalls": [
           |      [
           |        "PushSubscription/set",
           |        {
           |            "create": {
           |                "4f29": {
           |                  "deviceClientId": "$deviceId",
           |                  "url": "${getPushServerUrl(pushServer)}",
           |                  "types": ["Mailbox"]
           |                }
           |              }
           |        },
           |        "c1"
           |      ]
           |    ]
           |  }""".stripMargin)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "created": {
           |                    "4f29": {
           |                        "id": "$${json-unit.ignore}",
           |                        "expires": "$${json-unit.ignore}"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def setMethodShouldAcceptValidKeys(pushServer: ClientAndServer) : Unit = {
    val uaKeyPair: KeyPair = EllipticCurves.generateKeyPair(CurveType.NIST_P256)
    val uaPublicKey: ECPublicKey = uaKeyPair.getPublic.asInstanceOf[ECPublicKey]
    val authSecret: Array[Byte] = Random.randBytes(16)

    val p256dh: String = Base64.getUrlEncoder.encodeToString(uaPublicKey.getEncoded)
    val auth: String = Base64.getUrlEncoder.encodeToString(authSecret)

    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "create": {
         |                "4f29": {
         |                  "deviceClientId": "a889-ffea-910",
         |                  "url": "${getPushServerUrl(pushServer)}",
         |                  "types": ["Mailbox"],
         |                  "keys": {
         |                    "p256dh": "$p256dh",
         |                    "auth": "$auth"
         |                  }
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "created": {
           |                    "4f29": {
           |                        "id": "$${json-unit.ignore}",
           |                        "expires": "$${json-unit.ignore}"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def bodyRequestToPushServerShouldBeEncryptedWhenClientAssignEncryptionKeys(pushServer: ClientAndServer) : Unit = {
    val uaKeyPair: KeyPair = EllipticCurves.generateKeyPair(CurveType.NIST_P256)
    val uaPublicKey: ECPublicKey = uaKeyPair.getPublic.asInstanceOf[ECPublicKey]
    val authSecret: Array[Byte] = "secret123secret1".getBytes

    val p256dh: String = Base64.getUrlEncoder.encodeToString(uaPublicKey.getEncoded)
    val auth: String = Base64.getUrlEncoder.encodeToString(authSecret)

    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "create": {
         |                "4f29": {
         |                  "deviceClientId": "a889-ffea-910",
         |                  "url": "${getPushServerUrl(pushServer)}",
         |                  "types": ["Mailbox"],
         |                  "keys": {
         |                    "p256dh": "$p256dh",
         |                    "auth": "$auth"
         |                  }
         |                }
         |              }
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)

    awaitAtMostTenSeconds.untilAsserted { () =>
      val bodyAssert: Consumer[HttpRequest] = request => assertThatJson(request.getBodyAsString)
        .isNotEqualTo(
          s"""{
             |    "@type": "PushVerification",
             |    "pushSubscriptionId": "$${json-unit.any-string}",
             |    "verificationCode": "$${json-unit.any-string}"
             |}""".stripMargin)

      assertThat(pushServer.retrieveRecordedRequests(HttpRequest.request().withPath("/subscribe")).toSeq.asJava)
        .hasSizeGreaterThanOrEqualTo(1)
        .allSatisfy(bodyAssert)
    }
  }

  @Test
  def destroyShouldSucceed(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))

    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "destroy": ["${pushSubscription.id.value.toString}"]
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "destroyed": ["${pushSubscription.id.value.toString}"]
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)

    assertThat(probe.retrievePushSubscription(bobUsername, pushSubscription.id)).isNull()
  }

  @Test
  def destroyShouldFailWhenInvalidId(): Unit = {
    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "destroy": ["invalid"]
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "notDestroyed": {
           |                    "invalid": {
           |                        "type": "invalidArguments",
           |                        "description": "invalid is not a PushSubscriptionId: Invalid UUID string: invalid"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def destroyShouldNotFailWhenUnknownId(): Unit = {
    val id = UUID.randomUUID().toString

    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "destroy": ["$id"]
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "destroyed":["$id"]
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def destroyShouldHandleMixedCases(server: GuiceJamesServer): Unit = {
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    val pushSubscription1 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d086").toURL),
        deviceId = DeviceClientId("12c6d086"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))
    val pushSubscription2 = probe
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=X8980fc&client=12c6d087").toURL),
        deviceId = DeviceClientId("12c6d087"),
        types = Seq(MailboxTypeName, EmailDeliveryTypeName, EmailTypeName))

    val request: String =
      s"""{
         |    "using": ["urn:ietf:params:jmap:core"],
         |    "methodCalls": [
         |      [
         |        "PushSubscription/set",
         |        {
         |            "destroy": ["${pushSubscription1.id.value.toString}", "${pushSubscription2.id.value.toString}", "invalid"]
         |        },
         |        "c1"
         |      ]
         |    ]
         |  }""".stripMargin

    val response: String = `given`
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

    assertThatJson(response)
      .when(net.javacrumbs.jsonunit.core.Option.IGNORING_ARRAY_ORDER)
      .isEqualTo(
        s"""{
           |    "sessionState": "${SESSION_STATE.value}",
           |    "methodResponses": [
           |        [
           |            "PushSubscription/set",
           |            {
           |                "destroyed": [
           |                    "${pushSubscription1.id.value.toString}",
           |                    "${pushSubscription2.id.value.toString}"
           |                ],
           |                "notDestroyed": {
           |                    "invalid": {
           |                        "type": "invalidArguments",
           |                        "description": "invalid is not a PushSubscriptionId: Invalid UUID string: invalid"
           |                    }
           |                }
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  private def createPushSubscriptionInAPreviousRequest(server: GuiceJamesServer): PushSubscription =
    server.getProbe(classOf[PushSubscriptionProbe])
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=previous").toURL),
        deviceId = DeviceClientId("previous-device"),
        types = Seq(EmailTypeName))

  private def postWithCreatedIds(createdIds: String, methodCall: String): io.restassured.response.ExtractableResponse[io.restassured.response.Response] =
    `given`
      .body(s"""{
        |  "using": ["urn:ietf:params:jmap:core"],
        |  "createdIds": $createdIds,
        |  "methodCalls": [$methodCall]
        |}""".stripMargin)
      .post().`then`()
      .log().ifValidationFails()
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract()

  @Test
  def updateShouldTargetThePushSubscriptionCreatedByTheSameCall(server: GuiceJamesServer, pushServer: ClientAndServer): Unit = {
    val previous = createPushSubscriptionInAPreviousRequest(server)

    val response = postWithCreatedIds(s"""{"x": "${previous.id.serialise}"}""",
      s"""["PushSubscription/set", {
         |  "create": {"x": {"deviceClientId": "created-device", "url": ${Json.toJson(getPushServerUrl(pushServer))}, "types": ["Email"]}},
         |  "update": {"#x": {"types": ["Mailbox"]}}
         |}, "c1"]""".stripMargin)
    val createdId = response.path[String]("methodResponses[0][1].created.x.id")

    assertThatJson(response.body.asString)
      .inPath("methodResponses[0][1].updated")
      .isEqualTo(s"""{"$createdId": {}}""")
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    SoftAssertions.assertSoftly(softly => {
      softly.assertThat(probe.retrievePushSubscription(bobUsername, PushSubscriptionId.parse(createdId).toOption.get).types.asJava)
        .containsExactly(MailboxTypeName)
      softly.assertThat(probe.retrievePushSubscription(bobUsername, previous.id).types.asJava)
        .containsExactly(EmailTypeName)
    })
  }

  @Test
  def destroyShouldTargetThePushSubscriptionCreatedByTheSameCall(server: GuiceJamesServer, pushServer: ClientAndServer): Unit = {
    val previous = createPushSubscriptionInAPreviousRequest(server)

    val response = postWithCreatedIds(s"""{"x": "${previous.id.serialise}"}""",
      s"""["PushSubscription/set", {
         |  "create": {"x": {"deviceClientId": "created-device", "url": ${Json.toJson(getPushServerUrl(pushServer))}}},
         |  "destroy": ["#x"]
         |}, "c1"]""".stripMargin)
    val createdId = response.path[String]("methodResponses[0][1].created.x.id")

    assertThatJson(response.body.asString)
      .inPath("methodResponses[0][1].destroyed")
      .isEqualTo(s"""["$createdId"]""")
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    SoftAssertions.assertSoftly(softly => {
      softly.assertThat(probe.retrievePushSubscription(bobUsername, PushSubscriptionId.parse(createdId).toOption.get)).isNull()
      softly.assertThat(probe.retrievePushSubscription(bobUsername, previous.id)).isNotNull()
    })
  }

  @Test
  def destroyShouldTargetThePreviousMappingWhenTheSameCallCreationFails(server: GuiceJamesServer): Unit = {
    val previous = createPushSubscriptionInAPreviousRequest(server)

    val response = postWithCreatedIds(s"""{"x": "${previous.id.serialise}"}""",
      s"""["PushSubscription/set", {
         |  "create": {"x": {"deviceClientId": "created-device", "url": "invalid"}},
         |  "destroy": ["#x"]
         |}, "c1"]""".stripMargin)

    assertThatJson(response.body.asString)
      .inPath("methodResponses[0][1]")
      .isEqualTo(s"""{
        |  "notCreated": {"x": {"type": "invalidArguments", "description": "'/url' property is not valid"}},
        |  "destroyed": ["${previous.id.serialise}"]
        |}""".stripMargin)
    assertThat(server.getProbe(classOf[PushSubscriptionProbe]).retrievePushSubscription(bobUsername, previous.id)).isNull()
  }

  @Test
  def updateShouldTargetThePreviousMappingWhenTheSameCallCreationFails(server: GuiceJamesServer): Unit = {
    val previous = createPushSubscriptionInAPreviousRequest(server)

    val response = postWithCreatedIds(s"""{"x": "${previous.id.serialise}"}""",
      s"""["PushSubscription/set", {
         |  "create": {"x": {"deviceClientId": "created-device", "url": "invalid"}},
         |  "update": {"#x": {"types": ["Mailbox"]}}
         |}, "c1"]""".stripMargin)

    assertThatJson(response.body.asString)
      .inPath("methodResponses[0][1]")
      .isEqualTo(s"""{
        |  "notCreated": {"x": {"type": "invalidArguments", "description": "'/url' property is not valid"}},
        |  "updated": {"${previous.id.serialise}": {}}
        |}""".stripMargin)
    assertThat(server.getProbe(classOf[PushSubscriptionProbe]).retrievePushSubscription(bobUsername, previous.id).types.asJava)
      .containsExactly(MailboxTypeName)
  }

  @Test
  def updateShouldRejectAConflictBetweenAReferenceAndItsResolvedId(server: GuiceJamesServer, pushServer: ClientAndServer): Unit = {
    val previous = createPushSubscriptionInAPreviousRequest(server)
    val other = server.getProbe(classOf[PushSubscriptionProbe])
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push/?device=other").toURL),
        deviceId = DeviceClientId("other-device"),
        types = Seq(EmailTypeName))

    val response = postWithCreatedIds(s"""{"x": "${previous.id.serialise}"}""",
      s"""["PushSubscription/set", {
         |  "create": {"y": {"deviceClientId": "untouched-device", "url": ${Json.toJson(getPushServerUrl(pushServer))}}},
         |  "update": {
         |    "#x": {"types": ["Mailbox"]},
         |    "${previous.id.serialise}": {"types": ["Mailbox"]},
         |    "${other.id.serialise}": {"types": ["Mailbox"]}
         |  }
         |}, "c1"],
         |["PushSubscription/get", {"ids": null, "properties": ["deviceClientId"]}, "c2"]""".stripMargin)

    assertThatJson(response.body.asString)
      .inPath("methodResponses[0]")
      .isEqualTo(s"""[
        |  "error", {
        |    "type": "invalidArguments",
        |    "description": "Multiple update keys resolve to the same push subscription: '#x', '${previous.id.serialise}'"
        |  }, "c1"
        |]""".stripMargin)
    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    SoftAssertions.assertSoftly(softly => {
      softly.assertThat(probe.retrievePushSubscription(bobUsername, previous.id).types.asJava)
        .containsExactly(EmailTypeName)
      softly.assertThat(probe.retrievePushSubscription(bobUsername, other.id).types.asJava)
        .containsExactly(EmailTypeName)
    })
    assertThat(response.path[java.util.List[String]]("methodResponses[1][1].list.deviceClientId"))
      .containsExactlyInAnyOrder("previous-device", "other-device")
  }

  @Test
  def destroyShouldResolveACreationReferenceOfMaximalLength(server: GuiceJamesServer): Unit = {
    val previous = createPushSubscriptionInAPreviousRequest(server)
    val creationId = "x" * 255

    val response = postWithCreatedIds(s"""{"$creationId": "${previous.id.serialise}"}""",
      s"""["PushSubscription/set", {"destroy": ["#$creationId"]}, "c1"]""")

    assertThatJson(response.body.asString)
      .inPath("methodResponses[0][1]")
      .isEqualTo(s"""{"destroyed": ["${previous.id.serialise}"]}""")
    assertThat(server.getProbe(classOf[PushSubscriptionProbe]).retrievePushSubscription(bobUsername, previous.id)).isNull()
  }

  @Test
  def updateShouldResolveACreationReferenceOfMaximalLength(server: GuiceJamesServer): Unit = {
    val previous = createPushSubscriptionInAPreviousRequest(server)
    val creationId = "x" * 255

    val response = postWithCreatedIds(s"""{"$creationId": "${previous.id.serialise}"}""",
      s"""["PushSubscription/set", {"update": {"#$creationId": {"types": ["Mailbox"]}}}, "c1"]""")

    assertThatJson(response.body.asString)
      .inPath("methodResponses[0][1]")
      .isEqualTo(s"""{"updated": {"${previous.id.serialise}": {}}}""")
    assertThat(server.getProbe(classOf[PushSubscriptionProbe]).retrievePushSubscription(bobUsername, previous.id).types.asJava)
      .containsExactly(MailboxTypeName)
  }

  @Tag(CategoryTags.BASIC_FEATURE)
  @Test
  def setMethodShouldRejectACreationBeyondTheMaximumNumberOfSubscriptions(server: GuiceJamesServer, pushServer: ClientAndServer): Unit = {
    createMaximumNumberOfSubscriptions(server)

    assertThatJson(createSubscription(pushServer, "one-too-many"))
      .inPath("methodResponses[0][1]")
      .isEqualTo(
        """{
          |  "notCreated": {
          |    "4f29": {"type": "overQuota", "description": "A user can not have more than 32 push subscriptions"}
          |  }
          |}""".stripMargin)
  }

  @Tag(CategoryTags.BASIC_FEATURE)
  @Test
  def setMethodShouldRemoveTheExpiredSubscriptionsUponCreation(server: GuiceJamesServer, pushServer: ClientAndServer, clock: UpdatableTickingClock): Unit = {
    val expired = createMaximumNumberOfSubscriptions(server)
    clock.setInstant(ZonedDateTime.now().plusDays(100).toInstant)

    assertThatJson(createSubscription(pushServer, "new-device"))
      .inPath("methodResponses[0][1].created.4f29.id")
      .isString()

    val probe = server.getProbe(classOf[PushSubscriptionProbe])
    assertThat(expired.filter(id => probe.retrievePushSubscription(bobUsername, id) != null).asJava).isEmpty()
  }

  private def createMaximumNumberOfSubscriptions(server: GuiceJamesServer): Seq[PushSubscriptionId] =
    (1 to 32).map(i => server.getProbe(classOf[PushSubscriptionProbe])
      .createPushSubscription(username = bobUsername,
        url = PushSubscriptionServerURL(new URI("https://example.com/push").toURL),
        deviceId = DeviceClientId(s"device-$i"),
        types = Seq(MailboxTypeName)).id)

  private def createSubscription(pushServer: ClientAndServer, deviceClientId: String): String =
    `given`
      .body(
        s"""{
           |  "using": ["urn:ietf:params:jmap:core"],
           |  "methodCalls": [["PushSubscription/set", {
           |    "create": {"4f29": {"deviceClientId": "$deviceClientId", "url": "${getPushServerUrl(pushServer)}", "types": ["Mailbox"]}}
           |  }, "c1"]]
           |}""".stripMargin)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString
}
