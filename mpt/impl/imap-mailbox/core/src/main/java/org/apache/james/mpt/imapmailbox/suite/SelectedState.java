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

package org.apache.james.mpt.imapmailbox.suite;

import java.util.Locale;

import org.apache.james.core.Username;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mpt.api.ImapHostSystem;
import org.apache.james.mpt.imapmailbox.ImapTestConstants;
import org.apache.james.mpt.imapmailbox.suite.base.BasicImapCommands;
import org.apache.james.mpt.script.ImapScriptedTestProtocol;
import org.apache.james.mpt.script.SimpleScriptedTestProtocol;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public abstract class SelectedState implements ImapTestConstants {
    private static final Username OTHER_USER_NAME = Username.of("Boby");
    private static final String OTHER_USER_PASSWORD = "password";

    protected abstract ImapHostSystem createImapHostSystem();
    
    private ImapHostSystem system;
    private SimpleScriptedTestProtocol simpleScriptedTestProtocol;

    @BeforeEach
    public void setUp() throws Exception {
        system = createImapHostSystem();
        simpleScriptedTestProtocol = new SimpleScriptedTestProtocol("/org/apache/james/imap/scripts/", system)
                .withUser(USER, PASSWORD)
                .withLocale(Locale.US);
        BasicImapCommands.welcome(simpleScriptedTestProtocol);
        BasicImapCommands.authenticate(simpleScriptedTestProtocol);
        BasicImapCommands.prepareMailbox(simpleScriptedTestProtocol);
    }
    
    @Test
    public void testReplace() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("Replace");
    }

    @Test
    public void testReplaceUtf8() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("ReplaceUtf8");
    }

    @Test
    public void replaceShouldNotRemoveOtherMessagesWhenTheMessageIsUnknown() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("ReplaceUnknownMessage");
    }

    @Test
    public void uidReplaceShouldNotRemoveTheReplacementWhenItIsAssignedTheRequestedUid() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("ReplaceNextUid");
    }

    @Test
    public void replaceInASharedMailboxShouldBeRejectedWithoutDeleteMessagesRight() throws Exception {
        sharedMailboxScriptedTestProtocol("lrswipe")
            .run("ReplaceSharedMailboxWithoutDeleteMessagesRight");
    }

    @Test
    public void replaceInASharedMailboxShouldSucceedWithDeleteMessagesRight() throws Exception {
        sharedMailboxScriptedTestProtocol("lrswipte")
            .run("ReplaceSharedMailboxWithDeleteMessagesRight");
    }

    @Test
    public void replaceInASharedMailboxShouldBeRejectedWithoutPerformExpungeRight() throws Exception {
        sharedMailboxScriptedTestProtocol("lrswipt")
            .run("ReplaceSharedMailboxWithoutPerformExpungeRight");
    }

    @Test
    public void replaceShouldBeRejectedInAMailboxSelectedByExamine() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("ReplaceExaminedMailbox");
    }

    @Test
    public void moveFromASharedMailboxShouldBeRejectedWithoutDeleteMessagesRight() throws Exception {
        sharedMailboxScriptedTestProtocol("lrswipe")
            .run("MoveSharedMailboxWithoutDeleteMessagesRight");
    }

    @Test
    public void moveFromASharedMailboxShouldSucceedWithDeleteMessagesRight() throws Exception {
        sharedMailboxScriptedTestProtocol("lrswipte")
            .run("MoveSharedMailboxWithDeleteMessagesRight");
    }

    private ImapScriptedTestProtocol sharedMailboxScriptedTestProtocol(String rights) throws Exception {
        ImapScriptedTestProtocol scriptedTestProtocol = new ImapScriptedTestProtocol("/org/apache/james/imap/scripts/", system)
            .withUser(USER, PASSWORD)
            .withUser(OTHER_USER_NAME, OTHER_USER_PASSWORD);
        BasicImapCommands.welcome(scriptedTestProtocol);
        BasicImapCommands.authenticate(scriptedTestProtocol);

        MailboxPath sharedMailbox = MailboxPath.forUser(OTHER_USER_NAME, "sharedMailbox");
        return scriptedTestProtocol
            .withFilledMailbox(sharedMailbox)
            .withRights(sharedMailbox, USER, MailboxACL.Rfc4314Rights.fromSerializedRfc4314Rights(rights))
            .withLocale(Locale.US);
    }

    @Test
    public void testCheckUS() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("Check");
    }

    @Test
    public void testExpungeUS() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("Expunge");
    }

    @Test
    public void testSearchUS() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("Search");
    }

    @Test
    public void testFetchSingleMessageUS() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("FetchSingleMessage");
    }

    @Test
    public void testFetchMultipleMessagesUS() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("FetchMultipleMessages");
    }

    @Test
    public void testFetchPeekUS() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("FetchPeek");
    }

    @Test
    public void testStoreUS() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("Store");
    }

    @Test
    public void testCopyUS() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("Copy");
    }

    @Test
    public void testUidUS() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("Uid");
    }

    @Test
    public void testCheckITALY() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.ITALY)
            .run("Check");
    }

    @Test
    public void testExpungeITALY() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.ITALY)
            .run("Expunge");
    }

    @Test
    public void testSearchITALY() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.ITALY)
            .run("Search");
    }

    @Test
    public void testFetchSingleMessageITALY() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.ITALY)
            .run("FetchSingleMessage");
    }

    @Test
    public void testFetchMultipleMessagesITALY() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.ITALY)
            .run("FetchMultipleMessages");
    }

    @Test
    public void testFetchPeekITALY() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.ITALY)
            .run("FetchPeek");
    }

    @Test
    public void testStoreITALY() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.ITALY)
            .run("Store");
    }

    @Test
    public void testCopyITALY() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.ITALY)
            .run("Copy");
    }

    @Test
    public void testUidITALY() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.ITALY)
            .run("Uid");
    }

    @Test
    public void testCheckKOREA() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.KOREA)
            .run("Check");
    }

    @Test
    public void testExpungeKOREA() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.KOREA)
            .run("Expunge");
    }

    @Test
    public void testSearchKOREA() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.KOREA)
            .run("Search");
    }

    @Test
    public void testFetchSingleMessageKOREA() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.KOREA)
            .run("FetchSingleMessage");
    }

    @Test
    public void testFetchMultipleMessagesKOREA() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.KOREA)
            .run("FetchMultipleMessages");
    }

    @Test
    public void testFetchPeekKOREA() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.KOREA)
            .run("FetchPeek");
    }

    @Test
    public void testStoreKOREA() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.KOREA)
            .run("Store");
    }

    @Test
    public void testCopyKOREA() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.KOREA)
            .run("Copy");
    }

    @Test
    public void testUidKOREA() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.KOREA)
            .run("Uid");
    }
    
    @Test
    public void testNamespaceUS() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("Namespace");
    }

    @Test
    public void testNamespaceITALY() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.ITALY)
            .run("Namespace");
    }
    
    @Test
    public void testNamespaceKOREA() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.KOREA)
            .run("Namespace");
    }

    @Test
    public void testSearchSaveDate() throws Exception {
        simpleScriptedTestProtocol
            .run("SearchSaveDate");
    }

    @Test
    public void fetchShouldDesignateEachMessageOnceWithOverlappingRanges() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("FetchOverlappingIdRanges");
    }

    @Test
    public void storeShouldStoreARepeatedUserFlagOnce() throws Exception {
        simpleScriptedTestProtocol
            .withLocale(Locale.US)
            .run("StoreRepeatedUserFlags");
    }
}
