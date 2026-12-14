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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Reads and checks the federation settings (XEP-0289) that an administrator submits on the Federation page of a room
 * in the admin console (R70): the room that the room joins (its outbound peer) and the rooms that may join it (one
 * bare room address on each line).
 *
 * Refused are: an address that is not a bare room address (it must have a node and no resource), the room's own
 * address, and an outbound peer that is also on the list of rooms that may join the room.
 *
 * @author Matthew Vivian
 */
public final class RoomFederationForm
{
    /**
     * The outbound peer is not a valid address.
     */
    public static final String OUTBOUND_INVALID = "outbound_invalid";

    /**
     * The outbound peer is not a bare room address.
     */
    public static final String OUTBOUND_NOT_BARE_ROOM = "outbound_not_bare_room";

    /**
     * The outbound peer is the room itself.
     */
    public static final String OUTBOUND_SELF = "outbound_self";

    /**
     * The outbound peer is also on the list of rooms that may join the room.
     */
    public static final String OUTBOUND_PERMITTED = "outbound_permitted";

    /**
     * A line of the list of rooms that may join the room is not a valid address.
     */
    public static final String PERMITTED_INVALID = "permitted_invalid";

    /**
     * A line of the list of rooms that may join the room is not a bare room address.
     */
    public static final String PERMITTED_NOT_BARE_ROOM = "permitted_not_bare_room";

    /**
     * The list of rooms that may join the room names the room itself.
     */
    public static final String PERMITTED_SELF = "permitted_self";

    private final JID outboundPeer;
    private final Set<JID> permittedRooms;
    private final Map<String, String> errors;

    private RoomFederationForm( @Nullable final JID outboundPeer, @Nullable final Set<JID> permittedRooms, @Nonnull final Map<String, String> errors )
    {
        this.outboundPeer = outboundPeer;
        this.permittedRooms = permittedRooms;
        this.errors = Collections.unmodifiableMap( errors );
    }

    /**
     * Reads the submitted settings.
     *
     * @param room the address of the room whose settings these are.
     * @param outboundPeer the submitted outbound peer: null or blank for none.
     * @param permittedRooms the submitted list of rooms that may join the room, one on each line; null when the form did
     *                       not include the field, in which case the list is left unchanged.
     * @param currentPermittedRooms the list as it stands, which the outbound peer is checked against when the form
     *                              leaves the list unchanged (can be null).
     * @return the settings that were read, and the reasons for refusing them, if any.
     */
    @Nonnull
    public static RoomFederationForm parse( @Nonnull final JID room, @Nullable final String outboundPeer, @Nullable final String permittedRooms, @Nullable final Set<JID> currentPermittedRooms )
    {
        final JID roomAddress = room.asBareJID();
        final Map<String, String> errors = new LinkedHashMap<>();

        Set<JID> permitted = null;
        if ( permittedRooms != null ) {
            permitted = new LinkedHashSet<>();
            for ( final String line : permittedRooms.split( "\\R" ) ) {
                final String value = line.trim();
                if ( value.isEmpty() ) {
                    continue;
                }
                final JID address = parseAddress( value );
                if ( address == null ) {
                    errors.putIfAbsent( PERMITTED_INVALID, value );
                } else if ( !isBareRoomAddress( address ) ) {
                    errors.putIfAbsent( PERMITTED_NOT_BARE_ROOM, value );
                } else if ( address.equals( roomAddress ) ) {
                    errors.putIfAbsent( PERMITTED_SELF, value );
                } else {
                    permitted.add( address );
                }
            }
        }

        JID outbound = null;
        final String outboundValue = outboundPeer == null ? "" : outboundPeer.trim();
        if ( !outboundValue.isEmpty() ) {
            final JID address = parseAddress( outboundValue );
            if ( address == null ) {
                errors.put( OUTBOUND_INVALID, outboundValue );
            } else if ( !isBareRoomAddress( address ) ) {
                errors.put( OUTBOUND_NOT_BARE_ROOM, outboundValue );
            } else if ( address.equals( roomAddress ) ) {
                errors.put( OUTBOUND_SELF, outboundValue );
            } else {
                final Set<JID> checkedAgainst = permittedRooms != null ? permitted : currentPermittedRooms;
                if ( checkedAgainst != null && checkedAgainst.contains( address ) ) {
                    errors.put( OUTBOUND_PERMITTED, outboundValue );
                } else {
                    outbound = address;
                }
            }
        }

        return new RoomFederationForm( outbound, permitted, errors );
    }

    /**
     * Parses an address as an administrator typed it.
     *
     * @param value the trimmed value.
     * @return the address, or null when the value is not a valid address.
     */
    @Nullable
    private static JID parseAddress( @Nonnull final String value )
    {
        if ( value.chars().anyMatch( Character::isWhitespace ) ) {
            return null;
        }
        try {
            return new JID( value );
        } catch ( final IllegalArgumentException e ) {
            return null;
        }
    }

    private static boolean isBareRoomAddress( @Nonnull final JID address )
    {
        return address.getNode() != null && !address.getNode().isEmpty() && address.getResource() == null;
    }

    /**
     * @return the outbound peer that was submitted, or null when none was (or it was refused).
     */
    @Nullable
    public JID getOutboundPeer() {
        return outboundPeer;
    }

    /**
     * @return the rooms that may join the room, in the order entered, or null when the form left the list unchanged.
     */
    @Nullable
    public Set<JID> getPermittedRooms() {
        return permittedRooms;
    }

    /**
     * @return the reasons for refusing the settings, by kind, each with the value that was refused; empty when the
     * settings may be saved.
     */
    @Nonnull
    public Map<String, String> getErrors() {
        return errors;
    }

    /**
     * @return true when the settings may be saved.
     */
    public boolean isValid() {
        return errors.isEmpty();
    }
}
