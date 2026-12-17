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

import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.xmpp.packet.JID;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;

/**
 * Decides which rooms may federate with a room, and what a peer may claim (R3, R42 to R49): whether a room may join,
 * whether a room that is not federated is told so, whether a node may announce or attribute history to an address,
 * and whether a time that a node states is acceptable.
 *
 * It is one part of a {@link FMUCHandler}, built with it for each call and reading only the room's settings and
 * occupants. It changes nothing and sends nothing: the handler acts on what it decides.
 *
 * @author Matthew Vivian
 */
class FMUCPeerPolicy
{
    /**
     * The room for which the handler operates.
     */
    private final FMUCRoom room;

    /**
     * Creates the part of a handler that decides what peers may do.
     *
     * @param room the room for which the handler operates.
     */
    FMUCPeerPolicy( @Nonnull final FMUCRoom room )
    {
        this.room = room;
    }

    /**
     * Decides whether a room may join the local room (R2, R3). A room may join only when its bare address is on the
     * list of permitted rooms; an unset or empty list permits no room. A room never federates with itself, and does
     * not accept a join from the room that it is itself configured to join.
     *
     * @param joiningPeer the bare address of the room that asks to join.
     * @return the reason for refusing the room, or null when it may join.
     */
    @Nullable
    String refusalReason( @Nonnull final JID joiningPeer )
    {
        if ( joiningPeer.equals( room.getJID() ) ) {
            return "A room does not federate with itself.";
        }
        final JID outboundPeer = room.getOutboundPeer();
        if ( outboundPeer != null && joiningPeer.equals( outboundPeer.asBareJID() ) ) {
            return "This room is configured to join " + joiningPeer + ", so it does not accept a join from that room.";
        }
        if ( !isPermitted( joiningPeer ) ) {
            return "This room does not permit " + joiningPeer + " to join it.";
        }
        return null;
    }

    /**
     * Returns whether a room is on the list of rooms that are permitted to join the local room (R3).
     *
     * @param peer the bare address of the room.
     * @return true when the room is listed.
     */
    boolean isPermitted( @Nonnull final JID peer )
    {
        final Set<JID> permitted = room.getPermittedNodes();
        return permitted != null && permitted.contains( peer );
    }

    /**
     * Decides whether a new history message may be accepted from a node (R46): a peer cannot add to the room's
     * permanent record words attributed to an occupant that the room knows locally or through another node, or to a
     * user of a domain that this server hosts.
     *
     * @param node the bare address of the node that sent the message.
     * @param parsed the message as parsed.
     * @return the reason for refusing it, or null when it may be accepted.
     */
    @Nullable
    String historyRefusal( @Nonnull final JID node, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final JID author = parsed.author();
        if ( isOfThisServer( author ) ) {
            return "its author is a user of this server";
        }
        if ( room.isNicknameReserved( parsed.nickname() ) ) {
            return "its nickname is reserved for a member of this room";
        }
        for ( final MUCOccupant occupant : room.getOccupants() ) {
            if ( node.equals( occupant.getFmucNode() ) ) {
                continue;
            }
            if ( author.equals( occupant.getUserAddress() ) ) {
                return "its author is an occupant that the room knows other than through that node";
            }
            if ( FMUCHandler.sameNickname( parsed.nickname(), occupant.getNickname() ) ) {
                return "its nickname is held by an occupant that the room knows other than through that node";
            }
        }
        return null;
    }

    /**
     * Returns whether an address is on a domain that this server hosts: its own XMPP domain, or the domain of one of
     * its components (such as a conference service, whose occupant addresses name the users of its rooms). A node may
     * not announce such an address (R44), nor attribute history to it (R46).
     *
     * @param address an address that a node sent.
     * @return true when the address belongs to this server.
     */
    static boolean isOfThisServer( @Nonnull final JID address )
    {
        final XMPPServer server = XMPPServer.getInstance();
        return server.isLocal( address ) || server.matchesComponent( address );
    }

    /**
     * Returns whether a room that is not federated with this room is answered with an end notice when it sends a
     * stanza or a ping (R48, R60), and whether a ping from it is for FMUC: a room on the permitted list, or the outbound
     * peer.
     *
     * @param peer the bare address of the room.
     * @return true when the room is permitted or is the outbound peer.
     */
    boolean isPermittedOrOutboundPeer( @Nonnull final JID peer )
    {
        final JID outboundPeer = room.getOutboundPeer() == null ? null : room.getOutboundPeer().asBareJID();
        return isPermitted( peer ) || peer.equals( outboundPeer );
    }

    /**
     * Returns whether a time that a node states is more than the allowed difference between clocks ahead of the local
     * clock (R49).
     *
     * @param stated the time that the node states.
     * @param now the current time.
     * @return true when the time is too far ahead.
     */
    static boolean isTooFarAhead( @Nonnull final Instant stated, @Nonnull final Instant now )
    {
        final Duration limit = FMUCLimits.MAX_CLOCK_AHEAD.get();
        return limit != null && stated.isAfter( now.plus( limit ) );
    }
}
