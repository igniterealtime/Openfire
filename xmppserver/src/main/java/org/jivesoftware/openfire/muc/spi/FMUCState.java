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
