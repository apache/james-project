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
package org.apache.james.modules;

import org.apache.james.mailbox.SystemMailboxesProvider;
import org.apache.james.mailbox.acl.MailboxACLResolver;
import org.apache.james.mailbox.acl.UnionMailboxACLResolver;
import org.apache.james.mailbox.store.ImplicitRightsProvider;
import org.apache.james.mailbox.store.ImplicitRightsProviderAggregate;
import org.apache.james.mailbox.store.PersonalImplicitRightsProvider;
import org.apache.james.mailbox.store.SharedImplicitRightsProvider;
import org.apache.james.mailbox.store.SystemMailboxesProviderImpl;
import org.apache.james.modules.mailbox.AnnotationModule;
import org.apache.james.modules.mailbox.MailReceptionHealthCheckModule;
import org.apache.james.modules.mailbox.PreDeletionHookModule;
import org.apache.james.utils.GuiceProbe;

import com.google.inject.AbstractModule;
import com.google.inject.Scopes;
import com.google.inject.multibindings.Multibinder;

public class MailboxModule extends AbstractModule {

    @Override
    protected void configure() {
        install(new PreDeletionHookModule());
        install(new MailReceptionHealthCheckModule());
        install(new AnnotationModule());

        Multibinder<GuiceProbe> probeMultiBinder = Multibinder.newSetBinder(binder(), GuiceProbe.class);
        probeMultiBinder.addBinding().to(MailboxProbeImpl.class);
        probeMultiBinder.addBinding().to(QuotaProbesImpl.class);
        probeMultiBinder.addBinding().to(ACLProbeImpl.class);
        probeMultiBinder.addBinding().to(ConfigurationProbe.class);

        bind(UnionMailboxACLResolver.class).in(Scopes.SINGLETON);
        bind(MailboxACLResolver.class).to(UnionMailboxACLResolver.class);

        bind(PersonalImplicitRightsProvider.class).in(Scopes.SINGLETON);
        bind(SharedImplicitRightsProvider.class).in(Scopes.SINGLETON);
        bind(ImplicitRightsProviderAggregate.class).in(Scopes.SINGLETON);
        // Empty by default: an extension adds its own ways to share mailboxes, on top of the personal and shared ones
        Multibinder.newSetBinder(binder(), ImplicitRightsProvider.class);

        bind(SystemMailboxesProviderImpl.class).in(Scopes.SINGLETON);
        bind(SystemMailboxesProvider.class).to(SystemMailboxesProviderImpl.class);
    }

}
