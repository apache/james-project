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

package org.apache.james.mailbox.inmemory;

import org.apache.james.core.Domain;
import org.apache.james.core.Username;
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources;
import org.apache.james.mailbox.model.MailboxACL.Rfc4314Rights;
import org.apache.james.mailbox.model.MailboxACL.Right;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.store.DomainImplicitRightsProvider;
import org.apache.james.mailbox.store.ImplicitRightsProvider;

/**
 * Every user of a domain reads the mailboxes of shared@domain in the #shared namespace.
 */
public interface DomainSharedMailboxesFixture {
    Domain DOMAIN = Domain.of("domain.tld");
    String SHARED_NAMESPACE = "#shared";
    Username SHARED_OWNER = Username.fromLocalPartWithDomain("shared", DOMAIN);
    MailboxPath TEMPLATES = new MailboxPath(SHARED_NAMESPACE, SHARED_OWNER, "Templates");
    Rfc4314Rights READ_ONLY = new Rfc4314Rights(Right.Lookup, Right.Read);

    static InMemoryIntegrationResources resources() {
        return resources(new DomainImplicitRightsProvider(SHARED_NAMESPACE, SHARED_OWNER.getLocalPart(), READ_ONLY));
    }

    /**
     * The default in memory resources, with these extensions.
     */
    static InMemoryIntegrationResources resources(ImplicitRightsProvider... extensions) {
        return InMemoryIntegrationResources.builder()
            .preProvisionnedFakeAuthenticator()
            .fakeAuthorizator()
            .inVmEventBus()
            .defaultAnnotationLimits()
            .defaultMessageParser()
            .scanningSearchIndex()
            .noPreDeletionHooks()
            .storeQuotaManager()
            .implicitRightsProviders(extensions)
            .build();
    }
}
