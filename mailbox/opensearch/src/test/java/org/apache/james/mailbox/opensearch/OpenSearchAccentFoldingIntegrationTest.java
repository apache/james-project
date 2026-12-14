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


package org.apache.james.mailbox.opensearch;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.SearchQuery;
import org.apache.james.mime4j.codec.EncoderUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import reactor.core.publisher.Flux;

class OpenSearchAccentFoldingIntegrationTest extends OpenSearchIntegrationTest {
    record IndexedMessage(MessageManager messageManager, MessageUid uid) {
    }

    static Stream<Arguments> accentVariants() {
        return Stream.of(
            Arguments.of("Mélina", "melina"),
            Arguments.of("Melina", "mélina"),
            Arguments.of("Mélina", "mélina"),
            Arguments.of("Hélène", "helene"),
            Arguments.of("Hélène", "Helene"),
            Arguments.of("Noël", "noel"),
            Arguments.of("Noel", "noël"));
    }

    @Override
    protected OpenSearchMailboxConfiguration openSearchMailboxConfiguration() {
        return OpenSearchMailboxConfiguration.builder()
            .optimiseMoves(false)
            .textFuzzinessSearch(false)
            .accentFolding(true)
            .build();
    }

    @ParameterizedTest
    @MethodSource("accentVariants")
    void fromNameSearchShouldIgnoreAccents(String storedName, String searchedName) throws Exception {
        IndexedMessage indexed = indexInNewMailbox(eml(
            "From: " + encodedName(storedName + " Dupont") + " <md@example.com>\r\n" +
            "To: alice@example.com\r\n" +
            "Subject: neutral\r\n", "neutral"));

        assertThat(search(indexed, SearchQuery.address(SearchQuery.AddressType.From, searchedName)))
            .containsOnly(indexed.uid());
    }

    @ParameterizedTest
    @MethodSource("accentVariants")
    void toNameSearchShouldIgnoreAccents(String storedName, String searchedName) throws Exception {
        IndexedMessage indexed = indexInNewMailbox(eml(
            "From: alice@example.com\r\n" +
            "To: " + encodedName(storedName + " Dupont") + " <md@example.com>\r\n" +
            "Subject: neutral\r\n", "neutral"));

        assertThat(search(indexed, SearchQuery.address(SearchQuery.AddressType.To, searchedName)))
            .containsOnly(indexed.uid());
    }

    @ParameterizedTest
    @MethodSource("accentVariants")
    void ccNameSearchShouldIgnoreAccents(String storedName, String searchedName) throws Exception {
        IndexedMessage indexed = indexInNewMailbox(eml(
            "From: alice@example.com\r\n" +
            "Cc: " + encodedName(storedName + " Dupont") + " <md@example.com>\r\n" +
            "Subject: neutral\r\n", "neutral"));

        assertThat(search(indexed, SearchQuery.address(SearchQuery.AddressType.Cc, searchedName)))
            .containsOnly(indexed.uid());
    }

    @ParameterizedTest
    @MethodSource("accentVariants")
    void bccNameSearchShouldIgnoreAccents(String storedName, String searchedName) throws Exception {
        IndexedMessage indexed = indexInNewMailbox(eml(
            "From: alice@example.com\r\n" +
            "Bcc: " + encodedName(storedName + " Dupont") + " <md@example.com>\r\n" +
            "Subject: neutral\r\n", "neutral"));

        assertThat(search(indexed, SearchQuery.address(SearchQuery.AddressType.Bcc, searchedName)))
            .containsOnly(indexed.uid());
    }

    @ParameterizedTest
    @MethodSource("accentVariants")
    void subjectSearchShouldIgnoreAccents(String storedWord, String searchedWord) throws Exception {
        IndexedMessage indexed = indexInNewMailbox(eml(
            "From: alice@example.com\r\n" +
            "Subject: " + encodedText("Rendez-vous avec " + storedWord + " demain") + "\r\n",
            "neutral"));

        assertThat(search(indexed, SearchQuery.subject(searchedWord)))
            .containsOnly(indexed.uid());
    }

    @ParameterizedTest
    @MethodSource("accentVariants")
    void headerSearchShouldIgnoreAccents(String storedWord, String searchedWord) throws Exception {
        IndexedMessage indexed = indexInNewMailbox(eml(
            "From: alice@example.com\r\n" +
            "Subject: " + encodedText("Rendez-vous avec " + storedWord + " demain") + "\r\n",
            "neutral"));

        assertThat(search(indexed, SearchQuery.headerContains("Subject", searchedWord)))
            .containsOnly(indexed.uid());
    }

    @ParameterizedTest
    @MethodSource("accentVariants")
    void bodySearchShouldIgnoreAccents(String storedWord, String searchedWord) throws Exception {
        IndexedMessage indexed = indexInNewMailbox(eml(
            "From: alice@example.com\r\n" +
            "Subject: neutral\r\n",
            "Bonjour " + storedWord + ", à demain"));

        assertThat(search(indexed, SearchQuery.bodyContains(searchedWord)))
            .containsOnly(indexed.uid());
    }

    @ParameterizedTest
    @MethodSource("accentVariants")
    void textSearchShouldIgnoreAccents(String storedWord, String searchedWord) throws Exception {
        IndexedMessage indexed = indexInNewMailbox(eml(
            "From: alice@example.com\r\n" +
            "Subject: neutral\r\n",
            "Bonjour " + storedWord + ", à demain"));

        assertThat(search(indexed, SearchQuery.mailContains(searchedWord)))
            .containsOnly(indexed.uid());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mélina@exemple.fr", "melina@exemple.fr", "mélina", "melina"})
    void accentedAddressShouldBeSearchableWithAndWithoutAccents(String searchedAddress) throws Exception {
        IndexedMessage indexed = indexInNewMailbox(eml(
            "From: alice@example.com\r\n" +
            "To: mélina@exemple.fr\r\n" +
            "Subject: neutral\r\n", "neutral"));

        assertThat(search(indexed, SearchQuery.address(SearchQuery.AddressType.To, searchedAddress)))
            .containsOnly(indexed.uid());
    }

    @Test
    void addressWithoutAccentShouldBeSearchableWithAccents() throws Exception {
        IndexedMessage indexed = indexInNewMailbox(eml(
            "From: alice@example.com\r\n" +
            "To: melina@exemple.fr\r\n" +
            "Subject: neutral\r\n", "neutral"));

        assertThat(search(indexed, SearchQuery.address(SearchQuery.AddressType.To, "mélina")))
            .containsOnly(indexed.uid());
    }

    @Test
    void accentedEnglishStopWordShouldRemainSearchable() throws Exception {
        IndexedMessage indexed = indexInNewMailbox(eml(
            "From: alice@example.com\r\n" +
            "Subject: " + encodedText("Pause thé") + "\r\n",
            "neutral"));

        assertThat(search(indexed, SearchQuery.subject("thé")))
            .containsOnly(indexed.uid());
    }

    @Test
    void accentFoldingShouldNotMatchOtherWords() throws Exception {
        IndexedMessage indexed = indexInNewMailbox(eml(
            "From: " + encodedName("Mélina Dupont") + " <md@example.com>\r\n" +
            "Subject: neutral\r\n",
            "Bonjour Mélina"));

        assertThat(search(indexed, SearchQuery.mailContains("melanie")))
            .isEmpty();
    }

    private IndexedMessage indexInNewMailbox(String eml) throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, "accents" + UUID.randomUUID());
        MailboxId mailboxId = storeMailboxManager.createMailbox(mailboxPath, session).get();
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxId, session);
        MessageUid uid = messageManager.appendMessage(MessageManager.AppendCommand.builder().build(eml), session)
            .getId().getUid();

        awaitMessageCount(List.of(mailboxId), SearchQuery.matchAll(), 1);
        return new IndexedMessage(messageManager, uid);
    }

    private List<MessageUid> search(IndexedMessage indexedMessage, SearchQuery.Criterion criterion) throws Exception {
        return Flux.from(indexedMessage.messageManager().search(SearchQuery.of(criterion), session))
            .collectList()
            .block();
    }

    private static String encodedName(String name) {
        return EncoderUtil.encodeEncodedWord(name, EncoderUtil.Usage.WORD_ENTITY);
    }

    private static String encodedText(String text) {
        return EncoderUtil.encodeEncodedWord(text, EncoderUtil.Usage.TEXT_TOKEN);
    }

    private static String eml(String headers, String body) {
        return headers +
            "Content-Type: text/plain; charset=UTF-8\r\n" +
            "Content-Transfer-Encoding: 8bit\r\n" +
            "\r\n" +
            body + "\r\n";
    }
}
