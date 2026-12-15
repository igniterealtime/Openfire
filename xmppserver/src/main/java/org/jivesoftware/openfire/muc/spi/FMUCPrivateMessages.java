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
import java.time.Instant;
import java.util.Iterator;
import java.util.Objects;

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
     * The settings that govern each federation, which give how long a relayed private message is remembered.
     */
    private final FMUCSettings.Source settings;

    /**
     * What the room keeps on this server only, which holds the private messages that it recently relayed.
     */
    private final FMUCRoomLocalState local;

    /**
     * Creates the part of a handler that handles private messages.
     *
     * @param handler the handler of which this is a part.
     * @param room the room for which the handler operates.
     * @param clock the source of the current time.
     * @param settings the settings that govern each federation.
     * @param local what the room keeps on this server only.
     */
    FMUCPrivateMessages( @Nonnull final FMUCHandler handler, @Nonnull final FMUCRoom room, @Nonnull final Clock clock, @Nonnull final FMUCSettings.Source settings, @Nonnull final FMUCRoomLocalState local )
    {
        this.handler = handler;
        this.room = room;
        this.clock = clock;
        this.settings = settings;
        this.local = local;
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
            if ( Log.isTraceEnabled() ) {
                Log.trace( "(room: '{}'): Not sending a private message that is not for an occupant known through another node: {}", room.getJID(), message.toXML() );
            }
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
        relayed( recipient.getFmucNode(), recipient.getNickname(), sender.getUserAddress(), toSend.getID() );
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
        final Message toSend = FMUCStanzas.enrich( message, sender.getUserAddress(), clock.instant(), null );
        toSend.setFrom( sender.getOccupantJID() );
        toSend.setTo( new JID( recipient.getFmucNode().getNode(), recipient.getFmucNode().getDomain(), recipient.getNickname() ) );
        relayed( recipient.getFmucNode(), recipient.getNickname(), sender.getUserAddress(), toSend.getID() );
        handler.sendVia( other, toSend );
    }

    /**
     * Remembers a private message that the room relays to a node, so that an error that the node returns for it can be
     * given to its sender (R31). The oldest are forgotten first once {@link FMUCLimits#REMEMBERED_MESSAGES}
     * are remembered.
     *
     * @param node the bare address of the node that it is sent to.
     * @param nickname the nickname that it is sent to.
     * @param sender the real address of the occupant that sent it.
     * @param id the 'id' of the message, or null.
     */
    private void relayed( @Nonnull final JID node, @Nonnull final String nickname, @Nonnull final JID sender, @Nullable final String id )
    {
        forgetExpiredRelays();
        final int limit = FMUCLimits.REMEMBERED_MESSAGES.get();
        while ( local.relayedPrivateMessages.size() >= limit ) {
            local.relayedPrivateMessages.removeFirst();
        }
        local.relayedPrivateMessages.addLast( new FMUCRoomLocalState.RelayedPrivateMessage( node, nickname, sender, id, clock.instant() ) );
    }

    /**
     * Forgets the relayed private messages that were sent longer ago than the link timeout of their node: an error for
     * one of them is no longer expected.
     */
    private void forgetExpiredRelays()
    {
        final Instant now = clock.instant();
        local.relayedPrivateMessages.removeIf( relay -> !now.isBefore( relay.sentAt().plus( settings.forPeer( relay.node().getDomain() ).linkTimeout() ) ) );
    }

    /**
     * Returns whether the room recently relayed a private message to a node (R31), and forgets it: the one sent to the
     * given nickname with the given 'id', for the occupant that an error is addressed to.
     *
     * @param node the bare address of the node that returned an error.
     * @param nickname the nickname that the error comes from.
     * @param sender the real address of the occupant that the error is for.
     * @param id the 'id' of the error.
     * @return true when such a message was relayed and not yet forgotten.
     */
    private boolean takeRelayed( @Nonnull final JID node, @Nonnull final String nickname, @Nonnull final JID sender, @Nullable final String id )
    {
        forgetExpiredRelays();
        final Iterator<FMUCRoomLocalState.RelayedPrivateMessage> relays = local.relayedPrivateMessages.iterator();
        while ( relays.hasNext() ) {
            final FMUCRoomLocalState.RelayedPrivateMessage relay = relays.next();
            if ( relay.node().equals( node ) && FMUCHandler.sameNickname( nickname, relay.nickname() )
                && relay.sender().equals( sender ) && Objects.equals( relay.id(), id ) ) {
                relays.remove();
                return true;
            }
        }
        return false;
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
     * there, such as one that the node returns with the condition 'item-not-found' because the nickname is not in its
     * room. 'fmuc from' names the occupant that the error is for. Any other error is logged and changes nothing (R55).
     *
     * @param node the bare address of the node that returned the error.
     * @param stanza the error stanza.
     * @param parsed the error as parsed.
     */
    void returnedPrivateMessage( @Nonnull final JID node, @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        if ( !( stanza instanceof Message ) || parsed.author() == null || parsed.nickname() == null ) {
            if ( Log.isDebugEnabled() ) {
                Log.debug( "(room: '{}'): An error returned by '{}' changes nothing: {}", room.getJID(), node, stanza.toXML() );
            }
            return;
        }
        giveBack( node, (Message) stanza, parsed.nickname(), parsed.author(), true );
    }

    /**
     * Handles an error that a node, or a server on its behalf, returned for a private message that this room relayed to
     * it (R31), whatever its condition: it comes from the nickname that the message was sent to, and is addressed to
     * the occupant address of the sender in this room. An error that is not for such a message is left to the caller,
     * and nothing is logged for it.
     *
     * @param node the bare address of the node that returned the error.
     * @param error the error stanza.
     * @param authorOrNull the real address that 'fmuc from' names, or null when the error has no 'fmuc' element, in
     *                     which case the sender is the occupant that the error is addressed to.
     * @return true when the error is for a private message that the room recently relayed to that node, and was given
     * to its sender; false when it is not.
     */
    boolean returnedForRelayed( @Nonnull final JID node, @Nonnull final Message error, @Nullable final JID authorOrNull )
    {
        final String nickname = error.getFrom() == null ? null : error.getFrom().getResource();
        JID author = authorOrNull;
        if ( author == null ) {
            final MUCOccupant sender = error.getTo() == null ? null : occupantWithNickname( error.getTo().getResource() );
            author = sender == null ? null : sender.getUserAddress();
        }
        if ( nickname == null || author == null ) {
            return false;
        }
        return giveBack( node, error, nickname, author, false );
    }

    /**
     * Gives an error that a node returned for a private message to the occupant that sent it (R31): to a local
     * occupant from the occupant address in the local room that the message was sent to, or back to the node of an
     * occupant known through another node. Only an error for a private message that the room relayed to that nickname
     * in that node's room, for that occupant, within the link timeout, is given, and then once: a node cannot use an
     * error to deliver words to a local occupant outside the room's rule on private messages (R30). What is given is
     * the error alone, with the 'id' of the message: nothing else that the node put in it.
     *
     * @param node the bare address of the node that returned the error.
     * @param stanza the error as received.
     * @param nickname the nickname that the message was sent to.
     * @param author the real address of the occupant that sent the message.
     * @param logDrop true when an error for a message that the room did not relay is to be logged as dropped.
     * @return true when the error was for a message that the room relayed, false when it was not.
     */
    private boolean giveBack( @Nonnull final JID node, @Nonnull final Message stanza, @Nonnull final String nickname, @Nonnull final JID author, final boolean logDrop )
    {
        if ( !takeRelayed( node, nickname, author, stanza.getID() ) ) {
            if ( logDrop ) {
                handler.dropped( stanza.getFrom(), stanza, "Dropping an error returned by '{}' from '{}': this room relayed no private message to that nickname for that occupant.", node, nickname );
            }
            return false;
        }
        final JID from = new JID( room.getJID().getNode(), room.getJID().getDomain(), nickname );
        for ( final MUCOccupant occupant : room.getOccupants() ) {
            if ( !author.equals( occupant.getUserAddress() ) ) {
                continue;
            }
            if ( occupant.getFmucNode() == null ) {
                final Message error = errorOnly( stanza );
                error.setFrom( from );
                error.setTo( occupant.getUserAddress() );
                occupant.send( error );
                return true;
            }
            if ( !occupant.getFmucNode().equals( node ) ) {
                final FMUCFederation other = handler.federationWith( occupant.getFmucNode() );
                if ( other != null ) {
                    final Message error = errorOnly( stanza );
                    error.setFrom( from );
                    error.setTo( new JID( occupant.getFmucNode().getNode(), occupant.getFmucNode().getDomain(), occupant.getNickname() ) );
                    error.getElement().addElement( FMUCStanzas.FMUC ).addAttribute( "from", author.toString() );
                    handler.sendVia( other, error );
                }
                return true;
            }
        }
        if ( Log.isDebugEnabled() ) {
            Log.debug( "(room: '{}'): An error returned by '{}' names no occupant that it can be given to: {}", room.getJID(), node, stanza.toXML() );
        }
        return true;
    }

    /**
     * Returns a message of type 'error' that holds only the 'id' and the error element of an error that a node
     * returned, without its addresses.
     *
     * @param stanza the error as received.
     * @return the error alone.
     */
    @Nonnull
    private static Message errorOnly( @Nonnull final Message stanza )
    {
        final Message error = new Message();
        error.setType( Message.Type.error );
        error.setID( stanza.getID() );
        final PacketError returned = stanza.getError();
        if ( returned != null ) {
            error.getElement().add( returned.getElement().createCopy() );
        }
        return error;
    }
}
