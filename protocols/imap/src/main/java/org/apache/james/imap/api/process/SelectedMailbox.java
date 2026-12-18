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

package org.apache.james.imap.api.process;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import jakarta.mail.Flags;

import org.apache.james.events.EventListener;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.NullableMessageSequenceNumber;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;

import com.google.common.base.Preconditions;

import reactor.core.publisher.Mono;

/**
 * Interface which represent a selected Mailbox during the selected state
 */
public interface SelectedMailbox {
    /**
     * Which selected mailboxes {@link #compactUponInactivity(CompactionSettings)} compacts, and how much.
     *
     * @param minMessages mailboxes of less messages are not compacted
     * @param uncompressedMessages count of the latest messages kept uncompressed, which most operations of a long lived
     *                             session work on
     */
    record CompactionSettings(int minMessages, int uncompressedMessages) {
        public static final CompactionSettings DEFAULT = new CompactionSettings(2000, 1000);

        public CompactionSettings {
            Preconditions.checkArgument(uncompressedMessages >= 0, "uncompressedMessages must not be negative");
            Preconditions.checkArgument(minMessages > uncompressedMessages, "minMessages must exceed uncompressedMessages");
        }
    }


    int NO_SUCH_MESSAGE = -1;

    /**
     * Deselect the Mailbox
     */
    Mono<Void> deselect();

    void registerIdle(EventListener.ReactiveEventListener idle);

    void unregisterIdle();

    /**
     * Unregisters the given IDLE listener only if it matches the currently registered listener.
     * Implementations should override this method to provide identity-safe unregistration
     * (e.g. via atomic compareAndSet) preventing delayed cleanups from unregistering newer listeners.
     * The default implementation falls back to {@link #unregisterIdle()} for backward compatibility.
     *
     * @param listener the listener instance to unregister
     */
    default void unregisterIdle(EventListener.ReactiveEventListener listener) {
        unregisterIdle();
    }

    boolean isIdling();

    /**
     * Return the msg index of the given uid or {@link NullableMessageSequenceNumber#noMessage()} instance if no
     * message with the given uid was found
     */
    NullableMessageSequenceNumber msn(MessageUid uid);

    /**
     * Return the uid of the message for the given index or empty if no message with the given index was found
     */
    Optional<MessageUid> uid(int index);

    /**
     * Add a recent uid
     * 
     * @return true if it was successfully
     */
    boolean addRecent(MessageUid uid);

    /**
     * Remove a recent uid
     * 
     * @return true if it was successfully
     */
    boolean removeRecent(MessageUid uid);

    /**
     * Return a Collection of all recent uids
     */
    Collection<MessageUid> getRecent();

    /**
     * Return the count of all recent uids
     */
    int recentCount();

    /**
     * Return the count of all existing uids
     */
    long existsCount();

    Mono<MailboxPath> getPathReactive();

    /**
     * Return the mailboxId of the selected Mailbox.
     *
     * This is beneficial as the MailboxId is immutable.
     */
    MailboxId getMailboxId();

    /**
     * @return the {@link MessageManager} of this mailbox, served from memory while it is fresh and read from the
     * mailbox manager otherwise
     */
    Mono<MessageManager> messageManager();

    /**
     * Is the given uid recent ?
     * 
     * @return true if the given uid is recent
     */
    boolean isRecent(MessageUid uid);

    /**
     * Is the mailbox deleted?
     * 
     * @return true when the mailbox has been deleted by another session, false
     *         otherwise
     */
    boolean isDeletedByOtherSession();

    /**
     * Is the size of the mailbox changed ?
     * 
     * @return true if the mailbox size was changed
     */
    boolean isSizeChanged();

    /**
     * Reads and clears the size change at once: a message added afterwards sets it again.
     *
     * @return true if the mailbox size was changed
     */
    boolean getAndResetSizeChanged();

    /**
     * Was the recent uid removed ?
     * 
     * @return true if the recent uid for this mailbox was removed
     */
    boolean isRecentUidRemoved();

    void resetRecentUidRemoved();


    /**
     * Reset the events reported to the client
     *
     * @param reportedFlagUpdateUids the uids whose flag updates were reported: updates received since stay pending
     */
    void resetEvents(Collection<MessageUid> reportedFlagUpdateUids);

    /**
     * Return a Collection which holds all uids which were expunged
     */
    Collection<MessageUid> expungedUids();

    /**
     * Forget the given expunged uids, once reported: uids expunged since stay pending
     */
    void resetExpungedUids(Collection<MessageUid> reportedExpungedUids);
    
    /**
     * Removes the given UID.
     * 
     * @param uid
     *            not null
     * @return the message sequence number that the UID held before or
     *         {@link NullableMessageSequenceNumber#noMessage()} instance if no message with the given uid was
     *         found being expunged
     */
    NullableMessageSequenceNumber remove(MessageUid uid);

    /**
     * Return a Collection which holds all uids reflecting the Messages which
     * flags were updated
     */
    Collection<MessageUid> flagUpdateUids();

    /**
     * Return the uid of the first message in the mailbox or empty if the mailbox
     * is empty
     */
    Optional<MessageUid> getFirstUid();

    /**
     * Return the uid of the last message in the mailbox or empty if the mailbox is
     * empty
     */
    Optional<MessageUid> getLastUid();

    List<MessageUid> allUids();

    /**
     * Called once the client became inactive: the selected mailbox may then trade some CPU on its next accesses for a
     * smaller memory footprint while the session idles. Blocking, CPU bound: not to be called on an event loop.
     *
     * @return whether something was compacted
     */
    default boolean compactUponInactivity(CompactionSettings settings) {
        return false;
    }

    /**
     * Whether {@link #compactUponInactivity(CompactionSettings)} has something to compact. Cheap and non blocking: can
     * be called on an event loop.
     */
    default boolean canCompactUponInactivity(CompactionSettings settings) {
        return false;
    }
    
    /**
     * Was this mailbox selected read-only, that is to say by EXAMINE rather than by SELECT ?
     *
     * https://datatracker.ietf.org/doc/html/rfc3501#section-6.3.2
     *      [EXAMINE] is identical to SELECT and returns the same output; however, the selected
     *      mailbox is identified as read-only. No changes to the permanent state of the mailbox,
     *      including per-user state, are permitted.
     *
     * @return true when the mailbox was selected by EXAMINE
     */
    boolean isReadOnly();

    /**
     * Set whether this mailbox is selected read-only. A mailbox already selected by SELECT can be
     * re-selected by EXAMINE - and the other way around - within the same session.
     */
    void setReadOnly(boolean readOnly);

    /**
     * Return all applicable Flags for the selected mailbox
     */
    Flags getApplicableFlags();
    
    
    boolean hasNewApplicableFlags();
    
    void resetNewApplicableFlags();

}