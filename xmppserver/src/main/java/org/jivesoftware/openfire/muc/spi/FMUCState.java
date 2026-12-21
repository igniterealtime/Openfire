/*
 * Copyright (C) 2026 Ignite Realtime Foundation. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jivesoftware.openfire.muc.spi;

import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.io.Serializable;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything that FMUC remembers for one room: the federation with the room that it joins (if any), the federations
 * with the rooms that join it, and the answer to a join request that is in progress. The occupants known through each
 * room are not kept here: they are the room's own occupants, each of which records the node through which it is known.
 *
 * The state is kept in memory only. It is one value object per room so that a later change can share it between
 * cluster nodes.
 *
 * Instances are not thread safe: they are to be used while holding the lock of the room that they belong to.
 *
 * @author Matthew Vivian
 */
final class FMUCState implements Serializable
{
    private static final long serialVersionUID = 1L;

    /**
     * The answer to the join request that is in progress, kept aside until it is complete (R10), or null when no join
     * is in progress. It holds stanzas, so it is kept in memory only.
     */
    transient PendingAnswer pending;

    /**
     * What a joining room keeps while it awaits the complete answer to its join request.
     */
    static final class PendingAnswer
    {
        /**
         * The real address of the occupant that the join request was for.
         */
        final JID requestAuthor;

        /**
         * The nickname of the occupant that the join request was for.
         */
        final String requestNickname;

        /**
         * The presences of the answer, by the real address of their author, in order of arrival.
         */
        final Map<JID, Presence> presences = new LinkedHashMap<>();

        /**
         * The history messages of the answer (messages with a delay), in order of arrival.
         */
        final List<Message> history = new ArrayList<>();

        /**
         * Live traffic that arrived during the join (messages without a delay, subject changes that do not complete
         * the answer), held in order of arrival to be handled straight after the answer is applied (R76).
         */
        final List<Packet> held = new ArrayList<>();

        /**
         * Whether any stanza from the peer since the request carried a timestamp, which tells a peer of this profile
         * from one that implements only the published XEP (R10).
         */
        boolean sawTimestamp;

        PendingAnswer(@Nonnull final JID requestAuthor, @Nonnull final String requestNickname) {
            this.requestAuthor = requestAuthor;
            this.requestNickname = requestNickname;
        }
    }

    /**
     * The number of messages that a room remembers (R28).
     */
    static final int REMEMBERED_MESSAGES = 1000;

    /**
     * What the room remembers of a message that it accepted (R28): the two keys by which it is recognised, the node it
     * came from, its author and the time at which the room accepted it.
     *
     * @param originId the identity of the message (first key), or null when it has none.
     * @param fallbackKey the nickname, 'id' attribute and body of the message (second key), or null when it has no 'id'.
     * @param source where the message came from.
     * @param node the bare address of the node it came from, or null when it did not come from a node.
     * @param author the real address of the author, or null when it is not known.
     * @param acceptedAt the time at which the room accepted the message, or null when it is not known.
     */
    record Remembered(String originId, String fallbackKey, Source source, JID node, JID author, Instant acceptedAt) implements Serializable {}

    /**
     * Where a remembered message came from.
     */
    enum Source
    {
        /**
         * A user who joined the room directly.
         */
        LOCAL,

        /**
         * A node with which the room is federated.
         */
        NODE,

        /**
         * Not known: the message was found in the room's history when the memory was rebuilt (after a restart, or when
         * FMUC was first used for the room).
         */
        UNKNOWN
    }

    /**
     * The messages that the room remembers, oldest first.
     */
    private final ArrayDeque<Remembered> remembered = new ArrayDeque<>();

    /**
     * The remembered messages by their first key.
     */
    private final Map<String, Remembered> byOriginId = new HashMap<>();

    /**
     * The remembered messages by their second key.
     */
    private final Map<String, Remembered> byFallbackKey = new HashMap<>();

    /**
     * Whether the memory of messages was filled from the room's history. It is rebuilt when first needed, because
     * it is kept in memory only (R28, R64).
     */
    private boolean memoryBuilt;

    /**
     * Returns whether the memory of messages has been filled from the room's history.
     *
     * @return true once it has been built.
     */
    boolean isMemoryBuilt() {
        return memoryBuilt;
    }

    /**
     * Records that the memory of messages has been filled from the room's history.
     */
    void memoryBuilt() {
        memoryBuilt = true;
    }

    /**
     * Returns the remembered message that either key matches (R28).
     *
     * @param originIdOrNull the first key, or null.
     * @param fallbackKeyOrNull the second key, or null.
     * @return the remembered message, or null when neither key matches one.
     */
    @Nullable
    Remembered findMessage(@Nullable final String originIdOrNull, @Nullable final String fallbackKeyOrNull) {
        if (originIdOrNull != null) {
            final Remembered match = byOriginId.get(originIdOrNull);
            if (match != null) {
                return match;
            }
        }
        return fallbackKeyOrNull == null ? null : byFallbackKey.get(fallbackKeyOrNull);
    }

    /**
     * Remembers a message, forgetting the oldest once more than {@link #REMEMBERED_MESSAGES} are remembered.
     *
     * @param message what is remembered of the message.
     */
    void rememberMessage(@Nonnull final Remembered message) {
        if (message.originId() == null && message.fallbackKey() == null) {
            return;
        }
        remembered.addLast(message);
        if (message.originId() != null) {
            byOriginId.put(message.originId(), message);
        }
        if (message.fallbackKey() != null) {
            byFallbackKey.put(message.fallbackKey(), message);
        }
        while (remembered.size() > REMEMBERED_MESSAGES) {
            final Remembered oldest = remembered.removeFirst();
            if (oldest.originId() != null) {
                byOriginId.remove(oldest.originId(), oldest);
            }
            if (oldest.fallbackKey() != null) {
                byFallbackKey.remove(oldest.fallbackKey(), oldest);
            }
        }
    }

    /**
     * The federation in which the local room is the joining node, or null when there is none.
     */
    private FMUCFederation outbound;

    /**
     * The federations in which the local room is the joined node, by the bare address of the joining room.
     */
    private final Map<JID, FMUCFederation> inbound = new HashMap<>();

    /**
     * Returns the federation in which the local room is the joining node.
     *
     * @return the outbound federation, or null when there is none.
     */
    @Nullable
    FMUCFederation getOutbound() {
        return outbound;
    }

    /**
     * Sets or clears the federation in which the local room is the joining node.
     *
     * @param outbound the outbound federation, or null for none.
     */
    void setOutbound(@Nullable final FMUCFederation outbound) {
        this.outbound = outbound;
    }

    /**
     * Returns the federation with a room that joins the local room.
     *
     * @param peer the bare address of the joining room.
     * @return the federation, or null when that room has not joined.
     */
    @Nullable
    FMUCFederation getInbound(@Nonnull final JID peer) {
        return inbound.get(peer);
    }

    /**
     * Returns the federations in which the local room is the joined node.
     *
     * @return an unmodifiable view of the inbound federations.
     */
    @Nonnull
    Collection<FMUCFederation> getInbound() {
        return Collections.unmodifiableCollection(inbound.values());
    }

    /**
     * Records a federation with a room that joins the local room, replacing any earlier one with the same room.
     *
     * @param federation the federation.
     */
    void putInbound(@Nonnull final FMUCFederation federation) {
        inbound.put(federation.getPeer(), federation);
    }

    /**
     * Forgets the federation with a room that joins the local room.
     *
     * @param peer the bare address of the joining room.
     * @return the federation that was removed, or null when there was none.
     */
    @Nullable
    FMUCFederation removeInbound(@Nonnull final JID peer) {
        return inbound.remove(peer);
    }
}
