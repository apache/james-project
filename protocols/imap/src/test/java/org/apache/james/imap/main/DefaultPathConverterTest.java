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

package org.apache.james.imap.main;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.Stream;

import org.apache.james.core.Username;
import org.apache.james.imap.encode.FakeImapSession;
import org.apache.james.mailbox.model.MailboxConstants;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.search.MailboxQuery;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

public class DefaultPathConverterTest {
    @Nested
    public class DotDelimiter extends TestBase {
        @Override
        public char folderDelimiter() {
            return MailboxConstants.MailboxFolderDelimiter.DOT.value;
        }
    }

    @Nested
    public class SlashDelimiter extends TestBase {
        @Override
        public char folderDelimiter() {
            return MailboxConstants.MailboxFolderDelimiter.SLASH.value;
        }
    }

    @Nested
    public class PipeDelimiter extends TestBase {
        @Override
        public char folderDelimiter() {
            return MailboxConstants.MailboxFolderDelimiter.PIPE.value;
        }
    }

    @Nested
    public class CommaDelimiter extends TestBase {
        @Override
        public char folderDelimiter() {
            return MailboxConstants.MailboxFolderDelimiter.COMMA.value;
        }
    }

    @Nested
    public class ColonDelimiter extends TestBase {
        @Override
        public char folderDelimiter() {
            return MailboxConstants.MailboxFolderDelimiter.COLON.value;
        }
    }

    @Nested
    public class SemicolonDelimiter extends TestBase {
        @Override
        public char folderDelimiter() {
            return MailboxConstants.MailboxFolderDelimiter.SEMICOLON.value;
        }
    }

    public abstract static class TestBase extends PathConverterBasicContract {
        private static final Username PATTERN_OWNER = Username.of("username3");
        private static final Username RELATIVE_PATTERN_OWNER = Username.of("rag");
        private static final List<Username> OWNERS = List.of(USERNAME, USERNAME2, PATTERN_OWNER, RELATIVE_PATTERN_OWNER);

        private final PathConverter pathConverter = PathConverter.Factory.DEFAULT.forSession(mailboxSession);

        @Override
        public PathConverter pathConverter() {
            return pathConverter;
        }

        static Stream<Arguments> referenceAndPatternCombinations() {
            record ReferenceTestCase(String reference, List<MailboxPath> expectedMatches) {
            }

            List<MailboxPath> allOwnersMatch = OWNERS.stream().map(owner -> MailboxPath.forUser(owner, "rag.baz")).toList();
            List<MailboxPath> personalMatch = List.of(MailboxPath.forUser(USERNAME, "rag.baz"));
            List<MailboxPath> personalChildMatch = List.of(MailboxPath.forUser(USERNAME, "foo.bar.rag.baz"));
            List<MailboxPath> userNamespaceMatch = List.of(MailboxPath.forUser(RELATIVE_PATTERN_OWNER, "baz"));
            List<MailboxPath> otherUserMatch = List.of(MailboxPath.forUser(USERNAME2, "rag.baz"));
            List<MailboxPath> otherUserChildMatch = List.of(MailboxPath.forUser(USERNAME2, "foo.bar.rag.baz"));
            List<MailboxPath> patternOwnerMatch = List.of(MailboxPath.forUser(PATTERN_OWNER, "rag.baz"));

            List<ReferenceTestCase> referenceTestCases = List.of(
                new ReferenceTestCase("", allOwnersMatch),
                new ReferenceTestCase("foo.bar", personalChildMatch),
                new ReferenceTestCase("foo.bar.", personalChildMatch),
                new ReferenceTestCase("foo.bar..", List.of()),
                new ReferenceTestCase("foo..bar.", List.of()),
                new ReferenceTestCase(".foo.bar", List.of()),
                new ReferenceTestCase(".foo.bar.", List.of()),
                new ReferenceTestCase("#private", personalMatch),
                new ReferenceTestCase("#private.", personalMatch),
                new ReferenceTestCase("#private.foo.bar", personalChildMatch),
                new ReferenceTestCase("#private.foo.bar.", personalChildMatch),
                new ReferenceTestCase("#private.foo.bar..", List.of()),
                new ReferenceTestCase("#private.foo..bar.", List.of()),
                new ReferenceTestCase("#user", userNamespaceMatch),
                new ReferenceTestCase("#user.", userNamespaceMatch),
                new ReferenceTestCase("#user.username2", otherUserMatch),
                new ReferenceTestCase("#user.username2.", otherUserMatch),
                new ReferenceTestCase("#user.username2.foo.bar", otherUserChildMatch),
                new ReferenceTestCase("#user.username2.foo.bar.", otherUserChildMatch));

            return referenceTestCases.stream().flatMap(testCase -> {
                String reference = testCase.reference();
                List<MailboxPath> relativeMatches = testCase.expectedMatches();
                return Stream.of(
                    Arguments.of(reference, "rag.baz", relativeMatches),
                    Arguments.of(reference, ".rag.baz", List.of()),
                    Arguments.of(reference, "..rag.baz", List.of()),
                    Arguments.of(reference, "#private.rag.baz", personalMatch),
                    Arguments.of(reference, "#user.username3.rag.baz", patternOwnerMatch));
            });
        }

        @ParameterizedTest
        @MethodSource("referenceAndPatternCombinations")
        void mailboxQueryShouldInterpretReferenceAndPattern(String reference, String pattern, List<MailboxPath> expected) {
            FakeImapSession session = new FakeImapSession();
            session.setMailboxSession(mailboxSession);
            MailboxQuery query = pathConverter().mailboxQuery(adjustToActiveFolderDelimiter(reference),
                adjustToActiveFolderDelimiter(pattern), session);

            List<MailboxPath> matches = OWNERS.stream()
                .flatMap(owner -> Stream.of("baz", "rag.baz", "foo.bar.rag.baz", "foo.barrag.baz", "foo.rag.baz", "foo.bar.#private.rag.baz")
                    .map(name -> MailboxPath.forUser(owner, adjustToActiveFolderDelimiter(name))))
                .filter(query::isPathMatch)
                .toList();

            assertThat(matches).containsExactlyInAnyOrderElementsOf(expected.stream()
                .map(path -> MailboxPath.forUser(path.getUser(), adjustToActiveFolderDelimiter(path.getName())))
                .toList());
        }

        @ParameterizedTest
        @ValueSource(strings = {"foo.bar", "foo.bar."})
        void mailboxQueryShouldKeepLeadingDelimiterBeforeNamespacePrefix(String reference) {
            FakeImapSession session = new FakeImapSession();
            session.setMailboxSession(mailboxSession);
            MailboxQuery query = pathConverter().mailboxQuery(adjustToActiveFolderDelimiter(reference),
                adjustToActiveFolderDelimiter(".#private.rag.baz"), session);

            assertThat(query.isPathMatch(MailboxPath.forUser(USERNAME, adjustToActiveFolderDelimiter("foo.bar.#private.rag.baz")))).isFalse();
            assertThat(query.isPathMatch(MailboxPath.forUser(USERNAME, adjustToActiveFolderDelimiter("rag.baz")))).isFalse();
        }

        @ParameterizedTest
        @ValueSource(strings = {"*scope", "s*cope", "scope*", "%scope", "s%cope", "scope%"})
        void mailboxQueryShouldTreatReferenceWildcardsLiterally(String reference) {
            FakeImapSession session = new FakeImapSession();
            session.setMailboxSession(mailboxSession);
            MailboxQuery query = pathConverter().mailboxQuery(reference, "rag", session);

            assertThat(query.isPathMatch(MailboxPath.forUser(USERNAME, reference + folderDelimiter() + "rag"))).isTrue();
            assertThat(query.isPathMatch(MailboxPath.forUser(USERNAME, "scope" + folderDelimiter() + "rag"))).isFalse();
        }

        @Nested
        public class WithEmail extends PathConverterBasicContract.WithEmail {
            private final PathConverter pathConverter = PathConverter.Factory.DEFAULT.forSession(mailboxWithEmailSession);

            @Override
            public PathConverter pathConverter() {
                return pathConverter;
            }
        }
    }
}
