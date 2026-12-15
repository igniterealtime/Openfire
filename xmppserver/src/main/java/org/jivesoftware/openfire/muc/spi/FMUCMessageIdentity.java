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

import org.dom4j.Element;
import org.jivesoftware.openfire.muc.HistoryRequest;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Remembers the messages that a room accepted and recognises them again by either of their two keys (R28), and holds
 * what FMUC does with the room's history (R35 to R37): the history that a join answer holds, the stanza with which a
 * message of it is sent, and the history that the room accepts from a node and passes on.
 *
 * It is one part of a {@link FMUCHandler}, built with it for each call and sharing its room and the state that the
 * coordinator of the room's service keeps for the room, which holds the memory of messages. It reaches the room's
 * other federations and the sending of stanzas through that handler, and asks the handler's peer policy whether a
 * history message may be accepted. Every method is to be invoked by the handler while it holds the monitor of the
 * room's state.
 *
 * @author Matthew Vivian
 */
class FMUCMessageIdentity
{
    /**
     * Logs under the handler's name, as the rest of FMUC does, so that the log settings that an administrator made for
     * FMUC cover what this part logs.
     */
    private static final Logger Log = LoggerFactory.getLogger( FMUCHandler.class );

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
     * Everything that FMUC remembers for the room, shared with the handler.
     */
    private final FMUCState state;

    /**
     * Creates the part of a handler that remembers messages and handles history.
     *
     * @param handler the handler of which this is a part.
     * @param room the room for which the handler operates.
     * @param clock the source of the current time.
     * @param state the state that FMUC keeps for the room.
     */
    FMUCMessageIdentity( @Nonnull final FMUCHandler handler, @Nonnull final FMUCRoom room, @Nonnull final Clock clock, @Nonnull final FMUCState state )
    {
        this.handler = handler;
        this.room = room;
        this.clock = clock;
        this.state = state;
    }

    // ================================================================================================================
    // Message identity (R28)
    // ================================================================================================================

    /**
     * Fills the memory of messages from the room's history, once: it is kept in memory only, so after a restart (or
     * when FMUC is first used for the room) the messages that the history holds are remembered by the keys they still
     * carry. A message stored before a restart, or before this profile existed, has no identity of its own and is
     * recognised by its second key. Where such a message came from is not known.
     *
     * A history that holds as many messages as the room keeps may have lost older messages that the room delivered,
     * which it can then no longer recognise: those are no later, by their original time, than the oldest message it
     * holds. A room that keeps no history can recognise no message that it delivered before now.
     */
    private void ensureMemory()
    {
        if ( state.isMemoryBuilt() ) {
            return;
        }
        state.memoryBuilt();
        final List<Message> history = room.getHistory( null );
        final int keeps = room.getHistoryLimit();
        if ( keeps <= 0 ) {
            state.forgetUntil( clock.instant() );
        } else if ( !history.isEmpty() && history.size() >= keeps ) {
            final Message oldest = history.get( 0 );
            final Instant original = FMUCStanzas.delayStamp( oldest ) != null ? FMUCStanzas.delayStamp( oldest ) : FMUCStanzas.acceptedStamp( oldest );
            if ( original != null ) {
                state.forgetUntil( original );
            }
        }
        final int limit = FMUCLimits.rememberedMessages( keeps );
        for ( final Message stored : history ) {
            if ( stored.getBody() == null ) {
                continue;
            }
            state.rememberMessage( new FMUCState.Remembered( FMUCStanzas.ownStanzaId( stored, room.getJID() ),
                FMUCStanzas.fallbackKey( stored ).orElse( null ), FMUCState.Source.UNKNOWN, null, null, FMUCStanzas.acceptedStamp( stored ) ), limit );
        }
    }

    /**
     * Returns what the room remembers of a message, matching either key (R28).
     *
     * @param originIdOrNull the identity of the message, or null.
     * @param message the message, whose nickname, 'id' attribute and body give the second key.
     * @return what is remembered, or null when the room does not hold the message.
     */
    @Nullable
    FMUCState.Remembered remembered( @Nullable final String originIdOrNull, @Nonnull final Message message )
    {
        return remembered( new Keys( originIdOrNull, message ) );
    }

    /**
     * The two keys by which a message is recognised (R28): its identity, and the second key, which is a digest of its
     * body and is computed only when it is first needed, once.
     */
    static final class Keys
    {
        private final String originId;
        private final Message message;
        private boolean fallbackKeyComputed;
        private String fallbackKey;

        /**
         * Creates the keys of a message. Nothing is computed yet.
         *
         * @param originIdOrNull the identity of the message, or null.
         * @param message the message, whose nickname, 'id' attribute and body give the second key.
         */
        Keys( @Nullable final String originIdOrNull, @Nonnull final Message message )
        {
            this.originId = originIdOrNull;
            this.message = message;
        }

        @Nullable
        String originId()
        {
            return originId;
        }

        @Nullable
        String fallbackKey()
        {
            if ( !fallbackKeyComputed ) {
                fallbackKey = FMUCStanzas.fallbackKey( message ).orElse( null );
                fallbackKeyComputed = true;
            }
            return fallbackKey;
        }
    }

    /**
     * Returns what the room remembers of a message, matching either key (R28). The second key is computed only when
     * the identity matches nothing.
     *
     * @param keys the keys of the message.
     * @return what is remembered, or null when the room does not hold the message.
     */
    @Nullable
    FMUCState.Remembered remembered( @Nonnull final Keys keys )
    {
        ensureMemory();
        return find( keys );
    }

    /**
     * Returns the remembered message that the keys match, computing the second key only when the identity matches
     * nothing. A message with an identity of its own matches by its second key only a message remembered without an
     * identity: one remembered with another identity is a different message that has the same nickname, 'id' attribute
     * and body, as when a client reuses stanza ids. The memory must be built.
     */
    @Nullable
    private FMUCState.Remembered find( @Nonnull final Keys keys )
    {
        if ( keys.originId() != null ) {
            final FMUCState.Remembered byIdentity = state.findMessage( keys.originId(), null );
            if ( byIdentity != null ) {
                return byIdentity;
            }
        }
        final FMUCState.Remembered bySecondKey = state.findMessage( null, keys.fallbackKey() );
        if ( bySecondKey != null && keys.originId() != null && bySecondKey.originId() != null ) {
            return null;
        }
        return bySecondKey;
    }

    /**
     * Remembers a message that the room accepted (R28).
     *
     * @param originIdOrNull the identity of the message, or null when it has none.
     * @param message the message, whose nickname, 'id' attribute and body give the second key.
     * @param node the bare address of the node it came from, or null for a message of a local occupant.
     * @param author the real address of its author.
     * @param acceptedAt the time at which the room accepted it.
     */
    void remember( @Nullable final String originIdOrNull, @Nonnull final Message message, @Nullable final JID node, @Nullable final JID author, @Nonnull final Instant acceptedAt )
    {
        remember( new Keys( originIdOrNull, message ), node, author, acceptedAt );
    }

    /**
     * Remembers a message that the room accepted (R28), by keys of which the second may already have been computed to
     * look the message up.
     *
     * @param keys the keys of the message.
     * @param node the bare address of the node it came from, or null for a message of a local occupant.
     * @param author the real address of its author.
     * @param acceptedAt the time at which the room accepted it.
     */
    void remember( @Nonnull final Keys keys, @Nullable final JID node, @Nullable final JID author, @Nonnull final Instant acceptedAt )
    {
        ensureMemory();
        state.rememberMessage( new FMUCState.Remembered( keys.originId(), keys.fallbackKey(),
            node == null ? FMUCState.Source.LOCAL : FMUCState.Source.NODE, node, author, acceptedAt ), FMUCLimits.rememberedMessages( room.getHistoryLimit() ) );
    }

    /**
     * Returns the identity of a message that a local occupant sent, and remembers the message (R28): the 'id' of the
     * stanza-id that the room gave it, or a new UUID where stanza ids are switched off.
     *
     * @param message the message, as the room broadcasts it.
     * @param sender the local occupant that sent it.
     * @return the identity of the message.
     */
    @Nonnull
    String identifyLocalMessage( @Nonnull final Message message, @Nonnull final MUCOccupant sender )
    {
        final String own = FMUCStanzas.ownStanzaId( message, room.getJID() );
        final String identity = own != null ? own : UUID.randomUUID().toString();
        remember( identity, message, null, sender.getUserAddress(), clock.instant() );
        return identity;
    }

    // ================================================================================================================
    // History (R35 to R37)
    // ================================================================================================================

    /**
     * A message in the history of the room, with what the room remembers of it.
     *
     * @param message the message as the room holds it.
     * @param remembered what the room remembers of it, or null when it remembers nothing.
     * @param acceptedAt the time at which the room accepted it: as remembered, otherwise the time that its last
     * delayed-delivery element states, or null when neither is known.
     */
    record HeldMessage( Message message, FMUCState.Remembered remembered, Instant acceptedAt ) {}

    /**
     * Returns the messages in the history of the room, oldest first, with what the room remembers of each.
     *
     * @return the history.
     */
    @Nonnull
    List<HeldMessage> heldHistory()
    {
        ensureMemory();
        final List<HeldMessage> result = new ArrayList<>();
        for ( final Message stored : room.getHistory( null ) ) {
            if ( stored.getBody() == null ) {
                continue;
            }
            final FMUCState.Remembered remembered = find( new Keys( FMUCStanzas.ownStanzaId( stored, room.getJID() ), stored ) );
            final Instant acceptedAt = remembered != null && remembered.acceptedAt() != null ? remembered.acceptedAt() : FMUCStanzas.acceptedStamp( stored );
            result.add( new HeldMessage( stored, remembered, acceptedAt ) );
        }
        return result;
    }

    /**
     * Returns the history that the answer to a join request holds (R35): all the history that the room holds, or, when
     * the request has a 'history' element, as much as that asks for, as it is honoured for a user, except that 'since'
     * and 'seconds' are compared with the time at which this room accepted each message.
     *
     * @param request the history that the request asked for, or null.
     * @return the history to send, oldest first.
     */
    @Nonnull
    List<HeldMessage> historyFor( @Nullable final HistoryRequest request )
    {
        final List<HeldMessage> all = heldHistory();
        if ( request == null || ( request.getMaxChars() < 0 && request.getMaxStanzas() < 0 && request.getSeconds() < 0 && request.getSince() == null ) ) {
            return all;
        }
        if ( request.getMaxChars() == 0 ) {
            return Collections.emptyList();
        }
        final Instant now = clock.instant();
        final Instant since = request.getSince() == null ? null : request.getSince().toInstant();
        final LinkedList<HeldMessage> result = new LinkedList<>();
        int characters = 0;
        int stanzas = 0;
        for ( int i = all.size() - 1; i >= 0; i-- ) {
            final HeldMessage held = all.get( i );
            final Instant acceptedAt = held.acceptedAt();
            if ( since != null && acceptedAt != null && acceptedAt.isBefore( since ) ) {
                continue;
            }
            if ( request.getSeconds() > -1 && acceptedAt != null && Duration.between( acceptedAt, now ).getSeconds() >= request.getSeconds() ) {
                continue;
            }
            characters += held.message().getBody().length();
            if ( request.getMaxChars() > -1 && characters > request.getMaxChars() ) {
                break;
            }
            stanzas++;
            if ( request.getMaxStanzas() > -1 && stanzas > request.getMaxStanzas() ) {
                break;
            }
            result.addFirst( held );
        }
        return result;
    }

    /**
     * Builds the stanza with which a message of the room's history is sent to another node (R35, R63): with its
     * original time, its author, the time this room accepted it and its identity where the room has one. A stored
     * message for which the room has no identity is sent without one.
     *
     * @param held the message.
     * @param to the address to send it to.
     * @return the stanza to send.
     */
    @Nonnull
    Message toSend( @Nonnull final HeldMessage held, @Nonnull final JID to )
    {
        final Message stored = held.message();
        final String own = FMUCStanzas.ownStanzaId( stored, room.getJID() );
        final String identity = own != null ? own : held.remembered() == null ? null : held.remembered().originId();
        final Instant acceptedAt = held.acceptedAt() == null ? clock.instant() : held.acceptedAt();
        return FMUCStanzas.storedMessage( stored, room.getJID(), to, authorOf( held ), acceptedAt, identity );
    }

    /**
     * Returns the real address of the author of a message of the room's history: as remembered, otherwise as the
     * delayed-delivery element records it where the room is not anonymous, otherwise the author's occupant address.
     *
     * @param held the message.
     * @return the address to name as its author.
     */
    @Nonnull
    private JID authorOf( @Nonnull final HeldMessage held )
    {
        if ( held.remembered() != null && held.remembered().author() != null ) {
            return held.remembered().author();
        }
        final Message stored = held.message();
        final Element delay = stored.getChildElement( "delay", "urn:xmpp:delay" );
        if ( delay != null && delay.attributeValue( "from" ) != null ) {
            try {
                final JID recorded = new JID( delay.attributeValue( "from" ) );
                if ( recorded.getNode() != null && !recorded.asBareJID().equals( room.getJID() ) ) {
                    return recorded;
                }
            } catch ( final IllegalArgumentException e ) {
                Log.trace( "(room: '{}'): The delayed-delivery element of a stored message names no valid address.", room.getJID() );
            }
        }
        final String nickname = stored.getFrom() == null ? null : stored.getFrom().getResource();
        return new JID( room.getJID().getNode(), room.getJID().getDomain(), nickname );
    }

    /**
     * Accepts history from a node (R36, R46): history of a join answer, history that the node passes on, or messages
     * that it sends back after a join. Each message whose original time can be read, that the room does not already hold (R28) and whose author may be
     * named (R46) is merged into the room's history in order of its original time, written to the conversation log,
     * announced to plugins and delivered to every local occupant present as a delayed message, by the room; and is
     * passed on with its delay to every other federated node.
     *
     * @param node the bare address of the node that sent the messages.
     * @param received the messages as received, in order of arrival.
     * @return the messages received that the room accepted or already held, in order of arrival; not those it dropped.
     */
    @Nonnull
    List<Message> acceptHistory( @Nonnull final JID node, @Nonnull final List<Message> received )
    {
        final Instant now = clock.instant();
        final List<AcceptedHistory> accepted = new ArrayList<>();
        final List<Message> applied = new ArrayList<>();
        for ( final Message message : received ) {
            final FMUCStanzas.Parsed parsed = FMUCStanzas.parse( message, now );
            if ( parsed.kind() != FMUCStanzas.Kind.MESSAGE || !parsed.delayed() ) {
                continue;
            }
            final String identity = parsed.originId();
            final Keys keys = new Keys( identity, message );
            if ( remembered( keys ) != null ) {
                if ( Log.isTraceEnabled() ) {
                    Log.trace( "(room: '{}'): Dropping a history message from '{}' that the room already holds: {}", room.getJID(), node, message.toXML() );
                }
                applied.add( message );
                continue;
            }
            if ( parsed.delayStamp() == null ) {
                // R28: history is placed and cut off by its original time. Taken as dated now, a message whose time
                // cannot be read would pass the cut-off however old it is, and could be shown twice.
                handler.dropped( message.getFrom(), message, "Dropping a history message from '{}' whose original time cannot be read.", node );
                continue;
            }
            final Instant forgottenUntil = state.getForgottenUntil();
            if ( forgottenUntil != null && !parsed.delayStamp().isAfter( forgottenUntil ) ) {
                // R28: the room may have delivered a message this old and no longer recognise it, because it has left
                // the room's history or its memory of messages. Delivering it again would show it twice.
                if ( Log.isDebugEnabled() ) {
                    Log.debug( "(room: '{}'): Dropping a history message from '{}' dated {}, no later than {}: the room may have delivered it and no longer recognises it: {}", room.getJID(), node, parsed.delayStamp(), forgottenUntil, message.toXML() );
                }
                continue;
            }
            final String refusal = handler.peerPolicy().historyRefusal( node, parsed );
            if ( refusal != null ) {
                handler.dropped( message.getFrom(), message, "Refusing a history message from '{}': {}.", node, refusal );
                continue;
            }
            Instant original = parsed.delayStamp();
            if ( FMUCPeerPolicy.isTooFarAhead( original, now ) ) {
                // As R49 for a subject: a node cannot make its messages the newest of the room's history for good by
                // dating them in the future. Such a message is kept with the time it arrived.
                Log.debug( "(room: '{}'): A history message from '{}' is dated {}, more than {} ahead of this server's clock; it is kept with the time it arrived.", room.getJID(), node, original, FMUCLimits.MAX_CLOCK_AHEAD.get() );
                original = now;
            }
            // The author of history may have left, so no occupant identifier of this room can be given to it.
            final Message stripped = FMUCHandler.withOccupantId( FMUCStanzas.strip( message ), null );
            stripped.setFrom( new JID( room.getJID().getNode(), room.getJID().getDomain(), parsed.nickname() ) );
            stripped.setTo( room.getJID() );
            FMUCStanzas.withDelay( stripped, original, room.getJID() );
            FMUCStanzas.setOwnStanzaId( stripped, room.getJID(), identity );
            remember( keys, node, parsed.author(), now );
            accepted.add( new AcceptedHistory( stripped, parsed.author(), identity, original ) );
            applied.add( message );
        }
        if ( accepted.isEmpty() ) {
            return applied;
        }
        // In order of original time; messages of the same time keep their order of arrival.
        accepted.sort( Comparator.comparing( AcceptedHistory::original ) );
        room.mergeHistory( accepted.stream().map( AcceptedHistory::message ).collect( Collectors.toList() ),
            accepted.stream().map( AcceptedHistory::author ).collect( Collectors.toList() ) );
        passOnHistory( node, accepted, now );
        return applied;
    }

    /**
     * A history message that the room accepted from a node.
     *
     * @param message the message as the room holds it.
     * @param author the real address of its author.
     * @param identity its identity, or null.
     * @param original its original time.
     */
    private record AcceptedHistory( Message message, JID author, String identity, Instant original ) {}

    /**
     * Passes history that the room accepted from a node on to every other federated node (R22, R36), with its original
     * time, its author and its identity unchanged.
     *
     * @param source the bare address of the node that the history came from.
     * @param accepted the history, in order of original time.
     * @param acceptedAt the time at which the room accepted it.
     */
    private void passOnHistory( @Nonnull final JID source, @Nonnull final List<AcceptedHistory> accepted, @Nonnull final Instant acceptedAt )
    {
        final List<FMUCFederation> others = new ArrayList<>();
        final FMUCFederation outbound = state.getOutbound();
        if ( outbound != null && outbound.getPhase() == FMUCFederation.Phase.FEDERATED && !outbound.getPeer().equals( source ) ) {
            others.add( outbound );
        }
        for ( final FMUCFederation inbound : state.getInbound() ) {
            if ( inbound.getPhase() == FMUCFederation.Phase.FEDERATED && !inbound.getPeer().equals( source ) ) {
                others.add( inbound );
            }
        }
        for ( final FMUCFederation other : others ) {
            for ( final AcceptedHistory history : accepted ) {
                handler.sendVia( other, FMUCStanzas.storedMessage( history.message(), room.getJID(), other.getPeer(), history.author(), acceptedAt, history.identity() ), FMUCPeerTransmit.Traffic.CATCH_UP );
            }
        }
    }
}
