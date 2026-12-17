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

import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.{TimeUnit, atomic}

import com.google.common.hash.Hashing
import io.netty.handler.codec.http.HttpHeaderNames.ACCEPT
import io.restassured.RestAssured.{`given`, requestSpecification}
import io.restassured.builder.ResponseSpecBuilder
import io.restassured.http.ContentType.JSON
import net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson
import net.javacrumbs.jsonunit.core.Option.IGNORING_ARRAY_ORDER
import org.apache.http.HttpStatus.SC_OK
import org.apache.james.GuiceJamesServer
import org.apache.james.core.Username
import org.apache.james.jmap.JMAPTestingConstants.LOCALHOST_IP
import org.apache.james.jmap.core.ResponseObject.SESSION_STATE
import org.apache.james.jmap.delegation.DelegationId
import org.apache.james.jmap.http.UserCredential
import org.apache.james.jmap.rfc8621.contract.Fixture._
import org.apache.james.jmap.rfc8621.contract.probe.DelegationProbe
import org.apache.james.mailbox.model.MailboxPath
import org.apache.james.mailbox.store.DelegatedSendAsImpl
import org.apache.james.modules.MailboxProbeImpl
import org.apache.james.modules.protocols.ImapGuiceProbe
import org.apache.james.utils.{DataProbeImpl, TestIMAPClient}
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility
import org.awaitility.Durations.ONE_HUNDRED_MILLISECONDS
import org.junit.jupiter.api.{BeforeEach, Test}

import scala.jdk.CollectionConverters._
import scala.util.Using

object DelegateSetContractContext {
  case class TestContext(bobUsername: Username, bobAccountId: String, andreUsername: Username, andreAccountId: String, cedricUsername: Username)

  val currentContext: atomic.AtomicReference[TestContext] = new atomic.AtomicReference[TestContext]()
}

trait DelegateSetContract {
  import DelegateSetContractContext.{TestContext, currentContext}

  def bobUsername: Username = currentContext.get().bobUsername
  def bobAccountId: String = currentContext.get().bobAccountId
  def andreUsername: Username = currentContext.get().andreUsername
  def andreAccountId: String = currentContext.get().andreAccountId
  def cedricUsername: Username = currentContext.get().cedricUsername

  private def accountId(username: Username): String =
    Hashing.sha256().hashString(username.asString(), StandardCharsets.UTF_8).toString

  private lazy val slowPacedPollInterval = ONE_HUNDRED_MILLISECONDS
  private lazy val calmlyAwait = Awaitility.`with`
    .pollInterval(slowPacedPollInterval)
    .and.`with`.pollDelay(slowPacedPollInterval)
    .await
  private lazy val awaitAtMostTenSeconds = calmlyAwait.atMost(10, TimeUnit.SECONDS)

  @BeforeEach
  def setUp(server: GuiceJamesServer): Unit = {
    val uniqueSuffix = UUID.randomUUID().toString.replace("-", "").take(8)
    val bob = Username.fromLocalPartWithDomain(s"bob$uniqueSuffix", DOMAIN)
    val andre = Username.fromLocalPartWithDomain(s"andre$uniqueSuffix", DOMAIN)
    val cedric = Username.fromLocalPartWithDomain(s"cedric$uniqueSuffix", DOMAIN)
    currentContext.set(TestContext(
      bobUsername = bob,
      bobAccountId = accountId(bob),
      andreUsername = andre,
      andreAccountId = accountId(andre),
      cedricUsername = cedric))

    server.getProbe(classOf[DataProbeImpl])
      .fluent
      .addDomain(DOMAIN.asString)
      .addUser(bob.asString, BOB_PASSWORD)
      .addUser(andre.asString(), ANDRE_PASSWORD)
      .addUser(cedric.asString(), "secret")

    requestSpecification = baseRequestSpecBuilder(server)
      .setAuth(authScheme(UserCredential(bob, BOB_PASSWORD)))
      .addHeader(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .build
  }

  @Test
  def delegateSetShouldSucceed(server: GuiceJamesServer): Unit = {
    val request =
      s"""{
         |	"using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |	"methodCalls": [
         |		[
         |			"Delegate/set", {
         |				"accountId": "$bobAccountId",
         |				"create": {
         |					"4f29": {
         |						"username": "${andreUsername.asString}"
         |					}
         |				}
         |			}, "0"
         |		]
         |	]
         |}""".stripMargin

    val response =  `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString
    val delegationId = DelegationId.from(bobUsername, andreUsername).serialize

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |	"sessionState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |	"methodResponses": [
           |		["Delegate/set", {
           |			"accountId": "$bobAccountId",
           |			"newState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |			"created": {
           |				"4f29": {
           |					"id": "$delegationId"
           |				}
           |			}
           |		}, "0"]
           |	]
           |}""".stripMargin)

    awaitAtMostTenSeconds.untilAsserted(() =>
      assertThat(server.getProbe(classOf[DelegationProbe]).getAuthorizedUsers(bobUsername).asJavaCollection)
        .containsExactly(andreUsername))
  }

  @Test
  def delegateSetWithSeveralCreationRequestsShouldSucceed(server: GuiceJamesServer): Unit = {
    val delegationProbe = server.getProbe(classOf[DelegationProbe])
    val request =
      s"""{
         |	"using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |	"methodCalls": [
         |		[
         |			"Delegate/set", {
         |				"accountId": "$bobAccountId",
         |				"create": {
         |					"4f29": {
         |						"username": "${andreUsername.asString}"
         |					},
         |					"4f30": {
         |						"username": "${cedricUsername.asString}"
         |					}
         |				}
         |			}, "0"
         |		]
         |	]
         |}""".stripMargin

    val response =  `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString
    val andreDelegationId = DelegationId.from(bobUsername, andreUsername).serialize
    val cedricDelegationId = DelegationId.from(bobUsername, cedricUsername).serialize

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |	"sessionState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |	"methodResponses": [
           |		["Delegate/set", {
           |			"accountId": "$bobAccountId",
           |			"newState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |			"created": {
           |				"4f29": {
           |					"id": "$andreDelegationId"
           |				},
           |				"4f30": {
           |					"id": "$cedricDelegationId"
           |				}
           |			}
           |		}, "0"]
           |	]
           |}""".stripMargin)

    awaitAtMostTenSeconds.untilAsserted(() =>
      assertThat(delegationProbe.getAuthorizedUsers(bobUsername).asJavaCollection)
        .containsExactlyInAnyOrder(andreUsername, cedricUsername))
  }

  @Test
  def delegateSetShouldFailWhenUsernamePropertyIsMissing(): Unit = {
    val request =
      s"""{
         |	"using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |	"methodCalls": [
         |		[
         |			"Delegate/set", {
         |				"accountId": "$bobAccountId",
         |				"create": {
         |					"4f29": {
         |					}
         |				}
         |			}, "0"
         |		]
         |	]
         |}""".stripMargin

    val response =  `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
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
           |	"sessionState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |	"methodResponses": [
           |		[
           |			"Delegate/set",
           |			{
           |				"accountId": "$bobAccountId",
           |				"newState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |				"notCreated": {
           |					"4f29": {
           |						"type": "invalidArguments",
           |						"description": "Missing '/username' property"
           |					}
           |				}
           |			},
           |			"0"
           |		]
           |	]
           |}""".stripMargin)
  }

  @Test
  def delegateSetShouldFailWhenUsernameIsNull(): Unit = {
    val request =
      s"""{
         |	"using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |	"methodCalls": [
         |		[
         |			"Delegate/set", {
         |				"accountId": "$bobAccountId",
         |				"create": {
         |					"4f29": {
         |						"username": null
         |					}
         |				}
         |			}, "0"
         |		]
         |	]
         |}""".stripMargin

    val response =  `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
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
           |	"sessionState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |	"methodResponses": [
           |		[
           |			"Delegate/set",
           |			{
           |				"accountId": "$bobAccountId",
           |				"newState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |				"notCreated": {
           |					"4f29": {
           |						"type": "invalidArguments",
           |						"description": "'/username' property is not valid: username needs to be represented by a JsString"
           |					}
           |				}
           |			},
           |			"0"
           |		]
           |	]
           |}""".stripMargin)
  }

  @Test
  def delegateSetShouldFailWhenWrongAccountId(): Unit = {
    val request =
      s"""{
         |	"using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |	"methodCalls": [
         |		[
         |			"Delegate/set", {
         |				"accountId": "unknownAccountId",
         |				"create": {
         |					"4f29": {
         |						"username": "${andreUsername.asString}"
         |					}
         |				}
         |			}, "0"
         |		]
         |	]
         |}""".stripMargin

    val response =  `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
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
           |	"sessionState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |	"methodResponses": [
           |		[
           |			"error",
           |			{
           |				"type": "accountNotFound"
           |			},
           |			"0"
           |		]
           |	]
           |}""".stripMargin)
  }

  @Test
  def delegateSetShouldFailWhenMissingDelegationCapability(): Unit = {
    val request =
      s"""{
         |	"using": ["urn:ietf:params:jmap:core"],
         |	"methodCalls": [
         |		[
         |			"Delegate/set", {
         |				"accountId": "$bobAccountId",
         |				"create": {
         |					"4f29": {
         |						"username": "${andreUsername.asString}"
         |					}
         |				}
         |			}, "0"
         |		]
         |	]
         |}""".stripMargin

    val response =  `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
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
           |	"sessionState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |	"methodResponses": [
           |		[
           |			"error",
           |			{
           |				"type": "unknownMethod",
           |				"description": "Missing capability(ies): urn:apache:james:params:jmap:delegation"
           |			},
           |			"0"
           |		]
           |	]
           |}""".stripMargin)
  }

  @Test
  def delegateSetShouldFailWhenUserDoesNotExist(): Unit = {
    val request =
      s"""{
         |	"using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |	"methodCalls": [
         |		[
         |			"Delegate/set", {
         |				"accountId": "$bobAccountId",
         |				"create": {
         |					"4f29": {
         |						"username": "nonexistuser@domain.tld"
         |					}
         |				}
         |			}, "0"
         |		]
         |	]
         |}""".stripMargin

    val response =  `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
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
           |	"sessionState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |	"methodResponses": [
           |		[
           |			"Delegate/set",
           |			{
           |				"accountId": "$bobAccountId",
           |				"newState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |				"notCreated": {
           |					"4f29": {
           |						"type": "invalidArguments",
           |						"description": "User nonexistuser@domain.tld does not exist"
           |					}
           |				}
           |			},
           |			"0"
           |		]
           |	]
           |}""".stripMargin)
  }

  @Test
  def delegateSetShouldFailWhenDelegatingToTheOwner(): Unit = {
    val request =
      s"""{
         |	"using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |	"methodCalls": [
         |		[
         |			"Delegate/set", {
         |				"accountId": "$bobAccountId",
         |				"create": {
         |					"4f29": {
         |						"username": "${bobUsername.asString()}"
         |					}
         |				}
         |			}, "0"
         |		],
         |		["Delegate/get", {"accountId": "$bobAccountId", "ids": null}, "1"]
         |	]
         |}""".stripMargin

    val response =  `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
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
      .inPath("methodResponses[0][1].notCreated")
      .isEqualTo(
        s"""{
           |	"4f29": {
           |		"type": "invalidArguments",
           |		"description": "Cannot delegate an account to its owner"
           |	}
           |}""".stripMargin)
    assertThatJson(response)
      .inPath("methodResponses[1][1].list")
      .isArray
      .isEmpty()
  }

  @Test
  def delegateSetShouldBeIdempotent(server: GuiceJamesServer): Unit = {
    val request =
      s"""{
         |	"using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |	"methodCalls": [
         |		[
         |			"Delegate/set", {
         |				"accountId": "$bobAccountId",
         |				"create": {
         |					"4f29": {
         |						"username": "${andreUsername.asString}"
         |					},
         |					"4f30": {
         |						"username": "${andreUsername.asString}"
         |					}
         |				}
         |			}, "0"
         |		]
         |	]
         |}""".stripMargin

    val response =  `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(request)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString
    val delegationId = DelegationId.from(bobUsername, andreUsername).serialize

    assertThatJson(response)
      .isEqualTo(
        s"""{
           |	"sessionState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |	"methodResponses": [
           |		["Delegate/set", {
           |			"accountId": "$bobAccountId",
           |			"newState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |			"created": {
           |				"4f29": {
           |					"id": "$delegationId"
           |				},
           |				"4f30": {
           |					"id": "$delegationId"
           |				}
           |			}
           |		}, "0"]
           |	]
           |}""".stripMargin)

    awaitAtMostTenSeconds.untilAsserted(() =>
      assertThat(server.getProbe(classOf[DelegationProbe]).getAuthorizedUsers(bobUsername).asJavaCollection)
        .containsExactly(andreUsername))
  }

  @Test
  def shouldReturnNotFoundWhenNotDelegated(): Unit = {
    val request =
      s"""{
         |	"using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |	"methodCalls": [
         |		[
         |			"Delegate/set", {
         |				"accountId": "$andreAccountId",
         |				"create": {
         |					"4f29": {
         |						"username": "${cedricUsername.asString}"
         |					}
         |				}
         |			}, "0"
         |		]
         |	]
         |}""".stripMargin

    val response =  `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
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
      .inPath("methodResponses[0][1]")
      .isEqualTo(
        s"""{
           |	"type": "accountNotFound"
           |}""".stripMargin)
  }

  @Test
  def bobCanOnlyManageHisPrimaryAccountSetting(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(andreUsername, bobUsername)
    val request =
      s"""{
         |	"using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |	"methodCalls": [
         |		[
         |			"Delegate/set", {
         |				"accountId": "$andreAccountId",
         |				"create": {
         |					"4f29": {
         |						"username": "${cedricUsername.asString}"
         |					}
         |				}
         |			}, "0"
         |		]
         |	]
         |}""".stripMargin

    val response =  `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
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
      .inPath("methodResponses[0]")
      .isEqualTo(
        s"""[
           |	"error",
           |	{
           |		"type": "forbidden",
           |		"description": "Access to other accounts settings is forbidden"
           |	},
           |	"0"
           |]""".stripMargin)
  }

  @Test
  def destroyShouldSucceed(server: GuiceJamesServer) : Unit = {
    server.getProbe(classOf[DelegationProbe])
      .addAuthorizedUser(bobUsername, andreUsername)

    val delegationId = DelegationId.from(bobUsername, andreUsername).serialize

    val request: String =
      s"""{
         |	  "using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |    "methodCalls": [
         |      [
         |        "Delegate/set",
         |        {
         |            "accountId": "$bobAccountId",
         |            "destroy": ["${delegationId}"]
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
           |            "Delegate/set",
           |            {
           |                "accountId": "$bobAccountId",
           |                "newState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |                "destroyed": ["${delegationId}"]
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)

    assertThat(server.getProbe(classOf[DelegationProbe]).getAuthorizedUsers(bobUsername)
      .asJava).isEmpty()
  }

  @Test
  def destroyShouldFailWhenInvalidId(): Unit = {
    val request: String =
      s"""{
         |	  "using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |    "methodCalls": [
         |      [
         |        "Delegate/set",
         |        {
         |            "accountId": "$bobAccountId",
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
           |            "Delegate/set",
           |            {
           |                "accountId": "$bobAccountId",
           |                "newState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |                "notDestroyed": {
           |                    "invalid": {
           |                        "type": "invalidArguments",
           |                        "description": "invalid is not a DelegationId: Invalid UUID string: invalid"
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
         |	  "using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |    "methodCalls": [
         |      [
         |        "Delegate/set",
         |        {
         |            "accountId": "$bobAccountId",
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
           |            "Delegate/set",
           |            {
           |                "accountId": "$bobAccountId",
           |                "newState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |                "destroyed": ["$id"]
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def destroyShouldHandleMixedCases(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[DelegationProbe])
      .addAuthorizedUser(bobUsername, andreUsername)
    server.getProbe(classOf[DelegationProbe])
      .addAuthorizedUser(bobUsername, cedricUsername)

    val delegationId = DelegationId.from(bobUsername, andreUsername).serialize

    val request: String =
      s"""{
         |	  "using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |    "methodCalls": [
         |      [
         |        "Delegate/set",
         |        {
         |            "accountId": "$bobAccountId",
         |            "destroy": ["$delegationId"]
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
           |            "Delegate/set",
           |            {
           |                "accountId": "$bobAccountId",
           |                "newState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |                "destroyed": ["$delegationId"]
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)
  }

  @Test
  def destroyShouldNotRemoveUnAssignId(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[DelegationProbe])
      .addAuthorizedUser(bobUsername, andreUsername)
    server.getProbe(classOf[DelegationProbe])
      .addAuthorizedUser(bobUsername, cedricUsername)

    val delegationId = DelegationId.from(bobUsername, andreUsername).serialize

    val request: String =
      s"""{
         |	  "using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
         |    "methodCalls": [
         |      [
         |        "Delegate/set",
         |        {
         |            "accountId": "$bobAccountId",
         |            "destroy": ["$delegationId"]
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
           |            "Delegate/set",
           |            {
           |                "accountId": "$bobAccountId",
           |                "newState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
           |                "destroyed": ["$delegationId"]
           |            },
           |            "c1"
           |        ]
           |    ]
           |}""".stripMargin)

    assertThat(server.getProbe(classOf[DelegationProbe]).getAuthorizedUsers(bobUsername)
      .asJava).containsExactlyInAnyOrder(cedricUsername)
  }

  @Test
  def createWithSendAsFalseShouldRestrictTheDelegatee(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))

    val response = bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"4f29": {"username": "${andreUsername.asString}", "sendAs": false}}
         |}, "0"],
         |["Delegate/get", {"accountId": "$bobAccountId", "ids": null}, "1"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[1][1].list")
      .isEqualTo(
        s"""[{
           |  "id": "${DelegationId.from(bobUsername, andreUsername).serialize}",
           |  "username": "${andreUsername.asString}",
           |  "sendAs": false
           |}]""".stripMargin)
  }

  @Test
  def createWithSendAsFalseShouldSucceedWhenTheOwnerNeverLoggedIn(): Unit = {
    // No INBOX yet: it is created
    val response = bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"4f29": {"username": "${andreUsername.asString}", "sendAs": false}}
         |}, "0"],
         |["Delegate/get", {"accountId": "$bobAccountId", "ids": null}, "1"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[1][1].list")
      .isEqualTo(
        s"""[{
           |  "id": "${DelegationId.from(bobUsername, andreUsername).serialize}",
           |  "username": "${andreUsername.asString}",
           |  "sendAs": false
           |}]""".stripMargin)
  }

  private def userOfAnotherDomain(server: GuiceJamesServer): Username = {
    val domain = s"other${UUID.randomUUID().toString.replace("-", "").take(8)}.tld"
    val david = Username.of(s"david@$domain")
    server.getProbe(classOf[DataProbeImpl]).fluent
      .addDomain(domain)
      .addUser(david.asString, "secret")
    david
  }

  @Test
  def createShouldRejectAUserOfAnotherDomain(server: GuiceJamesServer): Unit = {
    val david = userOfAnotherDomain(server)

    val response = bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"4f29": {"username": "${david.asString}"}}
         |}, "0"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[0][1].notCreated.4f29")
      .isEqualTo(
        """{
          |  "type": "invalidArguments",
          |  "description": "Cannot delegate an account to a user of another domain"
          |}""".stripMargin)
    assertThat(server.getProbe(classOf[DelegationProbe]).getAuthorizedUsers(bobUsername).asJavaCollection).isEmpty()
  }

  @Test
  def destroyShouldSucceedForADelegationToAnotherDomain(server: GuiceJamesServer): Unit = {
    // Created before cross-domain checks
    val david = userOfAnotherDomain(server)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))
    val delegationId = server.getProbe(classOf[DelegationProbe])
      .addAuthorizedUser(bobUsername, david).serialize

    val response = bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "destroy": ["$delegationId"]
         |}, "0"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[0][1].destroyed")
      .isEqualTo(s"""["$delegationId"]""")
  }

  @Test
  def imapShouldNotLiftTheRestriction(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))
    bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"4f29": {"username": "${andreUsername.asString}", "sendAs": false}}
         |}, "0"]""".stripMargin)

    Using.resource(new TestIMAPClient()) { imapClient =>
      imapClient.connect(LOCALHOST_IP, server.getProbe(classOf[ImapGuiceProbe]).getImapPort)
        .login(bobUsername, BOB_PASSWORD)
      assertThat(imapClient.sendCommand(s"SETMETADATA INBOX (${DelegatedSendAsImpl.restrictionKey(andreUsername).asString} NIL)"))
        .contains("NO SETMETADATA annotation is read-only")
    }

    val response = bobRequest(s"""["Delegate/get", {"accountId": "$bobAccountId", "ids": null}, "0"]""")
    assertThatJson(response)
      .inPath("methodResponses[0][1].list[0].sendAs")
      .isEqualTo("false")
  }

  @Test
  def renamingTheInboxOverImapShouldNotLiftTheRestriction(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))
    bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"4f29": {"username": "${andreUsername.asString}", "sendAs": false}}
         |}, "0"]""".stripMargin)

    Using.resource(new TestIMAPClient()) { imapClient =>
      imapClient.connect(LOCALHOST_IP, server.getProbe(classOf[ImapGuiceProbe]).getImapPort)
      // Andre connects to Bob's account
      val credentials = java.util.Base64.getEncoder.encodeToString(
        s"${bobUsername.asString}\u0000${andreUsername.asString}\u0000$ANDRE_PASSWORD".getBytes(StandardCharsets.UTF_8))
      assertThat(imapClient.sendCommand(s"AUTHENTICATE PLAIN $credentials")).contains("OK")
      assertThat(imapClient.sendCommand("RENAME INBOX renamed")).contains("OK RENAME completed")
    }

    val response = bobRequest(s"""["Delegate/get", {"accountId": "$bobAccountId", "ids": null}, "0"]""")
    assertThatJson(response)
      .inPath("methodResponses[0][1].list[0].sendAs")
      .isEqualTo("false")
  }

  @Test
  def createShouldSucceedAgainForAnExistingDelegationToAnotherDomain(server: GuiceJamesServer): Unit = {
    // Created before cross-domain checks
    val david = userOfAnotherDomain(server)
    server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, david)

    val response = bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"4f29": {"username": "${david.asString}"}}
         |}, "0"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[0][1].created.4f29.id")
      .isEqualTo(s""""${DelegationId.from(bobUsername, david).serialize}"""")
  }

  @Test
  def updateShouldRejectADelegationToAnotherDomain(server: GuiceJamesServer): Unit = {
    // Created before cross-domain checks
    val david = userOfAnotherDomain(server)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))
    val delegationId = server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, david).serialize

    val response = bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "update": {"$delegationId": {"sendAs": false}}
         |}, "0"]""".stripMargin)

    assertThatJson(response)
      .inPath(s"methodResponses[0][1].notUpdated.$delegationId")
      .isEqualTo(
        """{
          |  "type": "invalidArguments",
          |  "description": "Cannot update the delegation of an account to a user of another domain"
          |}""".stripMargin)
  }

  @Test
  def recreatingWithoutSendAsShouldKeepTheRestriction(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))
    bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"4f29": {"username": "${andreUsername.asString}", "sendAs": false}}
         |}, "0"]""".stripMargin)

    val response = bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"4f30": {"username": "${andreUsername.asString}"}}
         |}, "0"],
         |["Delegate/get", {"accountId": "$bobAccountId", "ids": null}, "1"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[1][1].list")
      .isEqualTo(
        s"""[{
           |  "id": "${DelegationId.from(bobUsername, andreUsername).serialize}",
           |  "username": "${andreUsername.asString}",
           |  "sendAs": false
           |}]""".stripMargin)
  }

  @Test
  def destroyShouldSucceedWhenTheOwnerNeverLoggedIn(server: GuiceJamesServer): Unit = {
    val delegationId = server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, andreUsername).serialize

    val response = bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "destroy": ["$delegationId"]
         |}, "0"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[0][1].destroyed")
      .isEqualTo(s"""["$delegationId"]""")
  }

  @Test
  def delegatedAccountGetShouldExposeTheRestriction(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))
    bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"4f29": {"username": "${andreUsername.asString}", "sendAs": false}}
         |}, "0"]""".stripMargin)

    val response = `given`(
      baseRequestSpecBuilder(server)
        .setAuth(authScheme(UserCredential(andreUsername, ANDRE_PASSWORD)))
        .addHeader(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
        .setBody(
          s"""{
             |  "using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
             |  "methodCalls": [["DelegatedAccount/get", {"accountId": "$andreAccountId", "ids": null}, "0"]]
             |}""".stripMargin)
        .build, new ResponseSpecBuilder().build)
      .post
    .`then`
      .statusCode(SC_OK)
      .extract
      .body
      .asString

    assertThatJson(response)
      .inPath("methodResponses[0][1].list")
      .isEqualTo(
        s"""[{
           |  "id": "${DelegationId.from(bobUsername, andreUsername).serialize}",
           |  "username": "${bobUsername.asString}",
           |  "sendAs": false
           |}]""".stripMargin)
  }

  @Test
  def updateShouldChangeSendAs(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))
    val delegationId = server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, andreUsername).serialize

    val restricted = bobRequest(
      s"""["Delegate/set", {"accountId": "$bobAccountId", "update": {"$delegationId": {"sendAs": false}}}, "0"],
         |["Delegate/get", {"accountId": "$bobAccountId", "ids": null, "properties": ["sendAs"]}, "1"]""".stripMargin)
    val lifted = bobRequest(
      s"""["Delegate/set", {"accountId": "$bobAccountId", "update": {"$delegationId": {"sendAs": true}}}, "0"],
         |["Delegate/get", {"accountId": "$bobAccountId", "ids": null, "properties": ["sendAs"]}, "1"]""".stripMargin)

    assertThatJson(restricted).inPath("methodResponses[0][1].updated").isEqualTo(s"""{"$delegationId": {}}""")
    assertThatJson(restricted).inPath("methodResponses[1][1].list").isEqualTo(s"""[{"id": "$delegationId", "sendAs": false}]""")
    assertThatJson(lifted).inPath("methodResponses[1][1].list").isEqualTo(s"""[{"id": "$delegationId", "sendAs": true}]""")
  }

  @Test
  def updateWithoutSendAsShouldBeANoop(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))
    val delegationId = server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, andreUsername).serialize

    val response = bobRequest(
      s"""["Delegate/set", {"accountId": "$bobAccountId", "update": {"$delegationId": {}}}, "0"],
         |["Delegate/get", {"accountId": "$bobAccountId", "ids": null, "properties": ["sendAs"]}, "1"]""".stripMargin)

    assertThatJson(response).inPath("methodResponses[0][1].updated").isEqualTo(s"""{"$delegationId": {}}""")
    assertThatJson(response).inPath("methodResponses[1][1].list").isEqualTo(s"""[{"id": "$delegationId", "sendAs": true}]""")
  }

  @Test
  def updateShouldFailWhenUnknownDelegation(): Unit = {
    val delegationId = DelegationId.from(bobUsername, andreUsername).serialize

    val response = bobRequest(
      s"""["Delegate/set", {"accountId": "$bobAccountId", "update": {"$delegationId": {"sendAs": false}}}, "0"]""")

    assertThatJson(response)
      .inPath("methodResponses[0][1].notUpdated")
      .isEqualTo(
        s"""{"$delegationId": {
           |  "type": "notFound",
           |  "description": "$delegationId is not a delegation of this account"
           |}}""".stripMargin)
  }

  @Test
  def updateShouldNotUpdateTheUsername(server: GuiceJamesServer): Unit = {
    val delegationId = server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, andreUsername).serialize

    val response = bobRequest(
      s"""["Delegate/set", {"accountId": "$bobAccountId", "update": {"$delegationId": {"username": "${cedricUsername.asString}"}}}, "0"]""")

    assertThatJson(response)
      .inPath(s"methodResponses[0][1].notUpdated")
      .isEqualTo(
        s"""{"$delegationId": {
           |  "type": "invalidArguments",
           |  "description": "Some properties cannot be updated",
           |  "properties": ["username"]
           |}}""".stripMargin)
  }

  @Test
  def destroyShouldLiftTheRestriction(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))
    val delegationId = DelegationId.from(bobUsername, andreUsername).serialize
    bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"4f29": {"username": "${andreUsername.asString}", "sendAs": false}}
         |}, "0"],
         |["Delegate/set", {"accountId": "$bobAccountId", "destroy": ["$delegationId"]}, "1"]""".stripMargin)

    // Delegating again, without Delegate/set
    server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, andreUsername)

    val response = bobRequest(
      s"""["Delegate/get", {"accountId": "$bobAccountId", "ids": null, "properties": ["sendAs"]}, "0"]""")

    assertThatJson(response).inPath("methodResponses[0][1].list").isEqualTo(s"""[{"id": "$delegationId", "sendAs": true}]""")
  }

  private def bobRequest(methodCalls: String): String =
    `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(
        s"""{
           |  "using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
           |  "methodCalls": [$methodCalls]
           |}""".stripMargin)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

  private def bobRequestWithCreatedIds(createdIds: String, methodCalls: String): String =
    `given`
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .body(
        s"""{
           |  "using": ["urn:ietf:params:jmap:core", "urn:apache:james:params:jmap:delegation"],
           |  "createdIds": $createdIds,
           |  "methodCalls": [$methodCalls]
           |}""".stripMargin)
    .when
      .post
    .`then`
      .statusCode(SC_OK)
      .contentType(JSON)
      .extract
      .body
      .asString

  @Test
  def destroyShouldTargetTheDelegationCreatedByTheSameCall(server: GuiceJamesServer): Unit = {
    val previousId = server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, andreUsername).serialize
    val createdId = DelegationId.from(bobUsername, cedricUsername).serialize

    val response = bobRequestWithCreatedIds(s"""{"x": "$previousId"}""",
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"x": {"username": "${cedricUsername.asString}"}},
         |  "destroy": ["#x"]
         |}, "c1"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[0][1]")
      .isEqualTo(s"""{
        |  "accountId": "$bobAccountId",
        |  "newState": "$${json-unit.ignore}",
        |  "created": {"x": {"id": "$createdId"}},
        |  "destroyed": ["$createdId"]
        |}""".stripMargin)
    assertThat(server.getProbe(classOf[DelegationProbe]).getAuthorizedUsers(bobUsername).asJava)
      .containsExactly(andreUsername)
  }

  @Test
  def destroyShouldTargetThePreviousMappingWhenTheSameCallCreationFails(server: GuiceJamesServer): Unit = {
    val previousId = server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, andreUsername).serialize

    val response = bobRequestWithCreatedIds(s"""{"x": "$previousId"}""",
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"x": {"username": "nonexistuser@domain.tld"}},
         |  "destroy": ["#x"]
         |}, "c1"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[0][1]")
      .isEqualTo(s"""{
        |  "accountId": "$bobAccountId",
        |  "newState": "$${json-unit.ignore}",
        |  "notCreated": {"x": {"type": "invalidArguments", "description": "User nonexistuser@domain.tld does not exist"}},
        |  "destroyed": ["$previousId"]
        |}""".stripMargin)
    assertThat(server.getProbe(classOf[DelegationProbe]).getAuthorizedUsers(bobUsername).asJava)
      .isEmpty()
  }

  @Test
  def updateShouldTargetTheDelegationCreatedByTheSameCall(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))
    val previousId = server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, andreUsername).serialize
    val createdId = DelegationId.from(bobUsername, cedricUsername).serialize

    val response = bobRequestWithCreatedIds(s"""{"x": "$previousId"}""",
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"x": {"username": "${cedricUsername.asString}"}},
         |  "update": {"#x": {"sendAs": false}}
         |}, "c1"],
         |["Delegate/get", {"accountId": "$bobAccountId", "ids": null, "properties": ["sendAs"]}, "c2"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[0][1]")
      .isEqualTo(s"""{
        |  "accountId": "$bobAccountId",
        |  "newState": "$${json-unit.ignore}",
        |  "created": {"x": {"id": "$createdId"}},
        |  "updated": {"$createdId": {}}
        |}""".stripMargin)
    assertThatJson(response)
      .withOptions(IGNORING_ARRAY_ORDER)
      .inPath("methodResponses[1][1].list")
      .isEqualTo(s"""[
        |  {"id": "$previousId", "sendAs": true},
        |  {"id": "$createdId", "sendAs": false}
        |]""".stripMargin)
  }

  @Test
  def updateShouldRejectAConflictBetweenAReferenceAndItsResolvedId(server: GuiceJamesServer): Unit = {
    val previousId = server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, andreUsername).serialize

    val response = bobRequestWithCreatedIds(s"""{"x": "$previousId"}""",
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"y": {"username": "${cedricUsername.asString}"}},
         |  "update": {
         |    "#x": {"sendAs": false},
         |    "$previousId": {"sendAs": false}
         |  }
         |}, "c1"],
         |["Delegate/get", {"accountId": "$bobAccountId", "ids": null, "properties": ["sendAs"]}, "c2"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[0]")
      .isEqualTo(s"""[
        |  "error", {
        |    "type": "invalidArguments",
        |    "description": "Multiple update keys resolve to the same delegate: '#x', '$previousId'"
        |  }, "c1"
        |]""".stripMargin)
    assertThatJson(response)
      .inPath("methodResponses[1][1].list")
      .isEqualTo(s"""[{"id": "$previousId", "sendAs": true}]""")
  }

  @Test
  def updateShouldRejectASameCallCreationReferencePairedWithItsDelegationId(server: GuiceJamesServer): Unit = {
    val createdId = DelegationId.from(bobUsername, cedricUsername).serialize

    val response = bobRequest(
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"x": {"username": "${cedricUsername.asString}"}},
         |  "update": {
         |    "#x": {"sendAs": false},
         |    "$createdId": {"sendAs": false}
         |  }
         |}, "c1"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[0]")
      .isEqualTo(s"""[
        |  "error", {
        |    "type": "invalidArguments",
        |    "description": "Multiple update keys resolve to the same delegate: '#x', '$createdId'"
        |  }, "c1"
        |]""".stripMargin)
    assertThat(server.getProbe(classOf[DelegationProbe]).getAuthorizedUsers(bobUsername).asJava)
      .isEmpty()
  }

  @Test
  def updateShouldReportAnUnresolvedReferenceAsInvalidArguments(): Unit = {
    val response = bobRequest(
      s"""["Delegate/set", {"accountId": "$bobAccountId", "update": {"#unknown": {"sendAs": false}}}, "c1"]""")

    assertThatJson(response)
      .inPath("methodResponses[0][1].notUpdated")
      .isEqualTo(s"""{"#unknown": {
        |  "type": "invalidArguments",
        |  "description": "Unable to resolve delegate reference '#unknown': no successful creation is recorded for creation ID 'unknown'"
        |}}""".stripMargin)
  }

  @Test
  def updateShouldIsolateAConflictRevealedByAFailedCreation(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))
    val previousId = server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, andreUsername).serialize

    val response = bobRequestWithCreatedIds(s"""{"x": "$previousId"}""",
      s"""["Delegate/set", {
         |  "accountId": "$bobAccountId",
         |  "create": {"x": {"username": "nonexistuser@domain.tld"}},
         |  "update": {
         |    "#x": {"sendAs": false},
         |    "$previousId": {"sendAs": false}
         |  }
         |}, "c1"],
         |["Delegate/get", {"accountId": "$bobAccountId", "ids": null, "properties": ["sendAs"]}, "c2"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[0][1]")
      .isEqualTo(s"""{
        |  "accountId": "$bobAccountId",
        |  "newState": "$${json-unit.ignore}",
        |  "notCreated": {"x": {"type": "invalidArguments", "description": "User nonexistuser@domain.tld does not exist"}},
        |  "notUpdated": {"$previousId": {
        |    "type": "invalidArguments",
        |    "description": "Multiple update keys resolve to the same delegate: '#x', '$previousId'"
        |  }}
        |}""".stripMargin)
    assertThatJson(response)
      .inPath("methodResponses[1][1].list")
      .isEqualTo(s"""[{"id": "$previousId", "sendAs": true}]""")
  }

  @Test
  def updateConflictShouldTakePrecedenceOverTheForbiddenAccess(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(andreUsername, bobUsername)
    val andreDelegationId = DelegationId.from(andreUsername, cedricUsername).serialize

    val response = bobRequestWithCreatedIds(s"""{"x": "$andreDelegationId"}""",
      s"""["Delegate/set", {
         |  "accountId": "$andreAccountId",
         |  "update": {
         |    "#x": {"sendAs": false},
         |    "$andreDelegationId": {"sendAs": false}
         |  }
         |}, "c1"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[0]")
      .isEqualTo(s"""[
        |  "error", {
        |    "type": "invalidArguments",
        |    "description": "Multiple update keys resolve to the same delegate: '#x', '$andreDelegationId'"
        |  }, "c1"
        |]""".stripMargin)
  }

  @Test
  def forbiddenAccessShouldIgnoreReferencesToCreationsOfTheSameCall(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(andreUsername, bobUsername)
    val andreDelegationId = DelegationId.from(andreUsername, cedricUsername).serialize

    val response = bobRequestWithCreatedIds(s"""{"x": "$andreDelegationId"}""",
      s"""["Delegate/set", {
         |  "accountId": "$andreAccountId",
         |  "create": {"x": {"username": "${cedricUsername.asString}"}},
         |  "update": {
         |    "#x": {"sendAs": false},
         |    "$andreDelegationId": {"sendAs": false}
         |  }
         |}, "c1"]""".stripMargin)

    assertThatJson(response)
      .inPath("methodResponses[0]")
      .isEqualTo(s"""[
        |  "error", {
        |    "type": "forbidden",
        |    "description": "Access to other accounts settings is forbidden"
        |  }, "c1"
        |]""".stripMargin)
    assertThat(server.getProbe(classOf[DelegationProbe]).getAuthorizedUsers(andreUsername).asJava)
      .containsExactly(bobUsername)
  }

  @Test
  def destroyShouldNotFollowACreationReferenceTwice(server: GuiceJamesServer): Unit = {
    val previousId = server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, andreUsername).serialize

    val response = bobRequestWithCreatedIds(s"""{"x": "#y", "y": "$previousId"}""",
      s"""["Delegate/set", {"accountId": "$bobAccountId", "destroy": ["#x"]}, "c1"]""")

    assertThatJson(response)
      .inPath("methodResponses[0][1]")
      .isEqualTo(s"""{
        |  "accountId": "$bobAccountId",
        |  "newState": "$${json-unit.ignore}",
        |  "notDestroyed": {"#y": {"type": "invalidArguments", "description": "$${json-unit.ignore}"}}
        |}""".stripMargin)
    assertThat(server.getProbe(classOf[DelegationProbe]).getAuthorizedUsers(bobUsername).asJava)
      .containsExactly(andreUsername)
  }

  @Test
  def destroyShouldResolveACreationReferenceOfMaximalLength(server: GuiceJamesServer): Unit = {
    val previousId = server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, andreUsername).serialize
    val creationId = "x" * 255

    val response = bobRequestWithCreatedIds(s"""{"$creationId": "$previousId"}""",
      s"""["Delegate/set", {"accountId": "$bobAccountId", "destroy": ["#$creationId"]}, "c1"]""")

    assertThatJson(response)
      .inPath("methodResponses[0][1]")
      .isEqualTo(s"""{
        |  "accountId": "$bobAccountId",
        |  "newState": "$${json-unit.ignore}",
        |  "destroyed": ["$previousId"]
        |}""".stripMargin)
    assertThat(server.getProbe(classOf[DelegationProbe]).getAuthorizedUsers(bobUsername).asJava)
      .isEmpty()
  }
}
