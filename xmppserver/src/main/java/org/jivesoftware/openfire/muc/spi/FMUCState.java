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
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.io.Serial;
import java.io.Serializable;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Everything that FMUC remembers for one room: the federation with the room that it joins (if any), the federations
 * with the rooms that join it, and the answer to a join request that is in progress. The occupants known through each
 * room are not kept here: they are the room's own occupants, each of which records the node through which it is known.
 *
 * The coordinator of the room's group chat service keeps the state in a store, by the room's address (see
 * {@link FMUCStateStore}), not on the room object: a copy of the room (as a clustered room cache hands out) finds the
 * same state. It is one serialisable value per room, so that the store can later be shared between cluster nodes.
 *
 * Instances are not thread safe: they are to be used while holding the lock of the room that they belong to. The FMUC
 * handler of the room also holds the instance's monitor while it uses it.
 *
 * @author Matthew Vivian
 */
final class FMUCState implements Serializable
{
    private static final long serialVersionUID = 1L;

    /**
     * The answer to the join request that is in progress, kept aside until it is complete (R10), or null when no join
     * is in progress.
     */
    PendingAnswer pending;

    /**
     * What a joining room keeps while it awaits the complete answer to its join request.
     *
     * It is serialised with its stanzas as XML text (see {@link SerialForm}), so that it can be part of a state that is
     * shared between cluster nodes; in memory, it holds the stanzas themselves, which is how the room uses them.
     */
    static final class PendingAnswer implements Serializable
    {
        private static final long serialVersionUID = 1L;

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

        /**
         * The id of the join request that this answer is for, which a peer of this profile echoes on the subject that
         * completes its answer (R84), or null when it is not known.
         */
        final String requestId;

        /**
         * The presence of the occupant that the join request carried, as XML text, or null when it is not known. The
         * catch-up sends the occupant's presence when it changed during the join (R12).
         */
        String requestPresence;

        PendingAnswer(@Nonnull final JID requestAuthor, @Nonnull final String requestNickname) {
            this(requestAuthor, requestNickname, null);
        }

        PendingAnswer(@Nonnull final JID requestAuthor, @Nonnull final String requestNickname, final String requestId) {
            this.requestAuthor = requestAuthor;
            this.requestNickname = requestNickname;
            this.requestId = requestId;
        }

        /**
         * Replaces this answer, when it is serialised, by its serial form, which holds each stanza as XML text.
         *
         * @return the serial form.
         */
        @Serial
        private Object writeReplace() {
            final LinkedHashMap<JID, String> presenceXml = new LinkedHashMap<>();
            presences.forEach((author, presence) -> presenceXml.put(author, presence.toXML()));
            return new SerialForm(requestAuthor, requestNickname, presenceXml,
                history.stream().map(Packet::toXML).collect(Collectors.toCollection(ArrayList::new)),
                held.stream().map(Packet::toXML).collect(Collectors.toCollection(ArrayList::new)),
                sawTimestamp, requestId, requestPresence);
        }

        /**
         * An answer is read only through its serial form.
         *
         * @param in the stream.
         * @throws InvalidObjectException always.
         */
        @Serial
        private void readObject(final ObjectInputStream in) throws InvalidObjectException {
            throw new InvalidObjectException("A pending answer is read through its serial form.");
        }
    }

    /**
     * The serial form of a {@link PendingAnswer}: its stanzas as XML text, as {@link Packet#toXML()} wrote them, in the
     * order in which they arrived. A stanza that cannot be rebuilt when it is read is left out.
     *
     * @param requestAuthor the real address of the occupant that the join request was for.
     * @param requestNickname the nickname of the occupant that the join request was for.
     * @param presences the presences of the answer, by the real address of their author.
     * @param history the history messages of the answer.
     * @param held the live traffic that arrived during the join.
     * @param sawTimestamp whether any stanza from the peer since the request carried a timestamp.
     * @param requestId the id of the join request that the answer is for, or null when it is not known.
     * @param requestPresence the presence that the join request carried, as XML text, or null when it is not known.
     */
    record SerialForm(JID requestAuthor, String requestNickname, LinkedHashMap<JID, String> presences,
                      ArrayList<String> history, ArrayList<String> held, boolean sawTimestamp, String requestId,
                      String requestPresence) implements Serializable
    {
        @Serial
        private static final long serialVersionUID = 1L;

        /**
         * Rebuilds the answer that this is the serial form of.
         *
         * @return the answer.
         */
        @Serial
        private Object readResolve() {
            final PendingAnswer answer = new PendingAnswer(requestAuthor, requestNickname, requestId);
            presences.forEach((author, xml) -> {
                if (FMUCStanzas.fromXml(xml) instanceof Presence presence) {
                    answer.presences.put(author, presence);
                }
            });
            history.forEach(xml -> {
                if (FMUCStanzas.fromXml(xml) instanceof Message message) {
                    answer.history.add(message);
                }
            });
            held.forEach(xml -> {
                final Packet stanza = FMUCStanzas.fromXml(xml);
                if (stanza != null) {
                    answer.held.add(stanza);
                }
            });
            answer.sawTimestamp = sawTimestamp;
            answer.requestPresence = requestPresence;
            return answer;
        }
    }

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
     * The latest original time of a message that the room may have delivered and no longer recognises, or null when
     * the room recognises every message it delivered (R28).
     */
    private Instant forgottenUntil;

    /**
     * Returns the latest original time of a message that the room may have delivered and no longer recognises: a
     * message from a node whose original time is not later than this may be one that the room delivered, and is not
     * taken (R28).
     *
     * @return the time, or null when the room recognises every message it delivered.
     */
    @Nullable
    Instant getForgottenUntil() {
        return forgottenUntil;
    }

    /**
     * Records that the room may have delivered messages up to a time, by their original time, that it no longer
     * recognises. The time only moves forward.
     *
     * @param time the latest original time of such a message.
     */
    void forgetUntil(@Nonnull final Instant time) {
        if (forgottenUntil == null || time.isAfter(forgottenUntil)) {
            forgottenUntil = time;
        }
    }

    /**
     * Remembers a message, forgetting the oldest once more than the given number are remembered. The
     * original time of a forgotten message, as any node states it, is no later than the time at which the room
     * accepted it plus the clock difference that R49 allows (FMUCLimits.MAX_CLOCK_AHEAD), so that time bounds what the
     * room no longer recognises. A message dated further ahead is kept with the time it arrived, and is not covered.
     *
     * @param message what is remembered of the message.
     * @param limit the number of messages that the room remembers (see {@link FMUCLimits#rememberedMessages(int)}).
     */
    void rememberMessage(@Nonnull final Remembered message, final int limit) {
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
        while (remembered.size() > limit) {
            final Remembered oldest = remembered.removeFirst();
            if (oldest.originId() != null) {
                byOriginId.remove(oldest.originId(), oldest);
            }
            if (oldest.fallbackKey() != null) {
                byFallbackKey.remove(oldest.fallbackKey(), oldest);
            }
            if (oldest.acceptedAt() != null) {
                // A node dates a message by its own clock, which may run ahead of this server's by as much as R49
                // allows; dated by that node, a forgotten message can be that much later than the time it was accepted.
                // With no limit set, nothing bounds how far ahead it may be dated, and the time it was accepted is used.
                final Duration clockAhead = FMUCLimits.MAX_CLOCK_AHEAD.get();
                forgetUntil(clockAhead == null ? oldest.acceptedAt() : oldest.acceptedAt().plus(clockAhead));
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
