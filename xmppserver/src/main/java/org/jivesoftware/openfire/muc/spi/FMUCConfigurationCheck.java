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

import org.jivesoftware.openfire.muc.MUCRoom;
import org.xmpp.packet.JID;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.List;
import java.util.Set;

/**
 * Finds the federation settings of a room that keep it from federating (R89), so that the room's federation page of
 * the admin console can say what to change. A room that cannot federate because it has no room to join and permits
 * none to join it is also logged once when it starts (see FMUCHandler).
 *
 * @author Matthew Vivian
 */
public final class FMUCConfigurationCheck
{
    /**
     * A federation setting of a room that keeps it from federating.
     */
    public enum Warning
    {
        /**
         * Federation is switched on for the room, but it has no room to join and permits no room to join it.
         */
        NO_PEER("muc.room.federation.warning.no_peer"),

        /**
         * The room is configured to join a room in primary-replica mode, which is not supported.
         */
        PRIMARY_REPLICA("muc.room.federation.primary_replica_warning"),

        /**
         * The room has a room to join or rooms permitted to join it, but federation is switched off for it.
         */
        ROOM_SWITCHED_OFF("muc.room.federation.warning.switched_off");

        private final String key;

        Warning(@Nonnull final String key) {
            this.key = key;
        }

        /**
         * Returns the key of the warning's message in the admin console's resource bundle.
         *
         * @return the key.
         */
        @Nonnull
        public String getKey() {
            return key;
        }
    }

    private FMUCConfigurationCheck() {
    }

    /**
     * Returns the warnings that apply to a room's federation settings.
     *
     * @param room the room.
     * @return the warnings, empty when the settings let the room federate.
     */
    @Nonnull
    public static List<Warning> of(@Nonnull final MUCRoom room) {
        return of(room.isFmucEnabled(), room.getFmucOutboundNode(), room.getFmucOutboundMode(), room.getFmucInboundNodes());
    }

    /**
     * Returns the warnings that apply to a room's federation settings.
     *
     * @param federationEnabled whether federation is switched on for the room.
     * @param outboundPeer the room that the room is configured to join, or null.
     * @param outboundMode the mode in which it joins that room, or null.
     * @param permitted the rooms permitted to join it, or null when the list is unset.
     * @return the warnings, empty when the settings let the room federate.
     */
    @Nonnull
    public static List<Warning> of(final boolean federationEnabled, @Nullable final JID outboundPeer, @Nullable final FMUCMode outboundMode, @Nullable final Set<JID> permitted) {
        final boolean hasPermitted = permitted != null && !permitted.isEmpty();
        if (!federationEnabled) {
            return outboundPeer != null || hasPermitted ? List.of(Warning.ROOM_SWITCHED_OFF) : List.of();
        }
        if (outboundPeer == null) {
            return hasPermitted ? List.of() : List.of(Warning.NO_PEER);
        }
        return outboundMode == FMUCMode.MasterSlave ? List.of(Warning.PRIMARY_REPLICA) : List.of();
    }
}
