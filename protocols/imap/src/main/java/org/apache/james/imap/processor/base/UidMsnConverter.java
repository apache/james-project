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

package org.apache.james.imap.processor.base;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.NullableMessageSequenceNumber;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;

import it.unimi.dsi.fastutil.ints.IntAVLTreeSet;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntComparators;
import it.unimi.dsi.fastutil.longs.LongAVLTreeSet;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongComparators;

/**
 * Bidirectional mapping between UIDs and message sequence numbers (MSN) of a selected mailbox.
 *
 * <p>Large mappings can be compressed, see {@link #compress(int, int)}: the oldest UIDs are then held as a
 * {@link PforUidCodec} encoded head while the latest UIDs stay in an uncompressed tail. Operations on the tail, which
 * most of a long lived session works on, are served as before. An operation on the head first restores the
 * uncompressed mapping.</p>
 */
public class UidMsnConverter {
    private static final int FIRST_MSN = 1;
    private static final long INTEGER_MAX_VALUE = Integer.MAX_VALUE;

    @VisibleForTesting final LongArrayList uids;
    // When the mapping is compressed, only holds its tail: the UIDs following compressedHead
    @VisibleForTesting IntArrayList uidsAsInts;
    @VisibleForTesting boolean usesInts = true;
    // PFOR encoding of the compressedCount first UIDs, null when the mapping is not compressed
    private byte[] compressedHead;
    private int compressedCount;
    private int compressedFirstUid;
    private int compressedLastUid;
    // A mapping is compressed once: a session that needed its old messages back is likely to need them again
    private boolean compressedOnce;

    public UidMsnConverter() {
        this.uids = new LongArrayList();
        this.uidsAsInts = new IntArrayList();
    }

    public synchronized void addAll(Collection<MessageUid> addedUids) {
        addAllUnSynchronized(addedUids);
    }

    private void addAllUnSynchronized(Collection<MessageUid> addedUids) {
        if (!isEmpty() && allAfterLastUid(addedUids)) {
            // Mails delivered to the selected mailbox: appending them avoids sorting the whole mailbox again,
            // and appends to the uncompressed tail of a compressed mapping
            appendAll(addedUids);
            return;
        }
        if (isCompressed()) {
            if (allAfterCompressedHead(addedUids)) {
                addAllToNonEmptyIntStructure(addedUids);
                return;
            }
            decompress();
        }
        if (usesInts) {
            if (uidsAsInts.isEmpty()) {
                // Avoids intermediary tree structure
                addAllToEmptyIntStructure(addedUids);
            } else {
                addAllToNonEmptyIntStructure(addedUids);
            }
        } else {
            if (uids.isEmpty()) {
                // Avoids intermediary tree structure
                addAllToEmptyLongStructure(addedUids);
            } else {
                addAllToNonEmptyLongStructure(addedUids);
            }
        }
    }

    private boolean allAfterLastUid(Collection<MessageUid> addedUids) {
        MessageUid lastUid = getLastUid().orElseThrow();
        return addedUids.stream().allMatch(uid -> uid.compareTo(lastUid) > 0);
    }

    private void appendAll(Collection<MessageUid> addedUids) {
        addedUids.stream()
            .mapToLong(MessageUid::asLong)
            .sorted()
            .distinct()
            .forEach(uid -> addUidUnSynchronized(MessageUid.of(uid)));
    }

    private void addAllToNonEmptyLongStructure(Collection<MessageUid> addedUids) {
        LongAVLTreeSet tmp = new LongAVLTreeSet(uids);
        for (MessageUid uid : addedUids) {
            tmp.add(uid.asLong());
        }
        uids.clear();
        uids.addAll(tmp);
    }

    private void addAllToEmptyLongStructure(Collection<MessageUid> addedUids) {
        uids.ensureCapacity(addedUids.size());
        for (MessageUid uid : addedUids) {
            uids.add(uid.asLong());
        }
        uids.sort(LongComparators.NATURAL_COMPARATOR);
    }

    private void addAllToNonEmptyIntStructure(Collection<MessageUid> addedUids) {
        IntAVLTreeSet tmp = new IntAVLTreeSet(uidsAsInts);
        for (MessageUid uid : addedUids) {
            if (uid.asLong() > INTEGER_MAX_VALUE) {
                switchToLongs();
                addAllUnSynchronized(addedUids);
                return;
            }
            tmp.add((int) uid.asLong());
        }
        uidsAsInts.clear();
        uidsAsInts.addAll(tmp);
    }

    private void addAllToEmptyIntStructure(Collection<MessageUid> addedUids) {
        uidsAsInts.ensureCapacity(addedUids.size());
        for (MessageUid uid : addedUids) {
            if (uid.asLong() > INTEGER_MAX_VALUE) {
                uidsAsInts.clear();
                switchToLongs();
                addAllUnSynchronized(addedUids);
                return;
            }
            uidsAsInts.add((int) uid.asLong());
        }
        uidsAsInts.sort(IntComparators.NATURAL_COMPARATOR);
    }

    private void switchToLongs() {
        decompress();
        usesInts = false;
        uids.ensureCapacity(uidsAsInts.size());
        for (int i = 0; i < uidsAsInts.size(); i++) {
            uids.add(uidsAsInts.getInt(i));
        }
        uidsAsInts.clear();
        uidsAsInts.trim();
    }

    public synchronized NullableMessageSequenceNumber getMsn(MessageUid uid) {
        return getMsnUnsynchronized(uid);
    }

    private NullableMessageSequenceNumber getMsnUnsynchronized(MessageUid uid) {
        if (usesInts) {
            if (uid.asLong() > INTEGER_MAX_VALUE) {
                return NullableMessageSequenceNumber.noMessage();
            }
            if (isCompressed() && uid.asLong() <= compressedLastUid) {
                decompress();
            }
            int position = Arrays.binarySearch(uidsAsInts.elements(), 0, uidsAsInts.size(), (int) uid.asLong());
            if (position < 0) {
                return NullableMessageSequenceNumber.noMessage();
            }
            return NullableMessageSequenceNumber.of(compressedCount + position + 1);
        } else {
            int position =  Arrays.binarySearch(uids.elements(), 0, uids.size(), uid.asLong());
            if (position < 0) {
                return NullableMessageSequenceNumber.noMessage();
            }
            return NullableMessageSequenceNumber.of(position + 1);
        }
    }

    public synchronized Optional<MessageUid> getUid(int msn) {
        return getUidUnsynchronized(msn);
    }

    private Optional<MessageUid> getUidUnsynchronized(int msn) {
        if (usesInts) {
            if (isCompressed() && msn > 0 && msn <= compressedCount) {
                decompress();
            }
            int index = msn - compressedCount - 1;
            if (index >= 0 && index < uidsAsInts.size()) {
                return Optional.of(MessageUid.of(uidsAsInts.getInt(index)));
            }
        } else {
            if (msn <= uids.size() && msn > 0) {
                return Optional.of(MessageUid.of(uids.getLong(msn - 1)));
            }
        }
        return Optional.empty();
    }

    public synchronized Optional<MessageUid> getLastUid() {
        return getLastUidUnsynchronized();
    }

    private Optional<MessageUid> getLastUidUnsynchronized() {
        if (isCompressed() && uidsAsInts.isEmpty()) {
            return Optional.of(MessageUid.of(compressedLastUid));
        }
        if (uidsAsInts.isEmpty() && uids.isEmpty()) {
            return Optional.empty();
        }
        return getUidUnsynchronized(getLastMsn());
    }

    public synchronized List<MessageUid> allUids() {
        if (usesInts) {
            if (isCompressed()) {
                // Reads the head without decompressing the mapping: this list holds all the UIDs anyway
                int[] head = PforUidCodec.decode(compressedHead, compressedCount, 0);
                return IntStream.concat(Arrays.stream(head, 0, compressedCount), uidsAsInts.intStream())
                    .mapToObj(MessageUid::of)
                    .collect(ImmutableList.toImmutableList());
            }
            return uidsAsInts.intStream()
                .mapToObj(MessageUid::of)
                .collect(ImmutableList.toImmutableList());
        } else {
            return uids.longStream()
                .mapToObj(MessageUid::of)
                .collect(ImmutableList.toImmutableList());
        }
    }

    public synchronized Optional<MessageUid> getFirstUid() {
        if (isCompressed()) {
            return Optional.of(MessageUid.of(compressedFirstUid));
        }
        return getUidUnsynchronized(FIRST_MSN);
    }

    public synchronized int getNumMessage() {
        return getNumMessageUnsynchronized();
    }

    private int getNumMessageUnsynchronized() {
        if (usesInts) {
            return compressedCount + uidsAsInts.size();
        } else {
            return uids.size();
        }
    }

    public synchronized void remove(MessageUid uid) {
        removeUnsynchronized(uid);
    }

    private void removeUnsynchronized(MessageUid uid) {
        if (usesInts) {
            if (uid.asLong() > INTEGER_MAX_VALUE) {
                return;
            }
            if (isCompressed() && uid.asLong() <= compressedLastUid) {
                decompress();
            }
            int index = Arrays.binarySearch(uidsAsInts.elements(), 0, uidsAsInts.size(), (int) uid.asLong());
            if (index >= 0) {
                uidsAsInts.removeInt(index);
            }
        } else {
            int index = Arrays.binarySearch(uids.elements(), 0, uids.size(), uid.asLong());
            if (index >= 0) {
                uids.removeLong(index);
            }
        }
    }

    public synchronized NullableMessageSequenceNumber getAndRemove(MessageUid uid) {
        NullableMessageSequenceNumber result = getMsnUnsynchronized(uid);
        removeUnsynchronized(uid);
        return result;
    }

    public synchronized boolean isEmpty() {
        return !isCompressed() && uids.isEmpty() && uidsAsInts.isEmpty();
    }

    public synchronized void clear() {
        dropCompressedHead();
        uids.clear();
        uidsAsInts.clear();
    }

    /**
     * Compresses all the UIDs of the mapping but the latest ones, so that an idle session holds a fraction of the 4
     * bytes per message of the uncompressed mapping.
     *
     * <p>Does nothing for mappings of less than minMessages messages, for mappings of UIDs not fitting an int, and for
     * mappings that were already compressed once: once decompressed, their session showed it works on old messages,
     * compressing them again would likely waste CPU.</p>
     *
     * @param minMessages mappings of less messages are not compressed
     * @param uncompressedTailSize count of the latest UIDs kept uncompressed, less than minMessages
     * @return true if the mapping got compressed
     */
    public synchronized boolean compress(int minMessages, int uncompressedTailSize) {
        Preconditions.checkArgument(uncompressedTailSize >= 0, "uncompressedTailSize must not be negative");
        Preconditions.checkArgument(minMessages > uncompressedTailSize, "minMessages must exceed uncompressedTailSize");
        if (!isCompressionCandidate(minMessages)) {
            return false;
        }
        int headCount = uidsAsInts.size() - uncompressedTailSize;
        int[] elements = uidsAsInts.elements();
        byte[] head = PforUidCodec.encode(elements, headCount);
        compressedFirstUid = elements[0];
        compressedLastUid = elements[headCount - 1];
        compressedCount = headCount;
        compressedHead = head;
        compressedOnce = true;
        uidsAsInts = new IntArrayList(Arrays.copyOfRange(elements, headCount, uidsAsInts.size()));
        return true;
    }

    /**
     * Whether {@link #compress(int, int)} would compress the mapping. Does not lock: the answer is a hint, cheap enough
     * to be asked on an event loop, that compress checks again.
     */
    public boolean isCompressionCandidate(int minMessages) {
        // Racy reads: a stale answer either skips this inactivity period or schedules a compression that does nothing
        IntArrayList ints = uidsAsInts;
        return usesInts
            && compressedHead == null
            && !compressedOnce
            && ints.size() >= minMessages;
    }

    @VisibleForTesting
    synchronized boolean isCompressed() {
        return compressedHead != null;
    }

    private void decompress() {
        if (!isCompressed()) {
            return;
        }
        int tailSize = uidsAsInts.size();
        int[] all = PforUidCodec.decode(compressedHead, compressedCount, tailSize);
        System.arraycopy(uidsAsInts.elements(), 0, all, compressedCount, tailSize);
        uidsAsInts = IntArrayList.wrap(all, compressedCount + tailSize);
        dropCompressedHead();
    }

    private void dropCompressedHead() {
        compressedHead = null;
        compressedCount = 0;
        compressedFirstUid = 0;
        compressedLastUid = 0;
    }

    private boolean allAfterCompressedHead(Collection<MessageUid> addedUids) {
        for (MessageUid uid : addedUids) {
            if (uid.asLong() <= compressedLastUid || uid.asLong() > INTEGER_MAX_VALUE) {
                return false;
            }
        }
        return true;
    }

    public synchronized void addUid(MessageUid uid) {
        addUidUnSynchronized(uid);
    }

    private void addUidUnSynchronized(MessageUid uid) {
        if (isCompressed() && uid.asLong() <= compressedLastUid) {
            decompress();
        }
        if (usesInts) {
            if (uid.asLong() > INTEGER_MAX_VALUE) {
                switchToLongs();
                addUidUnSynchronized(uid);
                return;
            }
            if (isLastUid(uid)) {
                uidsAsInts.add((int) uid.asLong());
                return;
            }
            if (contains(uid)) {
                return;
            } else {
                uidsAsInts.add((int) uid.asLong());
                uidsAsInts.sort(IntComparators.NATURAL_COMPARATOR);
            }
        } else {
            if (isLastUid(uid)) {
                uids.add(uid.asLong());
                return;
            }
            if (contains(uid)) {
                return;
            } else {
                uids.add(uid.asLong());
                uids.sort(LongComparators.NATURAL_COMPARATOR);
            }
        }
    }

    private boolean contains(MessageUid uid) {
        return getMsnUnsynchronized(uid).foldSilent(() -> false, any -> true);
    }

    private boolean isLastUid(MessageUid uid) {
        Optional<MessageUid> lastUid = getLastUidUnsynchronized();
        return lastUid.isEmpty() ||
            lastUid.get().compareTo(uid) < 0;
    }

    private int getLastMsn() {
        return getNumMessageUnsynchronized();
    }
}
