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

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.io.Serializable;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Everything that FMUC remembers for one room: the federation with the room that it joins (if any) and the
 * federations with the rooms that join it.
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

    // The five fields below are the state of FMUCHandler as it was before FMUCState existed, moved here unchanged.
    // They hold futures and stanzas, which is why they are transient and why FMUCHandler reads and writes them
    // directly. They are replaced by the federations below as the behaviour of FMUCHandler is reworked.

    /**
     * Indicates if FMUC functionality has been started.
     */
    transient boolean isStarted;

    /**
     * State that indicates if the local room has been configured to actively start joining a remote room.
     */
    transient FMUCHandler.OutboundJoinConfiguration outboundJoinConfiguration;

    /**
     * Tracks state while the outbound join is being set up.
     */
    transient FMUCHandler.OutboundJoinProgress outboundJoinProgress;

    /**
     * The address of the remote rooms that the local room has connected to (in which the remote room has taken the
     * role of 'joined FMUC node' while the local room has taken the role of the 'joining FMUC node').
     */
    transient FMUCHandler.OutboundJoin outboundJoin;

    /**
     * The addresses of the remote rooms that have connected to the local room (in which the remote rooms have taken the
     * role of 'joining FMUC nodes' while the local room has taken the role of the 'joined FMUC node').
     */
    transient Map<JID, FMUCHandler.InboundJoin> inboundJoins = new HashMap<>();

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
