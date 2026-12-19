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

import java.net.{ProtocolException, URI}
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

import com.google.common.hash.Hashing
import io.netty.buffer.Unpooled
import io.netty.handler.codec.http.websocketx.{ContinuationWebSocketFrame, TextWebSocketFrame, WebSocketFrame => NettyWebSocketFrame}
import net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson
import org.apache.james.GuiceJamesServer
import org.apache.james.core.Username
import org.apache.james.jmap.JmapGuiceProbe
import org.apache.james.jmap.api.change.State
import org.apache.james.jmap.api.model.AccountId
import org.apache.james.jmap.core.{PushState, UuidState}
import org.apache.james.jmap.rfc8621.contract.Fixture._
import org.apache.james.jmap.rfc8621.contract.WebSocketContract.TestContext
import org.apache.james.jmap.rfc8621.contract.probe.DelegationProbe
import org.apache.james.mailbox.MessageManager.AppendCommand
import org.apache.james.mailbox.model.MailboxACL.Right
import org.apache.james.mailbox.model.{MailboxACL, MailboxPath}
import org.apache.james.mime4j.dom.Message
import org.apache.james.modules.protocols.SmtpGuiceProbe
import org.apache.james.modules.{ACLProbeImpl, MailboxProbeImpl}
import org.apache.james.utils.{DataProbeImpl, SMTPMessageSender, SpoolerProbe}
import org.assertj.core.api.Assertions.{assertThat, assertThatThrownBy}
import org.awaitility.Awaitility
import org.awaitility.Durations.ONE_HUNDRED_MILLISECONDS
import org.awaitility.core.ConditionFactory
import org.junit.jupiter.api.{BeforeEach, Test, Timeout}
import play.api.libs.json.{JsString, Json}
import reactor.core.publisher.{Flux, Mono, Sinks}
import reactor.core.scala.publisher.SMono
import reactor.core.scheduler.Schedulers
import reactor.netty.http.client.{HttpClient, WebsocketClientSpec}
import reactor.netty.http.websocket.{WebsocketInbound, WebsocketOutbound}
import sttp.capabilities.WebSockets
import sttp.client3.monad.IdMonad
import sttp.client3.okhttp.OkHttpSyncBackend
import sttp.client3.{Identity, RequestT, SttpBackend, asWebSocket, basicRequest}
import sttp.model.Uri
import sttp.monad.MonadError
import sttp.ws.{WebSocket, WebSocketFrame}

import scala.jdk.CollectionConverters._
import scala.util.Try

object WebSocketContract {
  case class TestContext(bobUsername: Username, bobAccountId: String,
                         andreUsername: Username,
                         davidUsername: Username, davidAccountId: String)
  val currentContext: AtomicReference[TestContext] = new AtomicReference[TestContext]()
}

trait WebSocketContract {
  def bobUsername: Username = WebSocketContract.currentContext.get().bobUsername
  def bobAccountId: String = WebSocketContract.currentContext.get().bobAccountId
  def andreUsername: Username = WebSocketContract.currentContext.get().andreUsername
  def davidUsername: Username = WebSocketContract.currentContext.get().davidUsername
  def davidAccountId: String = WebSocketContract.currentContext.get().davidAccountId

  private lazy val awaitAtMostTenSeconds: ConditionFactory = Awaitility.`with`
    .pollInterval(ONE_HUNDRED_MILLISECONDS)
    .and.`with`.pollDelay(ONE_HUNDRED_MILLISECONDS)
    .await
    .atMost(10, TimeUnit.SECONDS)
  private lazy val backend: SttpBackend[Identity, WebSockets] = OkHttpSyncBackend()
  private lazy implicit val monadError: MonadError[Identity] = IdMonad

  @BeforeEach
  def setUp(server: GuiceJamesServer): Unit = {
    val uniqueSuffix = UUID.randomUUID().toString.replace("-", "").take(8)
    val bob = Username.fromLocalPartWithDomain(s"bob$uniqueSuffix", DOMAIN)
    val andre = Username.fromLocalPartWithDomain(s"andre$uniqueSuffix", DOMAIN)
    val david = Username.fromLocalPartWithDomain(s"david$uniqueSuffix", DOMAIN)
    WebSocketContract.currentContext.set(TestContext(
      bobUsername = bob,
      bobAccountId = Hashing.sha256().hashString(bob.asString(), StandardCharsets.UTF_8).toString,
      andreUsername = andre,
      davidUsername = david,
      davidAccountId = Hashing.sha256().hashString(david.asString(), StandardCharsets.UTF_8).toString))

    server.getProbe(classOf[DataProbeImpl])
      .fluent()
      .addDomain(DOMAIN.asString())
      .addUser(andre.asString(), ANDRE_PASSWORD)
      .addUser(bob.asString(), BOB_PASSWORD)
      .addUser(david.asString(), "secret")
  }

  @Test
  @Timeout(180)
  def apiRequestsShouldBeProcessed(server: GuiceJamesServer): Unit = {
    val response: Either[String, String] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, String] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "Request",
                |  "id": "req-36",
                |  "using": [ "urn:ietf:params:jmap:core"],
                |  "methodCalls": [
                |    [
                |      "Core/echo",
                |      {
                |        "arg1": "arg1data",
                |        "arg2": "arg2data"
                |      },
                |      "c1"
                |    ]
                |  ]
                |}""".stripMargin))

            ws.receive().asPayload
        })
        .send(backend)
        .body

    assertThatJson(response.toOption.get)
      .isEqualTo("""{
                   |  "@type":"Response",
                   |  "requestId":"req-36",
                   |  "sessionState":"2c9f1b12-b35a-43e6-9af2-0106fb53a943",
                   |  "methodResponses":[
                   |    ["Core/echo",
                   |      {
                   |        "arg1":"arg1data",
                   |        "arg2":"arg2data"
                   |      },"c1"]
                   |  ]
                   |}
                   |""".stripMargin)
  }

  @Test
  @Timeout(180)
  def shouldReturnSecWebSocketProtocolHttpHeader(server: GuiceJamesServer): Unit = {
    val subProtocolResponseHeader: String =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, String] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "Request",
                |  "id": "req-36",
                |  "using": [ "urn:ietf:params:jmap:core"],
                |  "methodCalls": [
                |    [
                |      "Core/echo",
                |      {
                |        "arg1": "arg1data",
                |        "arg2": "arg2data"
                |      },
                |      "c1"
                |    ]
                |  ]
                |}""".stripMargin))

            ws.receive().asPayload
        })
        .send(backend)
        .header("Sec-WebSocket-Protocol")
        .get

    assertThat(subProtocolResponseHeader).isEqualTo("jmap")
  }

  @Test
  @Timeout(180)
  def executingSeveralAPICallsShouldBePossible(server: GuiceJamesServer): Unit = {
    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            List({
              ws.send(WebSocketFrame.text(
                """{
                  |  "@type": "Request",
                  |  "id": "req-36",
                  |  "using": [ "urn:ietf:params:jmap:core"],
                  |  "methodCalls": [
                  |    [
                  |      "Core/echo",
                  |      {
                  |        "arg1": "1",
                  |        "arg2": "arg2data"
                  |      },
                  |      "c1"
                  |    ]
                  |  ]
                  |}""".stripMargin))
              ws.receive().asPayload
            }, {
              Thread.sleep(200)

              ws.send(WebSocketFrame.text(
                """{
                  |  "@type": "Request",
                  |  "id": "req-36",
                  |  "using": [ "urn:ietf:params:jmap:core"],
                  |  "methodCalls": [
                  |    [
                  |      "Core/echo",
                  |      {
                  |        "arg1": "2",
                  |        "arg2": "arg2data"
                  |      },
                  |      "c1"
                  |    ]
                  |  ]
                  |}""".stripMargin))

              ws.receive().asPayload
            })
        })
        .send(backend)
        .body

    assertThat(response.toOption.get.asJava)
      .hasSize(2)
  }

  @Test
  @Timeout(180)
  def nonJsonPayloadShouldTriggerError(server: GuiceJamesServer): Unit = {
    val response: Either[String, String] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, String] {
          ws =>
            ws.send(WebSocketFrame.text("The quick brown fox"))

            ws.receive().asPayload
        })
        .send(backend)
        .body

    assertThatJson(response.toOption.get)
      .whenIgnoringPaths("detail")
      .isEqualTo("""{
                   |  "status":400,
                   |  "detail":"The request was successfully parsed as JSON but did not match the type signature of the Request object: List((,List(JsonValidationError(List(Unrecognized token 'The': was expecting (JSON String, Number, Array, Object or token 'null', 'true' or 'false')\n at [Source: (String)\"The quick brown fox\"; line: 1, column: 4]),ArraySeq()))))",
                   |  "type":"urn:ietf:params:jmap:error:notRequest",
                   |  "requestId":null,
                   |  "@type":"RequestError"
                   |}""".stripMargin)

    assertThatJson(response.toOption.get)
      .node("detail")
      .isString.contains("The request was successfully parsed as JSON but did not match the type signature of the Request object")
  }

  @Test
  @Timeout(180)
  def requestsThatAreNotValidUTF8ShouldBeRejected(server: GuiceJamesServer): Unit = {
    val responses: List[String] = sendFrames(server,
      List(textFrame(echo("\"arg\":\"caf\u00e9 x\"").getBytes(StandardCharsets.ISO_8859_1))),
      List(textFrame(echo("\"caf\u00e9 x\":\"arg\"").getBytes(StandardCharsets.ISO_8859_1))),
      List(textFrame(echo("\"arg\":\"caf\u00e9 x\"").getBytes(StandardCharsets.UTF_8))))

    assertThat(responses.asJava).hasSize(3)
    responses.take(2).foreach(response => assertThatJson(response)
      .whenIgnoringPaths("detail")
      .isEqualTo("""{
                   |  "status":400,
                   |  "detail":"",
                   |  "type":"urn:ietf:params:jmap:error:notJSON",
                   |  "requestId":null,
                   |  "@type":"RequestError"
                   |}""".stripMargin))
    assertThatJson(responses(2))
      .node("methodResponses")
      .isEqualTo("""[["Core/echo",{"arg":"caf\u00e9 x"},"c1"]]""")
  }

  @Test
  @Timeout(180)
  def requestSplitWithinACharacterShouldBeProcessed(server: GuiceJamesServer): Unit = {
    val request: Array[Byte] = echo("\"arg\":\"caf\u00e9 x\"").getBytes(StandardCharsets.UTF_8)
    val (beginning, end) = request.splitAt(request.indexOf(0xC3.toByte) + 1)

    val responses: List[String] = sendFrames(server, List(
      new TextWebSocketFrame(false, 0, Unpooled.wrappedBuffer(beginning)),
      new ContinuationWebSocketFrame(true, 0, Unpooled.wrappedBuffer(end))))

    assertThatJson(responses.head)
      .node("methodResponses")
      .isEqualTo("""[["Core/echo",{"arg":"caf\u00e9 x"},"c1"]]""")
  }

  private def echo(arguments: String): String =
    s"""{"@type":"Request","id":"req-36","using":["urn:ietf:params:jmap:core"],"methodCalls":[["Core/echo",{$arguments},"c1"]]}"""

  private def textFrame(content: Array[Byte]): NettyWebSocketFrame = new TextWebSocketFrame(Unpooled.wrappedBuffer(content))

  // Sends each message once the previous one is answered. Unlike sttp, Netty allows to send any bytes within a text frame.
  private def sendFrames(server: GuiceJamesServer, messages: List[NettyWebSocketFrame]*): List[String] = {
    val frames: Sinks.Many[NettyWebSocketFrame] = Sinks.many().unicast().onBackpressureBuffer()
    val remainingMessages: Iterator[List[NettyWebSocketFrame]] = messages.iterator
    def sendNextMessage(): Unit =
      if (remainingMessages.hasNext) {
        remainingMessages.next().foreach(frame => frames.tryEmitNext(frame))
      } else {
        frames.tryEmitComplete()
      }
    sendNextMessage()

    HttpClient.create()
      .headers(headers => headers
        .add("Authorization", s"Basic ${toBase64(s"${bobUsername.asString}:$BOB_PASSWORD")}")
        .add("Accept", ACCEPT_RFC8621_VERSION_HEADER))
      .websocket(WebsocketClientSpec.builder.protocols("jmap").build)
      .uri(s"ws://127.0.0.1:${server.getProbe(classOf[JmapGuiceProbe]).getJmapPort.getValue}/jmap/ws")
      .handle[String]((in: WebsocketInbound, out: WebsocketOutbound) => Flux.merge(
        in.receive().asString()
          .doOnNext(_ => sendNextMessage())
          .take(messages.size),
        out.sendObject(frames.asFlux()).`then`().`then`(Mono.empty[String]())))
      .collectList()
      .block(java.time.Duration.ofSeconds(60))
      .asScala
      .toList
  }

  @Test
  @Timeout(180)
  def handshakeShouldBeAuthenticated(server: GuiceJamesServer): Unit = {
    assertThatThrownBy(() =>
      unauthenticatedRequest(server)
        .response(asWebSocket[Identity, String] {
          ws =>
            ws.send(WebSocketFrame.text("The quick brown fox"))

          ws.receive().asPayload
      })
      .send(backend)
      .body)
      .hasRootCause(new ProtocolException("Expected HTTP 101 response but was '401 Unauthorized'"))
  }

  @Test
  @Timeout(180)
  def noTypeFieldShouldTriggerError(server: GuiceJamesServer): Unit = {
    val response: Either[String, String] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, String] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "id": "req-36",
                |  "using": [ "urn:ietf:params:jmap:core"],
                |  "methodCalls": [
                |    [
                |      "Core/echo",
                |      {
                |        "arg1": "arg1data",
                |        "arg2": "arg2data"
                |      },
                |      "c1"
                |    ]
                |  ]
                |}""".stripMargin))

            ws.receive().asPayload
        })
        .send(backend)
        .body

    assertThatJson(response.toOption.get)
      .isEqualTo("""{
                   |  "status":400,
                   |  "detail":"The request was successfully parsed as JSON but did not match the type signature of the Request object: List((,List(JsonValidationError(List(Missing @type field on a webSocket inbound message),ArraySeq()))))",
                   |  "type":"urn:ietf:params:jmap:error:notRequest",
                   |  "requestId":null,
                   |  "@type":"RequestError"
                   |}""".stripMargin)
  }

  @Test
  @Timeout(180)
  def badTypeFieldShouldTriggerError(server: GuiceJamesServer): Unit = {
    val response: Either[String, String] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, String] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": 42,
                |  "id": "req-36",
                |  "using": [ "urn:ietf:params:jmap:core"],
                |  "methodCalls": [
                |    [
                |      "Core/echo",
                |      {
                |        "arg1": "arg1data",
                |        "arg2": "arg2data"
                |      },
                |      "c1"
                |    ]
                |  ]
                |}""".stripMargin))

            ws.receive().asPayload
        })
        .send(backend)
        .body

    assertThatJson(response.toOption.get)
      .isEqualTo("""{
                   |  "status":400,
                   |  "detail":"The request was successfully parsed as JSON but did not match the type signature of the Request object: List((,List(JsonValidationError(List(Invalid @type field on a webSocket inbound message: expecting a JsString, got 42),ArraySeq()))))",
                   |  "type":"urn:ietf:params:jmap:error:notRequest",
                   |  "requestId":null,
                   |  "@type":"RequestError"
                   |}""".stripMargin)
  }

  @Test
  @Timeout(180)
  def unknownTypeFieldShouldTriggerError(server: GuiceJamesServer): Unit = {
    val response: Either[String, String] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, String] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "unknown",
                |  "id": "req-36",
                |  "using": [ "urn:ietf:params:jmap:core"],
                |  "methodCalls": [
                |    [
                |      "Core/echo",
                |      {
                |        "arg1": "arg1data",
                |        "arg2": "arg2data"
                |      },
                |      "c1"
                |    ]
                |  ]
                |}""".stripMargin))

            ws.receive().asPayload
        })
        .send(backend)
        .body

    assertThatJson(response.toOption.get)
      .isEqualTo("""{
                   |  "status":400,
                   |  "detail":"The request was successfully parsed as JSON but did not match the type signature of the Request object: List((,List(JsonValidationError(List(Unknown @type field on a webSocket inbound message: unknown),ArraySeq()))))",
                   |  "type":"urn:ietf:params:jmap:error:notRequest",
                   |  "requestId":null,
                   |  "@type":"RequestError"
                   |}""".stripMargin)
  }

  @Test
  @Timeout(180)
  def clientSendingARespondTypeFieldShouldTriggerError(server: GuiceJamesServer): Unit = {
    val response: Either[String, String] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, String] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "Response",
                |  "id": "req-36",
                |  "using": [ "urn:ietf:params:jmap:core"],
                |  "methodCalls": [
                |    [
                |      "Core/echo",
                |      {
                |        "arg1": "arg1data",
                |        "arg2": "arg2data"
                |      },
                |      "c1"
                |    ]
                |  ]
                |}""".stripMargin))

            ws.receive().asPayload
        })
        .send(backend)
        .body

    assertThatJson(response.toOption.get)
      .isEqualTo("""{
                   |  "status":400,
                   |  "detail":"The request was successfully parsed as JSON but did not match the type signature of the Request object: List((,List(JsonValidationError(List(Unknown @type field on a webSocket inbound message: Response),ArraySeq()))))",
                   |  "type":"urn:ietf:params:jmap:error:notRequest",
                   |  "requestId":null,
                   |  "@type":"RequestError"
                   |}""".stripMargin)
  }

  @Test
  @Timeout(180)
  def requestLevelErrorShouldReturnAPIError(server: GuiceJamesServer): Unit = {
    val response: Either[String, String] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, String] {
          ws =>
            ws.send(WebSocketFrame.text(
              s"""{
                |  "@type": "Request",
                |  "using": [
                |    "urn:ietf:params:jmap:core",
                |    "urn:ietf:params:jmap:mail"],
                |  "methodCalls": [[
                |      "Mailbox/get",
                |      {
                |        "accountId": "$bobAccountId",
                |        "properties": ["invalidProperty"]
                |      },
                |      "c1"]]
                |}""".stripMargin))

            ws.receive().asPayload
        })
        .send(backend)
        .body

    assertThatJson(response.toOption.get)
      .isEqualTo("""{
                   |  "@type": "Response",
                   |  "requestId": null,
                   |  "sessionState": "2c9f1b12-b35a-43e6-9af2-0106fb53a943",
                   |  "methodResponses": [["error",{"type":"invalidArguments","description":"The following properties [invalidProperty] do not exist."},"c1"]]
                   |}""".stripMargin)
  }

  @Test
  @Timeout(180)
  def pushEnableRequestsShouldBeProcessed(server: GuiceJamesServer): Unit = {
    val bobPath = MailboxPath.inbox(bobUsername)
    val accountId: AccountId = AccountId.fromUsername(bobUsername)
    val mailboxId = server.getProbe(classOf[MailboxProbeImpl]).createMailbox(bobPath)

    Thread.sleep(100)

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["Mailbox", "Email"]
                |}""".stripMargin))

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              s"""{
                 |  "@type": "Request",
                 |  "id": "req-36",
                 |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                 |  "methodCalls": [
                 |    ["Email/set", {
                 |      "accountId": "$bobAccountId",
                 |      "create": {
                 |        "aaaaaa":{
                 |          "mailboxIds": {
                 |             "${mailboxId.serialize}": true
                 |          }
                 |        }
                 |      }
                 |    }, "c1"]]
                 |}""".stripMargin))

            List(
              ws.receive().asPayload,
              ws.receive().asPayload)
        })
        .send(backend)
        .body

    Thread.sleep(100)

    val jmapGuiceProbe: JmapGuiceProbe = server.getProbe(classOf[JmapGuiceProbe])
    val emailState: State = jmapGuiceProbe.getLatestEmailState(accountId)
    val mailboxState: State = jmapGuiceProbe.getLatestMailboxState(accountId)

    val globalState: String = PushState.fromOption(Some(UuidState.fromJava(mailboxState)), Some(UuidState.fromJava(emailState))).get.value
    val stateChange: String = s"""{"@type":"StateChange","changed":{"$bobAccountId":{"Email":"${emailState.getValue}","Mailbox":"${mailboxState.getValue}"}},"pushState":"$globalState"}""".stripMargin

    assertThat(response.toOption.get.asJava)
      .hasSize(2) // state change notification + API response
      .contains(stateChange)
  }

  @Test
  @Timeout(180)
  def moveShouldGenerateSingleStateChange(server: GuiceJamesServer): Unit = {
    val bobPath = MailboxPath.inbox(bobUsername)
    val accountId: AccountId = AccountId.fromUsername(bobUsername)
    val mailboxId = server.getProbe(classOf[MailboxProbeImpl]).createMailbox(bobPath)
    val mailboxId2 = server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.forUser(bobUsername, "abc"))

    Thread.sleep(100)

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["Mailbox", "Email"]
                |}""".stripMargin))

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              s"""{
                 |  "@type": "Request",
                 |  "id": "req-36",
                 |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                 |  "methodCalls": [
                 |    ["Email/set", {
                 |      "accountId": "$bobAccountId",
                 |      "create": {
                 |        "aaaaaa":{
                 |          "mailboxIds": {
                 |             "${mailboxId.serialize}": true
                 |          }
                 |        }
                 |      }
                 |    }, "c1"],
                 |    ["Email/set", {
                 |      "accountId": "$bobAccountId",
                 |      "update": {
                 |        "#aaaaaa":{
                 |          "mailboxIds": {
                 |             "${mailboxId2.serialize}": true
                 |          }
                 |        }
                 |      }
                 |    }, "c2"]]
                 |}""".stripMargin))

            val payload1 = ws.receive().asPayload
            val payload2 = ws.receive().asPayload
            val payload3 = ws.receive().asPayload
            List(
              payload1,
              payload2,
              payload3)
        })
        .send(backend)
        .body

    Thread.sleep(1000)

    val jmapGuiceProbe: JmapGuiceProbe = server.getProbe(classOf[JmapGuiceProbe])
    val emailState: State = jmapGuiceProbe.getLatestEmailState(accountId)
    val mailboxState: State = jmapGuiceProbe.getLatestMailboxState(accountId)

    val globalState: String = PushState.fromOption(Some(UuidState.fromJava(mailboxState)), Some(UuidState.fromJava(emailState))).get.value
    val stateChange: String = s"""{"@type":"StateChange","changed":{"$bobAccountId":{"Email":"${emailState.getValue}","Mailbox":"${mailboxState.getValue}"}},"pushState":"$globalState"}""".stripMargin

    assertThat(response.toOption.get.asJava)
      .hasSize(3) // (create) state change notification + (update) state change notification + API response
      .contains(stateChange)
  }

  @Test
  @Timeout(180)
  def bulkMoveWithNonContiguousUidsShouldGenerateSingleStateChange(server: GuiceJamesServer): Unit = {
    // Moving N emails with non-contiguous UIDs (gap in the UID sequence) should
    // still produce only ONE state change, not one per UID range.
    val bobPath = MailboxPath.inbox(bobUsername)
    val accountId: AccountId = AccountId.fromUsername(bobUsername)
    val mailboxProbe = server.getProbe(classOf[MailboxProbeImpl])
    val mailboxId = mailboxProbe.createMailbox(bobPath)
    val mailboxId2 = mailboxProbe.createMailbox(MailboxPath.forUser(bobUsername, "destination"))

    // Append 5 messages (UIDs will be 1, 2, 3, 4, 5)
    val message1 = mailboxProbe.appendMessage(bobUsername.asString(), bobPath, AppendCommand.from(Message.Builder.of().setSubject("test1").setBody("body1", StandardCharsets.UTF_8).build()))
    val message2 = mailboxProbe.appendMessage(bobUsername.asString(), bobPath, AppendCommand.from(Message.Builder.of().setSubject("test2").setBody("body2", StandardCharsets.UTF_8).build()))
    mailboxProbe.appendMessage(bobUsername.asString(), bobPath, AppendCommand.from(Message.Builder.of().setSubject("test3").setBody("body3", StandardCharsets.UTF_8).build())) // UID 3 intentionally NOT moved
    val message4 = mailboxProbe.appendMessage(bobUsername.asString(), bobPath, AppendCommand.from(Message.Builder.of().setSubject("test4").setBody("body4", StandardCharsets.UTF_8).build()))
    val message5 = mailboxProbe.appendMessage(bobUsername.asString(), bobPath, AppendCommand.from(Message.Builder.of().setSubject("test5").setBody("body5", StandardCharsets.UTF_8).build()))

    // Move messages 1, 2, 4, 5 — skipping UID 3 — producing 2 UID ranges: [1,2] and [4,5]
    val messageId1 = message1.getMessageId.serialize()
    val messageId2 = message2.getMessageId.serialize()
    val messageId4 = message4.getMessageId.serialize()
    val messageId5 = message5.getMessageId.serialize()

    Thread.sleep(100)

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["Mailbox", "Email"]
                |}""".stripMargin))

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              s"""{
                 |  "@type": "Request",
                 |  "id": "req-bulk-move",
                 |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                 |  "methodCalls": [
                 |    ["Email/set", {
                 |      "accountId": "$bobAccountId",
                 |      "update": {
                 |        "$messageId1": {"mailboxIds": {"${mailboxId2.serialize}": true}},
                 |        "$messageId2": {"mailboxIds": {"${mailboxId2.serialize}": true}},
                 |        "$messageId4": {"mailboxIds": {"${mailboxId2.serialize}": true}},
                 |        "$messageId5": {"mailboxIds": {"${mailboxId2.serialize}": true}}
                 |      }
                 |    }, "c1"]]
                 |}""".stripMargin))

            // Expect: 1 API response + 1 state change (not 2 state changes for 2 UID ranges)
            val payload1 = ws.receive().asPayload
            val payload2 = ws.receive().asPayload
            List(payload1, payload2)
        })
        .send(backend)
        .body

    Thread.sleep(1000)

    val jmapGuiceProbe: JmapGuiceProbe = server.getProbe(classOf[JmapGuiceProbe])
    val emailState: State = jmapGuiceProbe.getLatestEmailState(accountId)
    val mailboxState: State = jmapGuiceProbe.getLatestMailboxState(accountId)

    val globalState: String = PushState.fromOption(Some(UuidState.fromJava(mailboxState)), Some(UuidState.fromJava(emailState))).get.value
    val stateChange: String = s"""{"@type":"StateChange","changed":{"$bobAccountId":{"Email":"${emailState.getValue}","Mailbox":"${mailboxState.getValue}"}},"pushState":"$globalState"}""".stripMargin

    assertThat(response.toOption.get.asJava)
      .hasSize(2) // 1 state change notification + 1 API response (not 2 state changes)
      .contains(stateChange)
  }

  @Test
  @Timeout(180)
  def bulkFlagUpdateWithNonContiguousUidsShouldGenerateSingleStateChange(server: GuiceJamesServer): Unit = {
    // Flagging N emails with non-contiguous UIDs (gap in the UID sequence) should
    // still produce only ONE state change, not one per UID range.
    // The optimization path (updateFlagsByRange) is triggered when sameUpdate && singleMailbox && size > RANGE_THRESHOLD (3).
    val bobPath = MailboxPath.inbox(bobUsername)
    val accountId: AccountId = AccountId.fromUsername(bobUsername)
    val mailboxProbe = server.getProbe(classOf[MailboxProbeImpl])
    mailboxProbe.createMailbox(bobPath)

    // Append 5 messages (UIDs will be 1, 2, 3, 4, 5)
    val message1 = mailboxProbe.appendMessage(bobUsername.asString(), bobPath, AppendCommand.from(Message.Builder.of().setSubject("test1").setBody("body1", StandardCharsets.UTF_8).build()))
    val message2 = mailboxProbe.appendMessage(bobUsername.asString(), bobPath, AppendCommand.from(Message.Builder.of().setSubject("test2").setBody("body2", StandardCharsets.UTF_8).build()))
    mailboxProbe.appendMessage(bobUsername.asString(), bobPath, AppendCommand.from(Message.Builder.of().setSubject("test3").setBody("body3", StandardCharsets.UTF_8).build())) // UID 3 intentionally NOT flagged
    val message4 = mailboxProbe.appendMessage(bobUsername.asString(), bobPath, AppendCommand.from(Message.Builder.of().setSubject("test4").setBody("body4", StandardCharsets.UTF_8).build()))
    val message5 = mailboxProbe.appendMessage(bobUsername.asString(), bobPath, AppendCommand.from(Message.Builder.of().setSubject("test5").setBody("body5", StandardCharsets.UTF_8).build()))

    // Flag messages 1, 2, 4, 5 — skipping UID 3 — producing 2 UID ranges: [1,2] and [4,5]
    val messageId1 = message1.getMessageId.serialize()
    val messageId2 = message2.getMessageId.serialize()
    val messageId4 = message4.getMessageId.serialize()
    val messageId5 = message5.getMessageId.serialize()

    Thread.sleep(100)

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["Mailbox", "Email"]
                |}""".stripMargin))

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              s"""{
                 |  "@type": "Request",
                 |  "id": "req-bulk-flag",
                 |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                 |  "methodCalls": [
                 |    ["Email/set", {
                 |      "accountId": "$bobAccountId",
                 |      "update": {
                 |        "$messageId1": {"keywords/$$seen": true},
                 |        "$messageId2": {"keywords/$$seen": true},
                 |        "$messageId4": {"keywords/$$seen": true},
                 |        "$messageId5": {"keywords/$$seen": true}
                 |      }
                 |    }, "c1"]]
                 |}""".stripMargin))

            // Expect: 1 API response + 1 state change (not 2 state changes for 2 UID ranges)
            val payload1 = ws.receive().asPayload
            val payload2 = ws.receive().asPayload
            List(payload1, payload2)
        })
        .send(backend)
        .body

    Thread.sleep(1000)

    val jmapGuiceProbe: JmapGuiceProbe = server.getProbe(classOf[JmapGuiceProbe])
    val emailState: State = jmapGuiceProbe.getLatestEmailState(accountId)
    val mailboxState: State = jmapGuiceProbe.getLatestMailboxState(accountId)

    val globalState: String = PushState.fromOption(Some(UuidState.fromJava(mailboxState)), Some(UuidState.fromJava(emailState))).get.value
    val stateChange: String = s"""{"@type":"StateChange","changed":{"$bobAccountId":{"Email":"${emailState.getValue}","Mailbox":"${mailboxState.getValue}"}},"pushState":"$globalState"}""".stripMargin

    assertThat(response.toOption.get.asJava)
      .hasSize(2) // 1 state change notification + 1 API response (not 2 state changes)
      .contains(stateChange)
  }

  @Test
  @Timeout(180)
  def shouldPushChangesToDelegatedUser(server: GuiceJamesServer): Unit = {
    val davidPath = MailboxPath.inbox(davidUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(davidPath)

    // davidUsername delegates bobUsername to access his account
    server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(davidUsername, bobUsername)

    Thread.sleep(100)

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["EmailDelivery"]
                |}""".stripMargin))

            Thread.sleep(100)

            // davidUsername has a new mail therefore EmailDelivery change
            sendEmailTo(server, davidUsername)

            List(
              ws.receive().asPayload)
        })
        .send(backend)
        .body

    Thread.sleep(100)

    // Bob should receive davidUsername's EmailDelivery state change
    assertThat(response.toOption.get.asJava)
      .hasSize(1)

    assertThatJson(response.toOption.get.asJava.get(0))
      .isEqualTo(s"""{"@type":"StateChange","changed":{"$davidAccountId":{"EmailDelivery":"$${json-unit.ignore}"}},"pushState":"$${json-unit.ignore}"}""".stripMargin)
  }

  @Test
  @Timeout(180)
  def ownerUserShouldStillReceiveHisChangesWhenHeDelegatesHisAccountToOtherUsers(server: GuiceJamesServer): Unit = {
    val bobPath = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(bobPath)

    // bobUsername delegates davidUsername to access his account
    server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(bobUsername, davidUsername)

    Thread.sleep(100)

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["EmailDelivery"]
                |}""".stripMargin))

            Thread.sleep(100)

            // bobUsername has a new mail therefore EmailDelivery change
            sendEmailTo(server, bobUsername)

            List(
              ws.receive().asPayload)
        })
        .send(backend)
        .body

    Thread.sleep(100)

    // Bob should receive his EmailDelivery state change
    assertThat(response.toOption.get.asJava)
      .hasSize(1)

    assertThatJson(response.toOption.get.asJava.get(0))
      .isEqualTo(s"""{"@type":"StateChange","changed":{"$bobAccountId":{"EmailDelivery":"$${json-unit.ignore}"}},"pushState":"$${json-unit.ignore}"}""".stripMargin)
  }

  @Test
  @Timeout(180)
  def bobShouldReceiveHisChangesAndHisDelegatedAccountChanges(server: GuiceJamesServer): Unit = {
    val davidPath = MailboxPath.inbox(davidUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(davidPath)

    // davidUsername delegates bobUsername to access his account
    server.getProbe(classOf[DelegationProbe]).addAuthorizedUser(davidUsername, bobUsername)

    Thread.sleep(100)

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["EmailDelivery"]
                |}""".stripMargin))

            Thread.sleep(100)

            sendEmailTo(server, davidUsername)
            sendEmailTo(server, bobUsername)
            sendEmailTo(server, davidUsername)
            sendEmailTo(server, bobUsername)

            List(
              ws.receive().asPayload,
              ws.receive().asPayload,
              ws.receive().asPayload,
              ws.receive().asPayload)
        })
        .send(backend)
        .body

    Thread.sleep(100)

    // Bob should receive davidUsername's change and his changes
    assertThat(response.toOption.get.asJava)
      .hasSize(4)
    assertThatJson(response.toOption.get.asJava.get(0))
      .isEqualTo(s"""{"@type":"StateChange","changed":{"$davidAccountId":{"EmailDelivery":"$${json-unit.ignore}"}},"pushState":"$${json-unit.ignore}"}""".stripMargin)
    assertThatJson(response.toOption.get.asJava.get(1))
      .isEqualTo(s"""{"@type":"StateChange","changed":{"$bobAccountId":{"EmailDelivery":"$${json-unit.ignore}"}},"pushState":"$${json-unit.ignore}"}""".stripMargin)
    assertThatJson(response.toOption.get.asJava.get(2))
      .isEqualTo(s"""{"@type":"StateChange","changed":{"$davidAccountId":{"EmailDelivery":"$${json-unit.ignore}"}},"pushState":"$${json-unit.ignore}"}""".stripMargin)
    assertThatJson(response.toOption.get.asJava.get(1))
      .isEqualTo(s"""{"@type":"StateChange","changed":{"$bobAccountId":{"EmailDelivery":"$${json-unit.ignore}"}},"pushState":"$${json-unit.ignore}"}""".stripMargin)
  }

  @Test
  @Timeout(180)
  def mixingPushAndResponsesShouldBeSupported(server: GuiceJamesServer): Unit = {
    val bobPath = MailboxPath.inbox(bobUsername)
    val mailboxId = server.getProbe(classOf[MailboxProbeImpl]).createMailbox(bobPath)

    Thread.sleep(100)

    def createEmail(ws: WebSocket[Identity]): Identity[Unit] = ws.send(WebSocketFrame.text(
        s"""{
           |  "@type": "Request",
           |  "id": "req-36",
           |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
           |  "methodCalls": [
           |    ["Email/set", {
           |      "accountId": "$bobAccountId",
           |      "create": {
           |        "aaaaaa":{
           |          "mailboxIds": {
           |             "${mailboxId.serialize}": true
           |          }
           |        }
           |      }
           |    }, "c1"]]
           |}""".stripMargin))

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["Mailbox", "Email"]
                |}""".stripMargin))
            Thread.sleep(100)
            createEmail(ws)
            createEmail(ws)
            createEmail(ws)
            createEmail(ws)
            createEmail(ws)

            List.range(0, 10)
              .map(i => ws.receive().asPayload)
        })
        .send(backend)
        .body

    // 5 changes, each one generate one response, one state change
    assertThat(response.toOption.get.asJava).hasSize(10)
  }

  @Test
  @Timeout(180)
  def pushShouldHandleVacationResponses(server: GuiceJamesServer): Unit = {
    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["VacationResponse"]
                |}""".stripMargin))

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              s"""{
                 |  "@type": "Request",
                 |  "id": "req-36",
                 |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail", "urn:ietf:params:jmap:vacationresponse"],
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
                 |    }, "c1"]]
                 |}""".stripMargin))

            List(
              ws.receive().asPayload,
              ws.receive().asPayload)
        })
        .send(backend)
        .body

    assertThat(response.toOption.get.asJava).hasSize(2) // vacation notification + API response
    assertThat(response.toOption.get.filter(s => s.contains(""""@type":"StateChange"""")).asJava)
      .hasSize(1)
      .allMatch(s => s.contains("VacationResponse"))
  }

  @Test
  @Timeout(180)
  // For client compatibility purposes
  def specifiedUnHandledDataTypesShouldNotBeRejected(server: GuiceJamesServer): Unit = {
    val bobPath = MailboxPath.inbox(bobUsername)
    val accountId: AccountId = AccountId.fromUsername(bobUsername)
    val mailboxId = server.getProbe(classOf[MailboxProbeImpl]).createMailbox(bobPath)

    Thread.sleep(100)

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["Mailbox", "Email", "VacationResponse", "Thread", "Identity", "EmailSubmission", "EmailDelivery"]
                |}""".stripMargin))

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              s"""{
                 |  "@type": "Request",
                 |  "id": "req-36",
                 |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                 |  "methodCalls": [
                 |    ["Email/set", {
                 |      "accountId": "$bobAccountId",
                 |      "create": {
                 |        "aaaaaa":{
                 |          "mailboxIds": {
                 |             "${mailboxId.serialize}": true
                 |          }
                 |        }
                 |      }
                 |    }, "c1"]]
                 |}""".stripMargin))

            List(
              ws.receive().asPayload,
              ws.receive().asPayload)
        })
        .send(backend)
        .body

    Thread.sleep(100)

    val jmapGuiceProbe: JmapGuiceProbe = server.getProbe(classOf[JmapGuiceProbe])
    val mailboxState: State = jmapGuiceProbe.getLatestMailboxState(accountId)
    val emailState: State = jmapGuiceProbe.getLatestEmailState(accountId)

    val globalState: String = PushState.fromOption(Some(UuidState.fromJava(mailboxState)), Some(UuidState.fromJava(emailState))).get.value
    val stateChange: String = s"""{"@type":"StateChange","changed":{"$bobAccountId":{"Email":"${emailState.getValue}","Mailbox":"${mailboxState.getValue}"}},"pushState":"$globalState"}""".stripMargin

    assertThat(response.toOption.get.asJava)
      .hasSize(2) // state change notification + API response
      .contains(stateChange)
  }

  @Test
  @Timeout(180)
  // For client compatibility purposes
  def emailDeliveryShouldNotIncludeFlagUpdatesAndDeletes(server: GuiceJamesServer): Unit = {
    val bobPath = MailboxPath.inbox(bobUsername)
    val mailboxId = server.getProbe(classOf[MailboxProbeImpl]).createMailbox(bobPath)

    Thread.sleep(100)

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              s"""{
                 |  "@type": "Request",
                 |  "id": "req-36",
                 |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                 |  "methodCalls": [
                 |    ["Email/set", {
                 |      "accountId": "$bobAccountId",
                 |      "create": {
                 |        "aaaaaa":{
                 |          "mailboxIds": {
                 |             "${mailboxId.serialize}": true
                 |          }
                 |        }
                 |      }
                 |    }, "c1"]]
                 |}""".stripMargin))

            val responseAsJson = Json.parse(ws.receive().asPayload)
              .\("methodResponses")
              .\(0).\(1)
              .\("created")
              .\("aaaaaa")

            val messageId = responseAsJson
              .\("id")
              .get.asInstanceOf[JsString].value

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["Mailbox", "Email", "VacationResponse", "Thread", "Identity", "EmailSubmission", "EmailDelivery"]
                |}""".stripMargin))

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              s"""{
                 |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                 |  "@type": "Request",
                 |  "methodCalls": [
                 |    ["Email/set", {
                 |      "accountId": "$bobAccountId",
                 |      "update": {
                 |        "$messageId":{
                 |          "keywords": {
                 |             "music": true
                 |          }
                 |        }
                 |      }
                 |    }, "c1"]]
                 |}""".stripMargin))

            val stateChange1 = ws.receive().asPayload
            val response1 = ws.receive().asPayload

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              s"""{
                 |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                 |  "@type": "Request",
                 |  "methodCalls": [
                 |    ["Email/set", {
                 |      "accountId": "$bobAccountId",
                 |      "destroy": ["$messageId"]
                 |    }, "c1"]]
                 |}""".stripMargin))

            Thread.sleep(100)

            val stateChange2 = ws.receive().asPayload
            val response2 = ws.receive().asPayload

            List(response1, response2, stateChange1, stateChange2)
        })
        .send(backend)
        .body

    assertThat(response.toOption.get.asJava)
      .hasSize(4) // update flags response + email state change notif + destroy response + email state change notif + mailbox state change notif (count)
    assertThat(response.toOption.get.filter(s => s.startsWith("{\"@type\":\"StateChange\"")).asJava)
      .hasSize(2)
      .noneMatch(s => s.contains("EmailDelivery"))
  }

  @Test
  @Timeout(180)
  def dataTypesShouldDefaultToAll(server: GuiceJamesServer): Unit = {
    val bobPath = MailboxPath.inbox(bobUsername)
    val accountId: AccountId = AccountId.fromUsername(bobUsername)
    val mailboxId = server.getProbe(classOf[MailboxProbeImpl]).createMailbox(bobPath)

    Thread.sleep(100)

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": null
                |}""".stripMargin))

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              s"""{
                 |  "@type": "Request",
                 |  "id": "req-36",
                 |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                 |  "methodCalls": [
                 |    ["Email/set", {
                 |      "accountId": "$bobAccountId",
                 |      "create": {
                 |        "aaaaaa":{
                 |          "mailboxIds": {
                 |             "${mailboxId.serialize}": true
                 |          }
                 |        }
                 |      }
                 |    }, "c1"]]
                 |}""".stripMargin))

            List(
              ws.receive().asPayload,
              ws.receive().asPayload)
        })
        .send(backend)
        .body

    Thread.sleep(100)

    val jmapGuiceProbe: JmapGuiceProbe = server.getProbe(classOf[JmapGuiceProbe])
    val emailState: State = jmapGuiceProbe.getLatestEmailState(accountId)
    val mailboxState: State = jmapGuiceProbe.getLatestMailboxState(accountId)

    val globalState: String = PushState.fromOption(Some(UuidState.fromJava(mailboxState)), Some(UuidState.fromJava(emailState))).get.value
    val stateChange: String = s"""{"@type":"StateChange","changed":{"$bobAccountId":{"Email":"${emailState.getValue}","Mailbox":"${mailboxState.getValue}"}},"pushState":"$globalState"}""".stripMargin

    assertThat(response.toOption.get.asJava)
      .hasSize(2) // state change notification + API response
      .contains(stateChange)
  }

  @Test
  @Timeout(180)
  def shouldPushEmailDeliveryChangeWhenUserReceivesEmail(server: GuiceJamesServer): Unit = {
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": null
                |}""".stripMargin))

            Thread.sleep(100)

            // Andre send mail to Bob
            sendEmailTo(server, bobUsername)

            List(
              ws.receive().asPayload)
        })
        .send(backend)
        .body

    // Bob should receive EmailDelivery state change
    assertThat(response.toOption.get.asJava)
      .hasSize(1) // state change notification
      .allMatch(s => s.contains("EmailDelivery"))
  }

  @Test
  @Timeout(180)
  def shouldNotPushEmailDeliveryChangeWhenCreateDraftMail(server: GuiceJamesServer): Unit = {
    val mailboxId = server.getProbe(classOf[MailboxProbeImpl]).createMailbox(MailboxPath.inbox(bobUsername))

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": null
                |}""".stripMargin))

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              s"""{
                 |  "@type": "Request",
                 |  "id": "req-36",
                 |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                 |  "methodCalls": [
                 |    ["Email/set", {
                 |      "accountId": "$bobAccountId",
                 |      "create": {
                 |        "aaaaaa":{
                 |          "mailboxIds": {
                 |             "${mailboxId.serialize}": true
                 |          }
                 |        }
                 |      }
                 |    }, "c1"]]
                 |}""".stripMargin))

            List(
              ws.receive().asPayload,
              ws.receive().asPayload)
        })
        .send(backend)
        .body

    assertThat(response.toOption.get.asJava)
      .hasSize(2) // state change notification + API response
      .noneMatch(s => s.contains("EmailDelivery"))
  }

  @Test
  @Timeout(180)
  def pushEnableShouldUpdatePreviousSubscriptions(server: GuiceJamesServer): Unit = {
    val bobPath = MailboxPath.inbox(bobUsername)
    val mailboxId = server.getProbe(classOf[MailboxProbeImpl]).createMailbox(bobPath)
    val accountId: AccountId = AccountId.fromUsername(bobUsername)
    Thread.sleep(100)

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["Mailbox", "Email"]
                |}""".stripMargin))

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["Mailbox"]
                |}""".stripMargin))

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              s"""{
                 |  "@type": "Request",
                 |  "id": "req-36",
                 |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                 |  "methodCalls": [
                 |    ["Email/set", {
                 |      "accountId": "$bobAccountId",
                 |      "create": {
                 |        "aaaaaa":{
                 |          "mailboxIds": {
                 |             "${mailboxId.serialize}": true
                 |          }
                 |        }
                 |      }
                 |    }, "c1"]]
                 |}""".stripMargin))

            List(ws.receive().asPayload,
            ws.receive().asPayload)
        })
        .send(backend)
        .body

    Thread.sleep(100)
    val jmapGuiceProbe: JmapGuiceProbe = server.getProbe(classOf[JmapGuiceProbe])
    val emailState: State = jmapGuiceProbe.getLatestEmailState(accountId)
    val mailboxState: State = jmapGuiceProbe.getLatestMailboxState(accountId)

    val globalState: String = PushState.fromOption(Some(UuidState.fromJava(mailboxState)), Some(UuidState.fromJava(emailState))).get.value
    val mailboxStateChange: String = s"""{"@type":"StateChange","changed":{"$bobAccountId":{"Mailbox":"${mailboxState.getValue}"}},"pushState":"$globalState"}"""

    assertThat(response.toOption.get.asJava)
      .hasSize(2) // Method response + Mailbox state change, no Email notification
      .contains(mailboxStateChange)
  }

  @Test
  @Timeout(180)
  def pushShouldSupportDelegation(server: GuiceJamesServer): Unit = {
    val mailboxProbe: MailboxProbeImpl = server.getProbe(classOf[MailboxProbeImpl])
    val andrePath = MailboxPath.inbox(andreUsername)
    mailboxProbe.createMailbox(andrePath)

    server.getProbe(classOf[ACLProbeImpl])
      .replaceRights(andrePath, bobUsername.asString, new MailboxACL.Rfc4314Rights(Right.Lookup, Right.Read))

    Thread.sleep(100)

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["Mailbox", "Email"]
                |}""".stripMargin))

            Thread.sleep(100)

            val message: Message = Message.Builder
              .of
              .setSubject("test")
              .setBody("testmail", StandardCharsets.UTF_8)
              .build
            mailboxProbe.appendMessage(andreUsername.asString(), andrePath, AppendCommand.from(message))

            Thread.sleep(100)

            List(ws.receive().asPayload)
        })
        .send(backend)
        .body

    Thread.sleep(100)

    val jmapGuiceProbe: JmapGuiceProbe = server.getProbe(classOf[JmapGuiceProbe])
    val accountId: AccountId = AccountId.fromUsername(bobUsername)
    val emailState: State = jmapGuiceProbe.getLatestEmailStateWithDelegation(accountId)
    val mailboxState: State = jmapGuiceProbe.getLatestMailboxStateWithDelegation(accountId)

    val globalState: String = PushState.fromOption(Some(UuidState.fromJava(mailboxState)), Some(UuidState.fromJava(emailState))).get.value
    val stateChange: String = s"""{"@type":"StateChange","changed":{"$bobAccountId":{"Email":"${emailState.getValue}","Mailbox":"${mailboxState.getValue}"}},"pushState":"$globalState"}""".stripMargin

    assertThat(response.toOption.get.asJava)
      .hasSize(1)
      .contains(stateChange)
  }

  @Test
  @Timeout(180)
  def pushCancelRequestsShouldDisableNotification(server: GuiceJamesServer): Unit = {
    val bobPath = MailboxPath.inbox(bobUsername)
    val accountId: AccountId = AccountId.fromUsername(bobUsername)
    val mailboxId = server.getProbe(classOf[MailboxProbeImpl]).createMailbox(bobPath)

    Thread.sleep(100)

    val response: Either[String, List[String]] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, List[String]] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["Mailbox", "Email"]
                |}""".stripMargin))

            Thread.sleep(100)

                ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushDisable"
                |}""".stripMargin))

            Thread.sleep(100)

            ws.send(WebSocketFrame.text(
              s"""{
                 |  "@type": "Request",
                 |  "id": "req-36",
                 |  "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
                 |  "methodCalls": [
                 |    ["Email/set", {
                 |      "accountId": "$bobAccountId",
                 |      "create": {
                 |        "aaaaaa":{
                 |          "mailboxIds": {
                 |             "${mailboxId.serialize}": true
                 |          }
                 |        }
                 |      }
                 |    }, "c1"]]
                 |}""".stripMargin))

            val response = ws.receive().asPayload

            val maybeNotification: String = Try(SMono.fromCallable(() =>
            ws.receive().asPayload)
              .subscribeOn(Schedulers.newSingle("test"))
              .block(scala.concurrent.duration.Duration.fromNanos(100000000)))
              .fold(e => "No notification received", s => s)

            List(response, maybeNotification)
        })
        .send(backend)
        .body

    Thread.sleep(100)
    val jmapGuiceProbe: JmapGuiceProbe = server.getProbe(classOf[JmapGuiceProbe])
    val emailState: String = jmapGuiceProbe.getLatestEmailState(accountId).getValue.toString
    val mailboxState: String = jmapGuiceProbe.getLatestMailboxState(accountId).getValue.toString

    val mailboxStateChange: String = s"""{"@type":"StateChange","changed":{"$bobAccountId":{"Mailbox":"$mailboxState"}}}"""
    val emailStateChange: String = s"""{"@type":"StateChange","changed":{"$bobAccountId":{"Email":"$emailState"}}}"""

    assertThat(response.toOption.get.asJava)
        .hasSize(2) // Email create response + no notification message
        .contains("No notification received")
        .doesNotContain(mailboxStateChange, emailStateChange)
  }

  @Test
  @Timeout(180)
  def pushCancelRequestAsFirstMessageShouldBeProcessedNormally(server: GuiceJamesServer): Unit = {
    Thread.sleep(100)

    authenticatedRequest(server)
      .response(asWebSocket[Identity, Unit] {
        ws =>
          ws.send(WebSocketFrame.text(
            """{
              |  "@type": "WebSocketPushDisable"
              |}""".stripMargin))

          Thread.sleep(100)

          assertThat(ws.isOpen()).isTrue
      })
      .send(backend)
      .body
  }

  @Test
  @Timeout(180)
  def pushEnableRequestWithPushStateShouldReturnServerState(server: GuiceJamesServer): Unit = {
    val bobPath = MailboxPath.inbox(bobUsername)
    val accountId: AccountId = AccountId.fromUsername(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(bobPath)

    Thread.sleep(100)

    val response: Either[String, String] =
      authenticatedRequest(server)
        .response(asWebSocket[Identity, String] {
          ws =>
            ws.send(WebSocketFrame.text(
              """{
                |  "@type": "WebSocketPushEnable",
                |  "dataTypes": ["Mailbox", "Email"],
                |  "pushState": "aaa"
                |}""".stripMargin))

            Thread.sleep(100)

            ws.receive().asPayload})
        .send(backend)
        .body

    Thread.sleep(100)

    val jmapGuiceProbe: JmapGuiceProbe = server.getProbe(classOf[JmapGuiceProbe])
    val emailState: State = jmapGuiceProbe.getLatestEmailState(accountId)
    val mailboxState: State = jmapGuiceProbe.getLatestMailboxState(accountId)
    val globalState: PushState = PushState.from(UuidState(mailboxState.getValue), UuidState(emailState.getValue))
    val pushEnableResponse: String = s"""{"@type":"StateChange","changed":{"$bobAccountId":{"Mailbox":"${mailboxState.getValue}","Email":"${emailState.getValue}"}},"pushState":"${globalState.value}"}"""

    assertThat(response.toOption.get)
      .isEqualTo(pushEnableResponse)
  }

  private def authenticatedRequest(server: GuiceJamesServer): RequestT[Identity, Either[String, String], Any] = {
    val port = server.getProbe(classOf[JmapGuiceProbe])
      .getJmapPort
      .getValue

    basicRequest.get(Uri.apply(new URI(s"ws://127.0.0.1:$port/jmap/ws")))
      .header("Authorization", s"Basic ${toBase64(s"${bobUsername.asString}:$BOB_PASSWORD")}")
      .header("Accept", ACCEPT_RFC8621_VERSION_HEADER)
  }

  private def unauthenticatedRequest(server: GuiceJamesServer): RequestT[Identity, Either[String, String], Any] = {
    val port = server.getProbe(classOf[JmapGuiceProbe])
      .getJmapPort
      .getValue

    basicRequest.get(Uri.apply(new URI(s"ws://127.0.0.1:$port/jmap/ws")))
      .header("Accept", ACCEPT_RFC8621_VERSION_HEADER)
  }

  private def sendEmailTo(server: GuiceJamesServer, recipient: Username): Unit = {
    val smtpMessageSender: SMTPMessageSender = new SMTPMessageSender(DOMAIN.asString())
    smtpMessageSender.connect("127.0.0.1", server.getProbe(classOf[SmtpGuiceProbe]).getSmtpPort)
      .authenticate(andreUsername.asString, ANDRE_PASSWORD)
      .sendMessage(andreUsername.asString, recipient.asString())
    smtpMessageSender.close()

    awaitAtMostTenSeconds.until(() => server.getProbe(classOf[SpoolerProbe]).processingFinished())
  }
}
