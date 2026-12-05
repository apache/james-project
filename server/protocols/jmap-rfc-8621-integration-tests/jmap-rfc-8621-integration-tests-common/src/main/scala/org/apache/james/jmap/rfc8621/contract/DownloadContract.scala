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

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

import com.google.common.hash.Hashing
import io.netty.handler.codec.http.HttpHeaderNames.ACCEPT
import io.restassured.RestAssured.{`given`, requestSpecification}
import org.apache.commons.io.IOUtils
import org.apache.http.HttpStatus.{SC_FORBIDDEN, SC_NOT_FOUND, SC_OK, SC_UNAUTHORIZED}
import org.apache.james.GuiceJamesServer
import org.apache.james.core.Username
import org.apache.james.jmap.http.UserCredential
import org.apache.james.jmap.rfc8621.contract.DownloadContract.TestContext
import org.apache.james.jmap.rfc8621.contract.Fixture.{ACCEPT_RFC8621_VERSION_HEADER, ALICE_ACCOUNT_ID, BOB_PASSWORD, DOMAIN, authScheme, baseRequestSpecBuilder}
import org.apache.james.mailbox.MessageManager.AppendCommand
import org.apache.james.mailbox.model.MailboxACL.Right
import org.apache.james.mailbox.model.{AttachmentId, MailboxACL, MailboxPath, MessageId}
import org.apache.james.mime4j.dom.Message
import org.apache.james.modules.{ACLProbeImpl, MailboxProbeImpl}
import org.apache.james.util.ClassLoaderUtils
import org.apache.james.utils.DataProbeImpl
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers
import org.hamcrest.Matchers.{containsString, equalTo}
import org.junit.jupiter.api.{BeforeEach, Test}
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

object DownloadContract {
  case class TestContext(bobUsername: Username, bobAccountId: String,
                         andreUsername: Username, andreAccountId: String,
                         cedricUsername: Username)
  val currentContext: AtomicReference[TestContext] = new AtomicReference[TestContext]()

  val accountId = "29883977c13473ae7cb7678ef767cbfbaffc8a44a6e463d971d23a65c1dc4af6"
}

trait DownloadContract {
  def bobUsername: Username = DownloadContract.currentContext.get().bobUsername
  def bobAccountId: String = DownloadContract.currentContext.get().bobAccountId
  def andreUsername: Username = DownloadContract.currentContext.get().andreUsername
  def andreAccountId: String = DownloadContract.currentContext.get().andreAccountId
  def cedricUsername: Username = DownloadContract.currentContext.get().cedricUsername

  @BeforeEach
  def setUp(server: GuiceJamesServer): Unit = {
    val uniqueSuffix = UUID.randomUUID().toString.replace("-", "").take(8)
    val bob = Username.fromLocalPartWithDomain(s"bob$uniqueSuffix", DOMAIN)
    val andre = Username.fromLocalPartWithDomain(s"andre$uniqueSuffix", DOMAIN)
    val cedric = Username.fromLocalPartWithDomain(s"cedric$uniqueSuffix", DOMAIN)
    DownloadContract.currentContext.set(TestContext(
      bobUsername = bob,
      bobAccountId = Hashing.sha256().hashString(bob.asString(), StandardCharsets.UTF_8).toString,
      andreUsername = andre,
      andreAccountId = Hashing.sha256().hashString(andre.asString(), StandardCharsets.UTF_8).toString,
      cedricUsername = cedric))

    server.getProbe(classOf[DataProbeImpl])
      .fluent
      .addDomain(DOMAIN.asString)
      .addUser(bob.asString, BOB_PASSWORD)
      .addUser(andre.asString, BOB_PASSWORD)
      .addUser(cedric.asString, BOB_PASSWORD)

    requestSpecification = baseRequestSpecBuilder(server)
      .setAuth(authScheme(UserCredential(bob, BOB_PASSWORD)))
      .build
  }

  def randomMessageId: MessageId

  @Test
  def downloadMessage(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId


    val response = `given`
        .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}")
    .`then`
      .statusCode(SC_OK)
      .contentType("message/rfc822")
      .header("cache-control", "private, immutable, max-age=31536000")
      .header("vary", "authorization")
      .extract
      .body
      .asString

    val expectedResponse: String = IOUtils.toString(ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml"),
      StandardCharsets.UTF_8)
    assertThat(new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8)))
      .hasContent(expectedResponse)
  }

  @Test
  def downloadMailboxAttachment(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val attachmentId: AttachmentId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessageRetrieveAppendResult(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageAttachments
      .get(1).getAttachmentId

    val response = `given`
        .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER).log().all()
    .when
      .get(s"/download/$bobAccountId/${attachmentId.getId()}")
    .`then`
      .statusCode(SC_OK)
      .contentType("application/vnd.ms-publisher; name=\"text2\"")
      .extract
      .body
      .asString

    assertThat(response)
      .isEqualTo("ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQDHs8bT4T/8QymbsiAjlD1MwNIXJr/WET6+9MmuTSIYWWU94csDn9WVMzRhaAbpfnSqIx8TdUtrN/ZzX2JetPSar/bU9nXAWeiC/jPFQ1qKH4GeDrYXRLKu4T8782OrGH8Jyror97TlNXhPrjdRLEB4bQqmmZhb3HwcD8a9XzfZqlm7GRWLo1WQMGt/NpQLC7jMf4fA6/+kjzsTspxwdgL74GJqPfOXOiwgLHX8CZ6/5RyTqhT6pD3MktSNWaz/zIHPNEqf5BY9CBM1TFR5w+6MDHo0gmiIsXFEJTPnfhBvHDhSjB1RI0KxUClyYrJ4fBlUVeKfnawoVcu7YvCqF4F5 quynhnn@linagora\n")
  }

  @Test
  def downloadMessageShouldFailWhenUnauthentified(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .auth().none()
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}")
    .`then`
      .statusCode(SC_UNAUTHORIZED)
      .header("WWW-Authenticate", "Basic realm=\"simple\", Bearer realm=\"JWT\"")
      .body("status", equalTo(401))
      .body("type", equalTo("about:blank"))
      .body("detail", equalTo("No valid authentication methods provided"))
  }

  @Test
  def downloadMessageShouldSucceedWhenAddedRightACL(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(andreUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(andreUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId
    server.getProbe(classOf[ACLProbeImpl])
      .replaceRights(path, bobUsername.asString(), new MailboxACL.Rfc4314Rights(Right.Read, Right.Lookup))

    val response = `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}")
    .`then`
      .statusCode(SC_OK)
      .contentType("message/rfc822")
      .extract
      .body
      .asString

    val expectedResponse: String = IOUtils.toString(ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml"),
      StandardCharsets.UTF_8)
    assertThat(new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8)))
      .hasContent(expectedResponse)
  }

  @Test
  def downloadingOtherPeopleMessageShouldFail(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(andreUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(andreUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}")
    .`then`
      .statusCode(SC_NOT_FOUND)
      .body("status", equalTo(404))
      .body("type", equalTo("about:blank"))
      .body("detail", equalTo("The resource could not be found"))
  }

  @Test
  def downloadingInOtherAccountsShouldFail(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$ALICE_ACCOUNT_ID/${messageId.serialize}")
    .`then`
      .statusCode(SC_FORBIDDEN)
      .body("status", equalTo(403))
      .body("type", equalTo("about:blank"))
      .body("detail", equalTo("You cannot download in others accounts"))
  }

  @Test
  def downloadPartShouldSucceedWhenAddedRightACL(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(andreUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(andreUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId
    server.getProbe(classOf[ACLProbeImpl])
      .replaceRights(path, bobUsername.asString(), new MailboxACL.Rfc4314Rights(Right.Read, Right.Lookup))

    val response = `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .contentType("text/plain")
      .extract
      .body
      .asString

    val expectedResponse: String =
      """-----BEGIN RSA PRIVATE KEY-----
        |MIIEogIBAAKCAQEAx7PG0+E//EMpm7IgI5Q9TMDSFya/1hE+vvTJrk0iGFllPeHL
        |A5/VlTM0YWgG6X50qiMfE3VLazf2c19iXrT0mq/21PZ1wFnogv4zxUNaih+Bng62
        |F0SyruE/O/Njqxh/Ccq6K/e05TV4T643USxAeG0KppmYW9x8HA/GvV832apZuxkV
        |i6NVkDBrfzaUCwu4zH+HwOv/pI87E7KccHYC++Biaj3
        |""".stripMargin
    assertThat(new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8)))
      .hasContent(expectedResponse)
  }

  @Test
  def downloadingOtherPeopleMessagePartShouldFail(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(andreUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(andreUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_NOT_FOUND)
      .body("status", equalTo(404))
      .body("type", equalTo("about:blank"))
      .body("detail", equalTo("The resource could not be found"))
  }

  @Test
  def downloadPart(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    val response = `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .contentType("text/plain")
      .extract
      .body
      .asString

    val expectedResponse: String =
      """-----BEGIN RSA PRIVATE KEY-----
        |MIIEogIBAAKCAQEAx7PG0+E//EMpm7IgI5Q9TMDSFya/1hE+vvTJrk0iGFllPeHL
        |A5/VlTM0YWgG6X50qiMfE3VLazf2c19iXrT0mq/21PZ1wFnogv4zxUNaih+Bng62
        |F0SyruE/O/Njqxh/Ccq6K/e05TV4T643USxAeG0KppmYW9x8HA/GvV832apZuxkV
        |i6NVkDBrfzaUCwu4zH+HwOv/pI87E7KccHYC++Biaj3
        |""".stripMargin
    assertThat(new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8)))
      .hasContent(expectedResponse)
  }

  @Test
  def userCanSpecifyContentTypeWhenDownloadingMessage(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .queryParam("type", "text/plain")
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}")
    .`then`
      .statusCode(SC_OK)
      .contentType("text/plain")
  }

  @Test
  def userCanSpecifyContentTypeWhenDownloadingPart(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .queryParam("type", "text/markdown")
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .contentType("text/markdown")
  }

  @Test
  def emptyContentTypeShouldFallBackToTheBlobContentType(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .queryParam("type", "")
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .contentType("text/plain")
  }

  @Test
  def emptyNameShouldBeDiscarded(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    val contentDisposition = `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .queryParam("name", "")
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .extract()
      .header("Content-Disposition")

    assertThat(contentDisposition).isNullOrEmpty()
  }

  @Test
  def downloadPartShouldDiscardNameWhenNotSuppliedByTheClient(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    val contentDisposition = `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .extract()
      .header("Content-Disposition")

    assertThat(contentDisposition).isNullOrEmpty()
  }

  @Test
  def downloadShouldNotLetTheBrowserRenderActiveContentInline(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .queryParam("type", "text/html")
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .contentType("text/html")
      .header("Content-Disposition", "attachment")
      .header("X-Content-Type-Options", "nosniff")
      .header("Content-Security-Policy", "sandbox")
  }

  @ParameterizedTest
  @ValueSource(strings = Array(",text/html", "text/plain,text/html", "text/plain, text/html;charset=utf-8", "application/rss+xml"))
  def downloadShouldNotRenderInlineTypesNotKnownToBePassive(contentType: String, server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .queryParam("type", contentType)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .header("Content-Disposition", "attachment")
  }

  @Test
  def downloadShouldRenderInlinePassiveTypesWithACommaInAQuotedParameter(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    val contentDisposition = `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .queryParam("type", "application/pdf; name=\"Scan 1,2.pdf\"")
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .extract()
      .header("Content-Disposition")

    assertThat(contentDisposition).isNullOrEmpty()
  }

  @Test
  def downloadShouldNotFailWhenTypeIsOnlySemicolons(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .queryParam("type", ";")
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
  }

  @Test
  def downloadShouldSandboxInlineContent(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .contentType("text/plain")
      .header("X-Content-Type-Options", "nosniff")
      .header("Content-Security-Policy", "sandbox")
  }

  @Test
  def userCanSpecifyNameWhenDownloadingPart(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .queryParam("name", "gabouzomeuh.txt")
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .header("Content-Disposition", containsString("filename=\"gabouzomeuh.txt\""))
  }

  @Test
  def downloadShouldEscapeQuotesAndBackslashesInTheFileName(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    val contentDisposition = `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .queryParam("name", "x\"; filename*=UTF-8''evil\\.html")
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .extract()
      .header("Content-Disposition")

    assertThat(contentDisposition).isEqualTo("attachment; filename=\"x\\\"; filename*=UTF-8''evil\\\\.html\"")
  }

  @Test
  def downloadShouldPercentEncodeNonAsciiFileNames(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .queryParam("name", "été.txt")
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .header("Content-Disposition", "attachment; filename=\"ete.txt\"; filename*=UTF-8''%C3%A9t%C3%A9.txt")
  }

  @Test
  def downloadMessageShouldDiscardNameWhenNotSuppliedByTheClient(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    val contentDisposition = `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}")
    .`then`
      .statusCode(SC_OK)
      .extract().header("Content-Disposition")

    assertThat(contentDisposition).isNullOrEmpty()
  }

  @Test
  def userCanSpecifyNameWhenDownloadingMessage(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
      .queryParam("name", "gabouzomeuh.eml")
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}")
    .`then`
      .statusCode(SC_OK)
      .header("Content-Disposition", containsString("filename=\"gabouzomeuh.eml\""))
  }

  @Test
  def downloadNotExistingPart(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_333")
    .`then`
      .statusCode(SC_NOT_FOUND)
      .body("status", equalTo(404))
      .body("type", equalTo("about:blank"))
      .body("detail", equalTo("The resource could not be found"))
  }

  @Test
  def downloadInvalidPart(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_invalid")
    .`then`
      .statusCode(SC_NOT_FOUND)
      .body("status", equalTo(404))
      .body("type", equalTo("about:blank"))
      .body("detail", equalTo("The resource could not be found"))
  }

  @Test
  def downloadWithInvalidId(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/invalid")
    .`then`
      .statusCode(SC_NOT_FOUND)
      .body("status", equalTo(404))
      .body("type", equalTo("about:blank"))
      .body("detail", equalTo("The resource could not be found"))
  }

  @Test
  def downloadWithNotFoundId(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${randomMessageId.serialize()}")
    .`then`
      .statusCode(SC_NOT_FOUND)
      .body("status", equalTo(404))
      .body("type", equalTo("about:blank"))
      .body("detail", equalTo("The resource could not be found"))
  }

  @Test
  def downloadPartWhenMessageNotFound(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${randomMessageId.serialize()}_3")
    .`then`
      .statusCode(SC_NOT_FOUND)
      .body("status", equalTo(404))
      .body("type", equalTo("about:blank"))
      .body("detail", equalTo("The resource could not be found"))
  }

  @Test
  def downloadPartWhenMultipart(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${randomMessageId.serialize()}_2")
    .`then`
      .statusCode(SC_NOT_FOUND)
      .body("status", equalTo(404))
      .body("type", equalTo("about:blank"))
      .body("detail", equalTo("The resource could not be found"))
  }

  @Test
  def downloadPartWhenTooMuchUnderscore(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/${messageId.serialize()}_3_3")
    .`then`
      .statusCode(SC_NOT_FOUND)
      .body("status", equalTo(404))
      .body("type", equalTo("about:blank"))
      .body("detail", equalTo("The resource could not be found"))
  }

  @Test
  def downloadMessageShouldSucceedWhenDelegatedAccount(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(andreUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(andreUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    server.getProbe(classOf[DataProbeImpl]).addAuthorizedUser(andreUsername, bobUsername)

    val response = `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/${andreAccountId}/${messageId.serialize()}")
    .`then`
      .statusCode(SC_OK)
      .contentType("message/rfc822")
      .extract
      .body
      .asString

    val expectedResponse: String = IOUtils.toString(ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml"),
      StandardCharsets.UTF_8)
    assertThat(new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8)))
      .hasContent(expectedResponse)
  }

  @Test
  def downloadMessageShouldFailWhenNotDelegatedAccount(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(andreUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(andreUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    server.getProbe(classOf[DataProbeImpl]).addAuthorizedUser(andreUsername, cedricUsername)

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/${andreAccountId}/${messageId.serialize()}")
    .`then`
      .statusCode(SC_FORBIDDEN)
      .body("status", equalTo(403))
      .body("type", equalTo("about:blank"))
      .body("detail", equalTo("You cannot download in others accounts"))
  }

  @Test
  def downloadPartMessageShouldSucceedWhenDelegatedAccount(server: GuiceJamesServer): Unit = {
    val path = MailboxPath.inbox(andreUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)
    val messageId: MessageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(andreUsername.asString, path, AppendCommand.from(
        ClassLoaderUtils.getSystemResourceAsSharedStream("eml/multipart_simple.eml")))
      .getMessageId

    server.getProbe(classOf[DataProbeImpl]).addAuthorizedUser(andreUsername, bobUsername)

    val response = `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/${andreAccountId}/${messageId.serialize()}_3")
    .`then`
      .statusCode(SC_OK)
      .contentType("text/plain")
    .extract
      .body
      .asString

    val expectedResponse: String =
      """-----BEGIN RSA PRIVATE KEY-----
        |MIIEogIBAAKCAQEAx7PG0+E//EMpm7IgI5Q9TMDSFya/1hE+vvTJrk0iGFllPeHL
        |A5/VlTM0YWgG6X50qiMfE3VLazf2c19iXrT0mq/21PZ1wFnogv4zxUNaih+Bng62
        |F0SyruE/O/Njqxh/Ccq6K/e05TV4T643USxAeG0KppmYW9x8HA/GvV832apZuxkV
        |i6NVkDBrfzaUCwu4zH+HwOv/pI87E7KccHYC++Biaj3
        |""".stripMargin
    assertThat(new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8)))
      .hasContent(expectedResponse)
  }

  @Test
  def downloadShouldFailWhenEmailPartInvalid(server: GuiceJamesServer): Unit = {
    val message: Message = Message.Builder
      .of
      .setSubject("test")
      .setBody("testmail", StandardCharsets.UTF_8)
      .build

    val path = MailboxPath.inbox(bobUsername)
    server.getProbe(classOf[MailboxProbeImpl]).createMailbox(path)

    val messageId = server.getProbe(classOf[MailboxProbeImpl])
      .appendMessage(bobUsername.asString(), path, AppendCommand.from(message))
      .getMessageId.serialize()

    val messageAndInvalidPart: String = messageId + "_"

    `given`
      .basePath("")
      .header(ACCEPT.toString, ACCEPT_RFC8621_VERSION_HEADER)
    .when
      .get(s"/download/$bobAccountId/$messageAndInvalidPart")
    .`then`
      .statusCode(404)
      .body(Matchers.containsString("The resource could not be found"))
  }
}
