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

package org.apache.james.mailbox.store;

import static org.apache.james.mailbox.store.MailboxReactorUtils.block;
import static org.apache.james.mailbox.store.MailboxReactorUtils.blockOptional;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.inject.Inject;
import jakarta.mail.Flags;

import org.apache.james.core.Domain;
import org.apache.james.core.Username;
import org.apache.james.events.EventBus;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.RightManager;
import org.apache.james.mailbox.acl.ACLDiff;
import org.apache.james.mailbox.acl.MailboxACLResolver;
import org.apache.james.mailbox.events.MailboxIdRegistrationKey;
import org.apache.james.mailbox.exception.DifferentDomainException;
import org.apache.james.mailbox.exception.InsufficientRightsException;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.MailboxNotFoundException;
import org.apache.james.mailbox.exception.UnsupportedRightException;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxACL.ACLCommand;
import org.apache.james.mailbox.model.MailboxACL.EntryKey;
import org.apache.james.mailbox.model.MailboxACL.NameType;
import org.apache.james.mailbox.model.MailboxACL.Rfc4314Rights;
import org.apache.james.mailbox.model.MailboxACL.Right;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.search.MailboxQuery;
import org.apache.james.mailbox.store.event.EventFactory;
import org.apache.james.mailbox.store.mail.MailboxMapper;

import com.github.fge.lambdas.Throwing;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class StoreRightManager implements RightManager {
    @VisibleForTesting
    static Boolean IS_CROSS_DOMAIN_ACCESS_ALLOWED = Boolean.parseBoolean(System.getProperty("james.rights.crossdomain.allow", "false"));

    private final EventBus eventBus;
    private final MailboxSessionMapperFactory mailboxSessionMapperFactory;
    private final MailboxACLResolver aclResolver;
    private final ImplicitRightsProviderAggregate rightsProviders;

    @Inject
    public StoreRightManager(MailboxSessionMapperFactory mailboxSessionMapperFactory,
                             MailboxACLResolver aclResolver,
                             EventBus eventBus,
                             ImplicitRightsProviderAggregate rightsProviders) {
        this.mailboxSessionMapperFactory = mailboxSessionMapperFactory;
        this.aclResolver = aclResolver;
        this.eventBus = eventBus;
        this.rightsProviders = rightsProviders;
    }

    public StoreRightManager(MailboxSessionMapperFactory mailboxSessionMapperFactory,
                             MailboxACLResolver aclResolver,
                             EventBus eventBus) {
        this(mailboxSessionMapperFactory, aclResolver, eventBus, ImplicitRightsProviderAggregate.withDefaults(aclResolver));
    }

    @Override
    public boolean hasRight(MailboxPath mailboxPath, Right right, MailboxSession session) throws MailboxException {
        return myRights(mailboxPath, session).contains(right);
    }

    @Override
    public Mono<Boolean> hasRightReactive(MailboxPath mailboxPath, Right right, MailboxSession session) {
        return myRightsReactive(mailboxPath, session)
            .filter(rights -> rights.contains(right))
            .hasElement();
    }

    @Override
    public boolean hasRight(MailboxId mailboxId, Right right, MailboxSession session) throws MailboxException {
        return block(Mono.from(myRights(mailboxId, session))).contains(right);
    }

    @Override
    public boolean hasRight(Mailbox mailbox, Right right, MailboxSession session) {
        return myRights(mailbox, session).contains(right);
    }

    @Override
    public Rfc4314Rights myRights(MailboxPath mailboxPath, MailboxSession session) throws MailboxException {
        return MailboxReactorUtils.block(myRightsReactive(mailboxPath, session));
    }

    @Override
    public Mono<Rfc4314Rights> myRightsReactive(MailboxPath mailboxPath, MailboxSession session) {
        return mailboxSessionMapperFactory.getMailboxMapper(session)
            .findMailboxByPath(mailboxPath)
            .map(mailbox -> {
                if (mailboxPath.belongsTo(session)) {
                    return MailboxACL.FULL_RIGHTS;
                } else {
                    return myRights(mailbox, session);
                }
            }).switchIfEmpty(Mono.error(new MailboxNotFoundException(mailboxPath)));
    }

    @Override
    public Mono<Rfc4314Rights> myRights(MailboxId mailboxId, MailboxSession session) {
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(session);
        return mapper.findMailboxById(mailboxId)
            .map(Throwing.function(mailbox -> myRights(mailbox, session)));
    }

    @Override
    public Rfc4314Rights myRights(Mailbox mailbox, MailboxSession session) {
        Username username = session.getUser();

        return Optional.ofNullable(username)
            .map(Throwing.<Username, Rfc4314Rights>function(value -> rightsProviders.rights(value, mailbox))
                .sneakyThrow())
            .orElse(MailboxACL.NO_RIGHTS);
    }

    /**
     * The mailboxes of the user, and the ones they hold the right on. The caller still applies the query on them.
     */
    public Flux<Mailbox> findMailboxes(MailboxQuery query, Right right, MailboxSession session) {
        // The rights are checked whatever the providers find, but for the owner: a negative ACL entry does not hide their mailboxes
        return rightsProviders.findMailboxes(mailboxSessionMapperFactory.getMailboxMapper(session), query, right, session)
            .filter(mailbox -> mailbox.getUser().equals(session.getUser()) || hasRight(mailbox, right, session));
    }

    /**
     * See {@link ImplicitRightsProvider#subscribedByDefault}
     */
    public List<MailboxQuery.UserBound> subscribedByDefault(MailboxSession session) {
        return Optional.ofNullable(session.getUser())
            .map(rightsProviders::subscribedByDefault)
            .orElse(ImmutableList.of());
    }

    public boolean isSubscribedByDefault(MailboxPath mailboxPath, MailboxSession session) {
        return subscribedByDefault(session).stream()
            .anyMatch(query -> query.isPathMatch(mailboxPath));
    }

    @Override
    public List<Rfc4314Rights> listRights(MailboxPath mailboxPath, EntryKey key, MailboxSession session) throws MailboxException {
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(session);
        Mailbox mailbox = blockOptional(mapper.findMailboxByPath(mailboxPath))
            .orElseThrow(() -> new MailboxNotFoundException(mailboxPath));

        return aclResolver.listRights(key,
            mailbox.getUser());
    }

    @Override
    public List<Rfc4314Rights> listRights(Mailbox mailbox, EntryKey key, MailboxSession session) throws MailboxException {
        return aclResolver.listRights(key,
            mailbox.getUser());
    }

    @Override
    public MailboxACL listRights(MailboxPath mailboxPath, MailboxSession session) throws MailboxException {
        return MailboxReactorUtils.block(listRightsReactive(mailboxPath,  session));
    }

    @Override
    public Mono<MailboxACL> listRightsReactive(MailboxPath mailboxPath, MailboxSession session) {
        return Mono.fromCallable(() -> mailboxSessionMapperFactory.getMailboxMapper(session))
            .flatMap(mapper -> mapper.findMailboxByPath(mailboxPath))
            .switchIfEmpty(Mono.error(new MailboxNotFoundException(mailboxPath)))
            .map(Mailbox::getACL);
    }

    @Override
    public MailboxACL listRights(MailboxId mailboxId, MailboxSession session) throws MailboxException {
         return MailboxReactorUtils.block(listRightsReactive(mailboxId,  session));
    }

    @Override
    public Mono<MailboxACL> listRightsReactive(MailboxId mailboxId, MailboxSession session) {
        return Mono.fromCallable(() -> mailboxSessionMapperFactory.getMailboxMapper(session))
            .flatMap(mapper -> mapper.findMailboxById(mailboxId))
            .switchIfEmpty(Mono.error(new MailboxNotFoundException(mailboxId)))
            .map(Mailbox::getACL);
    }

    @Override
    public void applyRightsCommand(MailboxPath mailboxPath, ACLCommand mailboxACLCommand, MailboxSession session) throws MailboxException {
        MailboxReactorUtils.block(applyRightsCommandReactive(mailboxPath, mailboxACLCommand, session));
    }

    @Override
    public Mono<Void> applyRightsCommandReactive(MailboxPath mailboxPath, ACLCommand mailboxACLCommand, MailboxSession session) {
        return Mono.just(mailboxSessionMapperFactory.getMailboxMapper(session))
            .flatMap(mapper -> mapper.findMailboxByPath(mailboxPath)
                .doOnNext(Throwing.<Mailbox>consumer(mailbox -> assertHaveAccessTo(mailbox, session)).sneakyThrow())
                .doOnNext(Throwing.<Mailbox>consumer(mailbox -> assertUserHasAccessToShareeDomains(mailboxPath.getUser(), mailboxACLCommand, mailbox.getACL())).sneakyThrow())
                .flatMap(mailbox -> mapper.updateACL(mailbox, mailboxACLCommand)
                    .flatMap(aclDiff -> dispatchACLUpdateEvent(session, mailbox, aclDiff))));
    }

    private Mono<Void> dispatchACLUpdateEvent(MailboxSession session, Mailbox mailbox, ACLDiff aclDiff) {
        return eventBus.dispatch(EventFactory.aclUpdated()
                .randomEventId()
                .mailboxSession(session)
                .mailbox(mailbox)
                .aclDiff(aclDiff)
                .build(),
            new MailboxIdRegistrationKey(mailbox.getMailboxId()));
    }

    @Override
    public void applyRightsCommand(MailboxId mailboxId, ACLCommand mailboxACLCommand, MailboxSession session) throws MailboxException {
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(session);
        Mailbox mailbox = blockOptional(mapper.findMailboxById(mailboxId))
            .orElseThrow(() -> new MailboxNotFoundException(mailboxId));

        applyRightsCommand(mailbox.generateAssociatedPath(), mailboxACLCommand, session);
    }

    private void assertUserHasAccessToShareeDomains(Username user, ACLCommand mailboxACLCommand, MailboxACL storedAcl) throws DifferentDomainException {
        if (mailboxACLCommand.getEditMode() == MailboxACL.EditMode.REMOVE) {
            // Removing rights never extends access
            return;
        }
        assertUserHasAccessToShareeDomains(user, ImmutableMap.of(mailboxACLCommand.getEntryKey(), mailboxACLCommand.getRights()), storedAcl);
    }

    @Override
    public void restoreRights(MailboxId mailboxId, ACLCommand mailboxACLCommand, MailboxSession session) throws MailboxException {
        // The ACL held these rights before: the rules on new grants do not apply
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(session);
        block(mapper.findMailboxById(mailboxId)
            .switchIfEmpty(Mono.error(() -> new MailboxNotFoundException(mailboxId)))
            .doOnNext(Throwing.consumer(mailbox -> assertHaveAccessTo(mailbox, session)))
            .flatMap(mailbox -> mapper.updateACL(mailbox, mailboxACLCommand)
                .flatMap(aclDiff -> dispatchACLUpdateEvent(session, mailbox, aclDiff))));
    }

    public boolean isReadWrite(MailboxSession session, Mailbox mailbox, Flags sharedPermanentFlags) {
        if (mailbox.getUser().equals(session.getUser())) {
            return true;
        }
        Rfc4314Rights rights = myRights(mailbox, session);

        /*
         * then go through shared flags. RFC 4314 section 4:
         * Changing flags: STORE
         * - the server MUST check if the user has "t" (expunge) right
         * - when the user modifies \Deleted flag "s" (seen) right
         * - when the user modifies \Seen flag "w" (write) - for all other message flags.
         */
        return rights.contains(Right.Insert) ||
            rights.contains(Right.PerformExpunge) ||
            checkDeleteFlag(rights, sharedPermanentFlags) ||
            checkSeenFlag(rights, sharedPermanentFlags) ||
            checkWriteFlag(rights, sharedPermanentFlags);
    }

    private boolean checkWriteFlag(Rfc4314Rights rights, Flags sharedPermanentFlags) {
        return rights.contains(Right.Write) &&
            (sharedPermanentFlags.contains(Flags.Flag.ANSWERED) ||
                sharedPermanentFlags.contains(Flags.Flag.DRAFT) ||
                sharedPermanentFlags.contains(Flags.Flag.FLAGGED) ||
                sharedPermanentFlags.contains(Flags.Flag.RECENT) ||
                sharedPermanentFlags.contains(Flags.Flag.USER));
    }

    private boolean checkSeenFlag(Rfc4314Rights rights, Flags sharedPermanentFlags) {
        return sharedPermanentFlags.contains(Flags.Flag.SEEN) && rights.contains(Right.WriteSeenFlag);
    }

    private boolean checkDeleteFlag(Rfc4314Rights rights, Flags sharedPermanentFlags) {
        return sharedPermanentFlags.contains(Flags.Flag.DELETED) && rights.contains(Right.DeleteMessages);
    }

    @Override
    public void setRights(MailboxId mailboxId, MailboxACL mailboxACL, MailboxSession session) throws MailboxException {
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(session);
        Mailbox mailbox = blockOptional(mapper.findMailboxById(mailboxId))
            .orElseThrow(() -> new MailboxNotFoundException(mailboxId));

        setRights(mailbox.generateAssociatedPath(), mailboxACL, session);
    }

    @Override
    public void setRights(MailboxPath mailboxPath, MailboxACL mailboxACL, MailboxSession session) throws MailboxException {
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(session);
        block(mapper.findMailboxByPath(mailboxPath)
            .flatMap(Throwing.<Mailbox, Mono<Void>>function(mailbox -> {
                assertHaveAccessTo(mailbox, session);
                assertUserHasAccessToShareeDomains(mailboxPath.getUser(), mailboxACL.getEntries(), mailbox.getACL());
                return setRights(mailboxACL, mapper, mailbox, session);
            }).sneakyThrow()));
    }

    private void assertHaveAccessTo(Mailbox mailbox, MailboxSession session) throws InsufficientRightsException, MailboxNotFoundException {
        if (!mailbox.generateAssociatedPath().belongsTo(session)) {
            // Use the effective rights (positive entries minus applicable negative entries) rather
            // than the raw positive ACL entry, so that a negative ACL removing Administer is honoured.
            Rfc4314Rights rights = myRights(mailbox, session);
            if (rights.isEmpty()) {
                throw new MailboxNotFoundException(mailbox.getMailboxId());
            } else if (!rights.contains(Right.Administer)) {
                throw new InsufficientRightsException("Setting ACL is only permitted to the owner and admins of the mailbox");
            }
        }
    }

    @VisibleForTesting
    void assertUserHasAccessToShareeDomains(Username user, Map<EntryKey, Rfc4314Rights> entries) throws DifferentDomainException {
        assertUserHasAccessToShareeDomains(user, entries, MailboxACL.EMPTY);
    }

    /**
     * The rules apply to new grants only: an entry may be written again with the rights the stored ACL already gives it,
     * or fewer (eg a client sending back a whole ACL, or narrowing an entry written before these rules).
     */
    private void assertUserHasAccessToShareeDomains(Username user, Map<EntryKey, Rfc4314Rights> entries, MailboxACL storedAcl) throws DifferentDomainException {
        if (IS_CROSS_DOMAIN_ACCESS_ALLOWED) {
            // In this case, we impose no limitations.
            return;
        }

        // The rights each entry gains over the stored ACL
        Map<EntryKey, Rfc4314Rights> grants = entries.entrySet().stream()
            .map(entry -> Map.entry(entry.getKey(), newRights(entry.getValue(), storedAcl.getEntries().get(entry.getKey()))))
            .filter(entry -> !entry.getValue().isEmpty())
            .collect(ImmutableMap.toImmutableMap(Map.Entry::getKey, Map.Entry::getValue));

        // If cross-domain sharing is disabled, a user may only access their own domain.
        if (grants.keySet().stream()
            .filter(entry -> !entry.getNameType().equals(NameType.special))
            .map(EntryKey::getName)
            .anyMatch(name -> areDomainsDifferent(name, user))) {
            throw new DifferentDomainException();
        }

        // anyone and authenticated span every domain: they may only be granted Post
        if (grants.entrySet().stream()
            .filter(entry -> isAnyoneOrAuthenticated(entry.getKey()))
            .flatMap(entry -> entry.getValue().list().stream())
            .anyMatch(right -> right != Right.Post)) {
            throw new DifferentDomainException();
        }
    }

    private Rfc4314Rights newRights(Rfc4314Rights rights, Rfc4314Rights storedRights) {
        return new Rfc4314Rights(rights.list().stream()
            .filter(right -> storedRights == null || !storedRights.contains(right))
            .collect(ImmutableList.toImmutableList()));
    }

    private boolean isAnyoneOrAuthenticated(EntryKey entryKey) {
        return !entryKey.isNegative()
            && entryKey.getNameType().equals(NameType.special)
            && !entryKey.getName().equals(MailboxACL.SpecialName.owner.name());
    }

    @VisibleForTesting
    boolean areDomainsDifferent(String user, Username otherUser) {
        Optional<Domain> domain = Username.of(user).getDomainPart();
        Optional<Domain> otherDomain = otherUser.getDomainPart();
        return !domain.equals(otherDomain);
    }

    private Mono<Void> setRights(MailboxACL mailboxACL, MailboxMapper mapper, Mailbox mailbox, MailboxSession session) {
        return mapper.setACL(mailbox, mailboxACL)
            .flatMap(aclDiff -> dispatchACLUpdateEvent(session, mailbox, aclDiff));
    }

    /**
     * Applies the global ACL (if there are any) to the mailbox ACL.
     *
     * @return the ACL of the present mailbox merged with the global ACL (if
     *         there are any).
     */
    public MailboxACL getResolvedMailboxACL(Mailbox mailbox, MailboxSession mailboxSession) throws UnsupportedRightException {
        MailboxACL acl = aclResolver.applyGlobalACL(mailbox.getACL());

        return filteredForSession(mailbox, acl, mailboxSession);
    }

    /**
     * ACL is sensible information and as such we should expose as few information as possible
     * to users. This method allows to filter a {@link MailboxACL} in order to present it to
     * the connected user.
     */
    @VisibleForTesting
    MailboxACL filteredForSession(Mailbox mailbox, MailboxACL acl, MailboxSession mailboxSession) throws UnsupportedRightException {
        if (mailbox.generateAssociatedPath().belongsTo(mailboxSession)) {
            return acl;
        }

        MailboxACL.EntryKey userAsKey = MailboxACL.EntryKey.createUserEntryKey(mailboxSession.getUser());
        // Expose the full ACL only when the user effectively holds Administer (i.e. after applicable
        // negative ACL entries have been subtracted), not merely from their raw positive entry.
        Rfc4314Rights effectiveRights = aclResolver.resolveRights(mailboxSession.getUser(), acl, mailbox.getUser())
            .union(rightsProviders.rights(mailboxSession.getUser(), mailbox));
        if (effectiveRights.contains(MailboxACL.Right.Administer)) {
            return acl;
        }
        // A user reading the mailbox without an entry of their own (eg through an ImplicitRightsProvider) sees no entry
        return Optional.ofNullable(acl.getEntries().get(userAsKey))
            .map(ownRights -> new MailboxACL(ImmutableMap.of(userAsKey, ownRights)))
            .orElse(MailboxACL.EMPTY);
    }

    /** Sets an ACL for a mailbox *WITHOUT* checking if the user of current session is allowed to do so.
     * We need this when creating a mailbox, to copy the ACL of the parent mailbox for all users.
     *
     * The rules on new grants (eg no cross-domain sharing) do not apply either: this ACL is one the store already holds.
     */
    public Mono<Void> setRightsReactiveWithoutAccessControl(MailboxPath mailboxPath, MailboxACL mailboxACL, MailboxSession session) {
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(session);
        return mapper.findMailboxByPath(mailboxPath)
            .flatMap(Throwing.<Mailbox, Mono<Void>>function(mailbox -> setRights(mailboxACL, mapper, mailbox, session)).sneakyThrow());
    }
}
