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

import org.jivesoftware.openfire.muc.MUCOccupant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Clock;

/**
 * Sends, routes and returns the private messages that cross a federation (R23, R30, R31): a private message of a local
 * occupant to an occupant known through a node, a private message that a node sends for one of its occupants, and a
 * private message that a node returns because it could not be delivered there.
 *
 * It is one part of a {@link FMUCHandler}, built with it for each call and sharing its room. It reaches the room's
 * federations and the sending of stanzas through that handler. Every method is to be invoked by the handler while it
 * holds the monitor of the room's state.
 *
 * @author Matthew Vivian
 */
class FMUCPrivateMessages
{
    /**
     * Logs under the handler's name, as the rest of FMUC does, so that the log settings that an administrator made for
     * FMUC cover what this part logs.
     */
    private static final Logger Log = LoggerFactory.getLogger( FMUCHandler.class );

    /**
     * The value of a room's setting of who may send private messages that lets anyone send them.
     */
    private static final String ANYONE_MAY_SEND_PRIVATE_MESSAGES = "anyone";

    /**
     * The handler of which this is a part, through which the room's federations and outgoing stanzas are reached.
     */
    private final FMUCHandler handler;

    /**
     * The room for which the handler operates.
     */
    private final FMUCRoom room;

    /**
     * The source of the current time.
     */
    private final Clock clock;

    /**
     * Creates the part of a handler that handles private messages.
     *
     * @param handler the handler of which this is a part.
     * @param room the room for which the handler operates.
     * @param clock the source of the current time.
     */
    FMUCPrivateMessages( @Nonnull final FMUCHandler handler, @Nonnull final FMUCRoom room, @Nonnull final Clock clock )
    {
        this.handler = handler;
        this.room = room;
        this.clock = clock;
    }

    /**
     * Returns whether a message that the room hands to the handler is a private message: one that is not a groupchat
     * message or an error, addressed to an occupant's nickname.
     *
     * @param message the message.
     * @return true for a private message.
     */
    static boolean isPrivateMessage( @Nonnull final Message message )
    {
        return message.getType() != Message.Type.groupchat && message.getType() != Message.Type.error
            && message.getTo() != null && message.getTo().getResource() != null;
    }

    /**
     * Returns the occupant that holds a nickname in the room, compared without regard to case.
     *
     * @param nickname the nickname.
     * @return the occupant, or null when no occupant holds it.
     */
    @Nullable
    private MUCOccupant occupantWithNickname( @Nullable final String nickname )
    {
        if ( nickname == null ) {
            return null;
        }
        for ( final MUCOccupant occupant : room.getOccupants() ) {
            if ( FMUCHandler.sameNickname( nickname, occupant.getNickname() ) ) {
                return occupant;
            }
        }
        return null;
    }

    /**
     * Sends a private message of a local occupant to an occupant known through a node (R30): to that occupant's
     * nickname in the room of the node it is known through, from the sender's occupant address, with 'fmuc from' the
     * sender's real address. Never to the occupant's real address (R23). The room has applied its own rule on who may
     * send private messages before it hands the message over. A message for an occupant that is not known through a
     * node, or whose federation does not let anything be sent, is not sent.
     *
     * @param message the private message, as the room hands it over.
     * @param sender the local occupant that sent it.
     */
    void sendPrivateMessage( @Nonnull final Message message, @Nonnull final MUCOccupant sender )
    {
        final MUCOccupant recipient = occupantWithNickname( message.getTo().getResource() );
        if ( recipient == null || recipient.getFmucNode() == null || sender.getUserAddress() == null || sender.getOccupantJID() == null ) {
            Log.trace( "(room: '{}'): Not sending a private message that is not for an occupant known through another node: {}", room.getJID(), message.toXML() );
            return;
        }
        final FMUCFederation federation = handler.federationWith( recipient.getFmucNode() );
        if ( federation == null ) {
            Log.debug( "(room: '{}'): Not sending a private message to '{}': the room has no federation with '{}'.", room.getJID(), recipient.getNickname(), recipient.getFmucNode() );
            return;
        }
        final Message toSend = FMUCStanzas.enrich( message, sender.getUserAddress(), clock.instant(), null );
        toSend.setFrom( sender.getOccupantJID() );
        toSend.setTo( new JID( recipient.getFmucNode().getNode(), recipient.getFmucNode().getDomain(), recipient.getNickname() ) );
        handler.sendVia( federation, toSend );
    }

    /**
     * Routes a private message that a node sent for one of the occupants known through it (R30, R31). A message for a
     * local occupant is delivered to them from the sender's occupant address in the local room; one for an occupant
     * known through another node is passed on to that node; one for a nickname that is not in the room is returned to
     * the sending node as an error ('item-not-found') with its 'fmuc' element. A message whose sender the room does not
     * know through the sending node is dropped (R44), and so is one for an occupant known through the sending node.
     *
     * @param node the bare address of the node that sent the message.
     * @param message the message.
     * @param parsed the message as parsed.
     */
    void routePrivateMessage( @Nonnull final JID node, @Nonnull final Message message, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final MUCOccupant sender = handler.occupantThrough( node, parsed.author() );
        if ( sender == null ) {
            handler.dropped( message.getFrom(), message, "Dropping a private message from '{}' for '{}', which the room does not know through that node.", node, parsed.author() );
            return;
        }
        final MUCOccupant recipient = occupantWithNickname( message.getTo().getResource() );
        if ( recipient == null ) {
            // R31: returned to the address it came from, from the address it was sent to, keeping its 'fmuc' element so
            // that the node can find its occupant.
            returnPrivateMessage( node, message, PacketError.Condition.item_not_found );
            return;
        }
        if ( recipient.getFmucNode() == null ) {
            // R30: the room's own rule on who may send private messages applies before delivery to a local occupant. A
            // remote occupant's announced role counts for nothing but voice and the subject (R39), so only a room that
            // lets anyone send private messages delivers one from another node; any other refuses it as forbidden.
            if ( !ANYONE_MAY_SEND_PRIVATE_MESSAGES.equals( room.getPrivateMessagePolicy() ) ) {
                handler.dropped( message.getFrom(), message, "Refusing a private message from '{}' by '{}': this room lets '{}' send private messages.", node, sender.getUserAddress(), room.getPrivateMessagePolicy() );
                returnPrivateMessage( node, message, PacketError.Condition.forbidden );
                return;
            }
            final Message stripped = FMUCHandler.withOccupantId( FMUCStanzas.strip( message ), sender );
            stripped.setFrom( sender.getOccupantJID() );
            stripped.setTo( recipient.getOccupantJID() );
            room.deliverFederatedPrivateMessage( stripped, sender, recipient );
            return;
        }
        if ( recipient.getFmucNode().equals( node ) ) {
            handler.dropped( message.getFrom(), message, "Dropping a private message from '{}' for '{}', an occupant known through that same node.", node, recipient.getNickname() );
            return;
        }
        final FMUCFederation other = handler.federationWith( recipient.getFmucNode() );
        if ( other == null ) {
            Log.debug( "(room: '{}'): Not passing on a private message to '{}': the room has no federation with '{}'.", room.getJID(), recipient.getNickname(), recipient.getFmucNode() );
            return;
        }
        final Message toSend = FMUCHandler.withOccupantId( FMUCStanzas.enrich( message, sender.getUserAddress(), clock.instant(), null ), sender );
        toSend.setFrom( sender.getOccupantJID() );
        toSend.setTo( new JID( recipient.getFmucNode().getNode(), recipient.getFmucNode().getDomain(), recipient.getNickname() ) );
        handler.sendVia( other, toSend );
    }

    /**
     * Returns a private message that a node sent to the address it came from, from the address it was sent to, as an
     * error with the given condition, keeping its 'fmuc' element so that the node can find its occupant (R30, R31).
     *
     * @param node the bare address of the node that sent the message.
     * @param message the message as received.
     * @param condition the condition of the error.
     */
    private void returnPrivateMessage( @Nonnull final JID node, @Nonnull final Message message, @Nonnull final PacketError.Condition condition )
    {
        final Message error = message.createCopy();
        error.setType( Message.Type.error );
        error.setError( condition );
        error.setFrom( message.getTo() );
        error.setTo( message.getFrom() );
        final FMUCFederation federation = handler.federationWith( node );
        if ( federation != null ) {
            handler.sendVia( federation, error );
        }
    }

    /**
     * Handles an error with an 'fmuc' element that a node returned (R31): a private message that could not be delivered
     * there, which comes back as a message with the condition 'item-not-found'. When 'fmuc from' names a local occupant, the error is delivered to them, without the 'fmuc' element, from
     * the occupant address in the local room that the message was sent to. When it names an occupant known through
     * another node, the error is passed back to that node. Any other error is logged and changes nothing (R55).
     *
     * @param node the bare address of the node that returned the error.
     * @param stanza the error stanza.
     * @param parsed the error as parsed.
     */
    void returnedPrivateMessage( @Nonnull final JID node, @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        if ( !( stanza instanceof Message ) || parsed.error() != PacketError.Condition.item_not_found || parsed.author() == null || parsed.nickname() == null ) {
            Log.debug( "(room: '{}'): An error returned by '{}' changes nothing: {}", room.getJID(), node, stanza.toXML() );
            return;
        }
        // A node returns only what was sent to one of its own occupants: the nickname it comes from must be held by an
        // occupant known through that node (R44), or anything could be delivered to any local occupant from any name.
        final MUCOccupant returnedBy = occupantWithNickname( parsed.nickname() );
        if ( returnedBy == null || !node.equals( returnedBy.getFmucNode() ) ) {
            handler.dropped( stanza.getFrom(), stanza, "Dropping an error returned by '{}' from '{}', which is not the nickname of an occupant known through that node.", node, parsed.nickname() );
            return;
        }
        final JID from = new JID( room.getJID().getNode(), room.getJID().getDomain(), parsed.nickname() );
        for ( final MUCOccupant occupant : room.getOccupants() ) {
            if ( !parsed.author().equals( occupant.getUserAddress() ) ) {
                continue;
            }
            if ( occupant.getFmucNode() == null ) {
                final Message error = FMUCStanzas.strip( (Message) stanza );
                error.setFrom( from );
                error.setTo( occupant.getUserAddress() );
                occupant.send( error );
                return;
            }
            if ( !occupant.getFmucNode().equals( node ) ) {
                final FMUCFederation other = handler.federationWith( occupant.getFmucNode() );
                if ( other != null ) {
                    final Message error = (Message) stanza.createCopy();
                    error.setFrom( from );
                    error.setTo( new JID( occupant.getFmucNode().getNode(), occupant.getFmucNode().getDomain(), occupant.getNickname() ) );
                    handler.sendVia( other, error );
                }
                return;
            }
        }
        Log.debug( "(room: '{}'): An error returned by '{}' names no occupant that it can be given to: {}", room.getJID(), node, stanza.toXML() );
    }
}
