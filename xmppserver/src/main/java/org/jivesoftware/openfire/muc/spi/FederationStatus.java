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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * A read-only snapshot of one federation of a room, as the admin console shows it (R71).
 *
 * @author Matthew Vivian
 */
public final class FederationStatus implements Serializable
{
    private static final long serialVersionUID = 1L;

    private final JID peer;
    private final boolean outbound;
    private final String state;
    private final Long secondsSinceLastReceived;
    private final String lastCause;
    private final Long secondsUntilNextAttempt;
    private final int occupants;

    private FederationStatus( @Nonnull final JID peer, final boolean outbound, @Nonnull final String state, @Nullable final Long secondsSinceLastReceived, @Nullable final String lastCause, @Nullable final Long secondsUntilNextAttempt, final int occupants )
    {
        this.peer = peer;
        this.outbound = outbound;
        this.state = state;
        this.secondsSinceLastReceived = secondsSinceLastReceived;
        this.lastCause = lastCause;
        this.secondsUntilNextAttempt = secondsUntilNextAttempt;
        this.occupants = occupants;
    }

    /**
     * Returns the state that the page shows for a federation: its phase from the profile's model.
     *
     * @param federation the federation.
     * @return the state, in lower case: joining, federated, waiting or interrupted.
     */
    @Nonnull
    static String stateOf( @Nonnull final FMUCFederation federation )
    {
        return federation.getPhase().name().toLowerCase( Locale.ROOT );
    }

    static FederationStatus of( @Nonnull final FMUCFederation federation, final int occupants, @Nonnull final Instant now )
    {
        final Instant lastReceived = federation.getLastReceived();
        final Instant nextAttempt = federation.getPhase() == FMUCFederation.Phase.WAITING ? federation.getNextAttempt() : null;
        return new FederationStatus(
            federation.getPeer(),
            federation.getRole() == FMUCFederation.Role.JOINING,
            stateOf( federation ),
            lastReceived == null ? null : Math.max( 0, Duration.between( lastReceived, now ).getSeconds() ),
            federation.getLastCause(),
            nextAttempt == null ? null : Math.max( 0, Duration.between( now, nextAttempt ).getSeconds() ),
            occupants );
    }

    /**
     * @return the bare address of the other room.
     */
    @Nonnull
    public JID getPeer() {
        return peer;
    }

    /**
     * @return true when this room joins the other room (its outbound peer); false when the other room joined this one.
     */
    public boolean isOutbound() {
        return outbound;
    }

    /**
     * @return the state from the profile's model, in lower case: joining, federated, waiting or interrupted.
     */
    @Nonnull
    public String getState() {
        return state;
    }

    /**
     * @return how many seconds ago anything was last received from the other room, or null when nothing was.
     */
    @Nullable
    public Long getSecondsSinceLastReceived() {
        return secondsSinceLastReceived;
    }

    /**
     * @return the reason for the last change of state, or null when there is none.
     */
    @Nullable
    public String getLastCause() {
        return lastCause;
    }

    /**
     * @return the key in openfire_i18n.properties of the text with which the admin console shows the reason for the
     * last change of state, or null when there is none. The text takes {@link #getLastCauseParameters()}.
     */
    @Nullable
    public String getLastCauseKey() {
        final FMUCCause.Description description = FMUCCause.describe( lastCause );
        return description == null ? null : description.key();
    }

    /**
     * @return the details of the reason for the last change of state, in the order in which the text of
     * {@link #getLastCauseKey()} takes them; empty when there is no reason or it has no details. A detail can come
     * from the other room (the reason it gave for a refusal), so the page escapes it.
     */
    @Nonnull
    public List<String> getLastCauseParameters() {
        final FMUCCause.Description description = FMUCCause.describe( lastCause );
        return description == null ? List.of() : description.parameters();
    }

    /**
     * @return in how many seconds this room next asks to join the other room, or null when no attempt is scheduled.
     */
    @Nullable
    public Long getSecondsUntilNextAttempt() {
        return secondsUntilNextAttempt;
    }

    /**
     * @return how many occupants the room knows through the other room.
     */
    public int getOccupants() {
        return occupants;
    }
}
