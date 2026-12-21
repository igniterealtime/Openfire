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
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Synchronises a room with a peer whenever a federation between them is set up (R6 to R16, R62, R63, R76, R79, R80):
 * the join request, with the first-join marker and the time since which history is asked for; the answer, assembled
 * from the stanzas that the peer sends and applied by difference from what the room already shows once its subject
 * arrives; the catch-up that follows it, with the messages that the peer missed; and, on the joined side, the answer
 * that a joining room is sent and the reset of what the room holds for a room that joins it again.
 *
 * It is one part of a {@link FMUCHandler}, built with it for each call and sharing its room and the state that the
 * coordinator of the room's service keeps for the room. It reaches the room's occupants and the sending of stanzas
 * through that handler, and the room's history through the handler's {@link FMUCMessageIdentity}. Every method is to be invoked by the handler while it holds the monitor of the
 * room's state.
 *
 * @author Matthew Vivian
 */
class FMUCSynchroniser
{
    /**
     * Logs under the handler's name, as the rest of FMUC does, so that the log settings that an administrator made for
     * FMUC cover what this part logs.
     */
    private static final Logger Log = LoggerFactory.getLogger( FMUCHandler.class );

    /**
     * The handler of which this is a part, through which the room's occupants, history and outgoing stanzas are reached.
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
     * The source of the durations and limits that govern the federations with each peer server (R86).
     */
    private final FMUCSettings.Source settings;

    /**
     * Everything that FMUC remembers for the room, shared with the handler.
     */
    private final FMUCState state;

    /**
     * What the coordinator of the room's service keeps for the room on this server only, shared with the handler.
     */
    private final FMUCRoomLocalState local;

    /**
     * Creates the part of a handler that synchronises its room with peers.
     *
     * @param handler the handler of which this is a part.
     * @param room the room for which the handler operates.
     * @param clock the source of the current time.
     * @param settings the source of the durations and limits that govern the federations with each peer.
     * @param state the state that FMUC keeps for the room.
     * @param local what is kept for the room on this server only.
     */
    FMUCSynchroniser( @Nonnull final FMUCHandler handler, @Nonnull final FMUCRoom room, @Nonnull final Clock clock, @Nonnull final FMUCSettings.Source settings, @Nonnull final FMUCState state, @Nonnull final FMUCRoomLocalState local )
    {
        this.handler = handler;
        this.room = room;
        this.clock = clock;
        this.settings = settings;
        this.state = state;
        this.local = local;
    }

    /**
     * Returns the settings that govern a federation: those for the server of its peer (R86).
     *
     * @param federation the federation.
     * @return the settings.
     */
    @Nonnull
    private FMUCSettings settingsFor( @Nonnull final FMUCFederation federation )
    {
        return settings.forPeer( federation.getPeer().getDomain() );
    }

    // ================================================================================================================
    // The joining side
    // ================================================================================================================

    /**
     * Returns the room that this room is to join: its outbound peer, unless that is the room itself (R2) or the stored
     * mode is primary-replica (R5).
     *
     * @return the bare address of the room to join, or null when the room is to join none.
     */
    @Nullable
    JID desiredOutboundPeer()
    {
        final JID configured = room.getOutboundPeer();
        if ( configured == null ) {
            return null;
        }
        final JID peer = configured.asBareJID();
        if ( peer.equals( room.getJID() ) ) {
            Log.debug( "(room: '{}'): The room is configured to join itself. It does not federate.", room.getJID() );
            return null;
        }
        if ( room.getOutboundMode() == FMUCMode.MasterSlave ) {
            logPrimaryReplicaOnce();
            return null;
        }
        return peer;
    }

    /**
     * Logs, once for the life of this handler, that the room does not federate because its stored outbound mode is
     * primary-replica, which is not offered (R5).
     */
    private void logPrimaryReplicaOnce()
    {
        if ( !local.primaryReplicaLogged ) {
            local.primaryReplicaLogged = true;
            Log.warn( "(room: '{}'): The room is configured to join '{}' in primary-replica mode, which is not supported. The room does not federate until its outbound mode is changed to primary-primary.", room.getJID(), room.getOutboundPeer() );
        }
    }

    /**
     * Starts a federation with the outbound peer for an occupant that the room contributes to it, when the room is to
     * join a peer and has no federation with it, nor one in progress or awaiting its retry (R6).
     *
     * @param candidate an occupant that joins the room or changes its presence.
     */
    void considerJoining( @Nonnull final MUCOccupant candidate )
    {
        final JID peer = desiredOutboundPeer();
        if ( peer == null || candidate.getNickname() == null || peer.equals( candidate.getFmucNode() ) ) {
            return;
        }
        final FMUCFederation outbound = outboundFederationWith( peer );
        if ( outbound.getPhase() == FMUCFederation.Phase.NOT_FEDERATED ) {
            sendJoinRequest( outbound, candidate );
        }
    }

    /**
     * Makes an attempt to join the outbound peer at once, when the room is to join one, is not federated with it nor
     * joining it, and has an occupant to contribute (R6, R14).
     */
    void attemptOutbound()
    {
        final JID peer = desiredOutboundPeer();
        if ( peer == null ) {
            return;
        }
        final FMUCFederation outbound = outboundFederationWith( peer );
        final FMUCFederation.Phase phase = outbound.getPhase();
        if ( phase != FMUCFederation.Phase.NOT_FEDERATED && phase != FMUCFederation.Phase.WAITING ) {
            return;
        }
        final List<MUCOccupant> contributed = handler.contributedTo( peer );
        if ( !contributed.isEmpty() ) {
            sendJoinRequest( outbound, contributed.get( 0 ) );
        }
    }

    /**
     * Returns the federation with the room's outbound peer, creating one that is Not federated when there is none. A
     * federation with another room, left from before the outbound peer was changed without the handler being told, is
     * first ended as a change of the outbound peer ends it (R51): its peer is sent the leaves and an end notice, and its
     * occupants are removed.
     *
     * @param peer the bare address of the outbound peer.
     * @return the federation with that peer.
     */
    @Nonnull
    private FMUCFederation outboundFederationWith( @Nonnull final JID peer )
    {
        FMUCFederation outbound = state.getOutbound();
        if ( outbound != null && !outbound.getPeer().equals( peer ) ) {
            if ( outbound.getPhase() != FMUCFederation.Phase.NOT_FEDERATED ) {
                handler.endOutbound( outbound, FMUCCause.outboundPeerChanged( peer ), false );
            }
            handler.forgetHighWaterMark();
            outbound = null;
        }
        if ( outbound == null ) {
            outbound = new FMUCFederation( peer, FMUCFederation.Role.JOINING );
            // R64: after a restart, the room asks for the history since the mark it kept, when it kept its history.
            handler.restoreHighWaterMark( outbound );
            state.setOutbound( outbound );
        }
        return outbound;
    }

    /**
     * Returns whether a retry that is due would ask the same peer to join: the room's outbound peer is still the peer
     * of the federation, and the room has an occupant to contribute. When it would not, there is no link to probe
     * first, and {@link #retryJoin(FMUCFederation)} ends the federation or joins the new peer.
     *
     * @param outbound the federation with the outbound peer.
     * @return true when a retry would send that peer a join request.
     */
    boolean wouldAskAgain( @Nonnull final FMUCFederation outbound )
    {
        return outbound.getPeer().equals( desiredOutboundPeer() ) && !handler.contributedTo( outbound.getPeer() ).isEmpty();
    }

    /**
     * Acts on a retry that is due (R14): sends a new join request for an occupant that is still present, or ends the
     * federation when the room has none left.
     *
     * @param outbound the federation with the outbound peer.
     */
    void retryJoin( @Nonnull final FMUCFederation outbound )
    {
        final JID desired = desiredOutboundPeer();
        if ( !outbound.getPeer().equals( desired ) ) {
            // The outbound peer was changed or cleared and the handler not yet told: end the federation with the old
            // peer (R51), and join the new one, if any, at once.
            if ( desired == null ) {
                handler.endOutbound( outbound, FMUCCause.OUTBOUND_PEER_CLEARED, false );
                state.setOutbound( null );
                handler.forgetHighWaterMark();
            } else {
                attemptOutbound();
            }
            return;
        }
        final List<MUCOccupant> contributed = handler.contributedTo( outbound.getPeer() );
        if ( contributed.isEmpty() ) {
            state.pending = null;
            outbound.ended( FMUCCause.NO_OCCUPANT_LEFT, false, false, clock.instant(), settingsFor( outbound ) );
            handler.discardRepairs( outbound.getPeer() );
            return;
        }
        if ( state.pending != null ) {
            // The answer stalled and nothing more of it arrived, although the peer was heard from since (it answered
            // the probe that precedes this retry, or sent something else): the rest is taken as lost, and the new
            // request is answered in full. A stanza of the answer that had arrived would have resumed the join.
            Log.debug( "(room: '{}'): Discarding what arrived of the answer of '{}' before it stalled: the room asks again.", room.getJID(), outbound.getPeer() );
            state.pending = null;
        }
        sendJoinRequest( outbound, contributed.get( 0 ) );
    }

    /**
     * Processes a stanza from the outbound peer while the room is Waiting after the answer to its join request stalled
     * (R13). What had arrived of that answer is kept until the room asks again: a stanza of it that now arrives (a
     * presence, a message or a subject) shows that the answer moves again, so the room goes back to awaiting it, without
     * a new request, and the stanza is folded into it as during a join. The answer can then complete, also when all of
     * it arrives at once after a silent outage. A join is thus never completed from the tail of an answer whose start
     * was thrown away.
     *
     * @param outbound the federation with the outbound peer, which is Waiting.
     * @param stanza the stanza.
     * @param parsed the stanza as parsed.
     * @return true when the stanza was taken as part of the answer; false when no answer is kept or the stanza is not
     * part of one, and the stanza is to be ignored.
     */
    boolean processWhileWaiting( @Nonnull final FMUCFederation outbound, @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        if ( state.pending == null || !isPartOfAnAnswer( parsed.kind() ) ) {
            return false;
        }
        Log.info( "(room: '{}'): The answer of '{}', of which nothing had arrived for the join timeout, arrives again. The room awaits the rest of it rather than asking again.", room.getJID(), outbound.getPeer() );
        outbound.joinResumed( clock.instant(), settingsFor( outbound ) );
        processDuringJoin( outbound, stanza, parsed );
        return true;
    }

    /**
     * Returns whether a stanza of a kind is one that the answer to a join request consists of, or that is held with it
     * (R76).
     *
     * @param kind the kind of the stanza.
     * @return true for a presence, a nickname change, a message, a subject or a private message.
     */
    private static boolean isPartOfAnAnswer( @Nonnull final FMUCStanzas.Kind kind )
    {
        switch ( kind ) {
            case PRESENCE_AVAILABLE:
            case PRESENCE_UNAVAILABLE:
            case NICK_CHANGE:
            case MESSAGE:
            case SUBJECT:
            case PRIVATE_MESSAGE:
                return true;
            default:
                return false;
        }
    }

    /**
     * Sends a join request for one occupant (R7): the occupant's own presence, with the first-join marker and an
     * identifier of its own.
     *
     * @param outbound the federation with the outbound peer.
     * @param occupant the occupant that the request is for.
     */
    void sendJoinRequest( @Nonnull final FMUCFederation outbound, @Nonnull final MUCOccupant occupant )
    {
        if ( outbound.isPeerWithoutFmuc() ) {
            Log.trace( "(room: '{}'): Not asking to join '{}', whose server does not implement FMUC, until the federation settings change.", room.getJID(), outbound.getPeer() );
            return;
        }
        final Instant now = clock.instant();
        final JID peer = outbound.getPeer();
        final Presence own = withRoleAndAffiliation( occupant.getPresence(), occupant );
        // R62: a room that has received timestamps from the peer asks for the history since the latest of them, less a
        // minute; one that has none (a first join, a peer without timestamps, or a restart of a room whose history is not reloaded,
        // R64) asks for all of it.
        final Instant latest = outbound.getLatestStamp();
        final Instant since = latest == null ? null : latest.minus( FMUCHandler.SINCE_MARGIN );
        // R7: every request asks for no more history than the room keeps, in the way XEP-0045 limits a user's history.
        final Presence request = FMUCStanzas.joinRequest( occupant.getOccupantJID(), new JID( peer.getNode(), peer.getDomain(), occupant.getNickname() ),
            own, occupant.getUserAddress(), now, since, historyInAnswer(), !room.isSemiAnonymous() );

        state.pending = new FMUCState.PendingAnswer( occupant.getUserAddress(), occupant.getNickname(), request.getID() );
        state.pending.requestPresence = own.toXML();
        outbound.joinRequested( now, settingsFor( outbound ) );
        // The request announces its occupant, which the peer may refuse with a collision in place of an answer or right
        // after it (R80). The answer may take long with progress, so the time counts again when the join completes.
        handler.announced( outbound, occupant.getUserAddress(), occupant.getNickname(), settingsFor( outbound ).linkTimeout(), true );
        Log.info( "(room: '{}'): Asking to join '{}' for occupant '{}'.", room.getJID(), peer, occupant.getNickname() );
        // Whatever repair is left unsent for the peer is replaced by what follows this request, which must not wait behind it.
        handler.discardRepairs( peer );
        handler.send( request );
    }

    /**
     * Returns a copy of an occupant's presence whose 'muc#user' item states the occupant's role and affiliation.
     *
     * @param presence the occupant's presence.
     * @param occupant the occupant.
     * @return the presence with the item.
     */
    @Nonnull
    private static Presence withRoleAndAffiliation( @Nonnull final Presence presence, @Nonnull final MUCOccupant occupant )
    {
        final Presence copy = presence.createCopy();
        Element x = copy.getElement().element( FMUCHandler.MUC_USER );
        if ( x == null ) {
            x = copy.getElement().addElement( FMUCHandler.MUC_USER );
        }
        Element item = x.element( "item" );
        if ( item == null ) {
            item = x.addElement( "item" );
        }
        if ( occupant.getRole() != null ) {
            item.addAttribute( "role", occupant.getRole().toString() );
        }
        if ( occupant.getAffiliation() != null ) {
            item.addAttribute( "affiliation", occupant.getAffiliation().toString() );
        }
        return copy;
    }

    /**
     * Processes a stanza from the outbound peer while a join is in progress (R10, R76, R79). A refusal ends the
     * attempt. The subject that completes the answer applies it. Otherwise the stanza is folded into the answer that
     * is kept aside: a presence replaces what the answer holds for its author and an unavailable presence removes the
     * author from it; a message with a delay is part of the answer's history; a message without one, and a subject
     * change that does not complete the answer, are held to be handled straight after the answer is applied. An answer
     * that grows beyond its limits is discarded and the join has failed.
     *
     * @param outbound the federation with the outbound peer.
     * @param stanza the stanza.
     * @param parsed the stanza as parsed.
     */
    void processDuringJoin( @Nonnull final FMUCFederation outbound, @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final FMUCState.PendingAnswer pending = state.pending;
        if ( pending == null ) {
            Log.debug( "(room: '{}'): Ignoring a stanza from '{}': no answer is expected.", room.getJID(), parsed.peer() );
            return;
        }
        if ( parsed.stamp() != null && FMUCHandler.isTraffic( parsed.kind() ) ) {
            pending.sawTimestamp = true;
        }
        switch ( parsed.kind() ) {
            case REJECT:
                refused( outbound, parsed.text() );
                break;
            case END_NOTICE:
                Log.debug( "(room: '{}'): Ignoring an end notice from '{}' while a join is in progress.", room.getJID(), parsed.peer() );
                break;
            case PRESENCE_AVAILABLE:
                pending.presences.put( parsed.author(), (Presence) stanza );
                final int occupantLimit = FMUCLimits.OCCUPANTS_THROUGH_ONE_NODE.get();
                if ( pending.presences.size() > occupantLimit ) {
                    discardAnswer( outbound, FMUCCause.tooManyOccupants( occupantLimit ) );
                }
                break;
            case PRESENCE_UNAVAILABLE:
            case NICK_CHANGE:
                pending.presences.remove( parsed.author() );
                break;
            case MESSAGE:
                if ( parsed.delayed() ) {
                    final int limit = historyInAnswer();
                    if ( limit <= 0 ) {
                        // A room that keeps no history has no use for the answer's history: it is dropped, so that
                        // an honest peer's answer does not fail the join every time.
                        Log.trace( "(room: '{}'): Dropping a history message of the answer of '{}': the room keeps no history.", room.getJID(), parsed.peer() );
                        break;
                    }
                    pending.history.add( (Message) stanza );
                    if ( pending.history.size() > limit ) {
                        // R79: history beyond what the room keeps (from a peer that ignored the limit of R7) is not a
                        // failure: the oldest is discarded, so that the answer never holds more than the room keeps.
                        dropOldest( pending.history );
                    }
                } else {
                    hold( outbound, pending, stanza );
                }
                break;
            case SUBJECT:
                if ( parsed.nickname() == null || parsed.delayed() || !pending.sawTimestamp ) {
                    if ( FMUCStanzas.answersAnEarlierJoinRequest( stanza, pending.requestId ) ) {
                        forgetEarlierAnswer( outbound, pending );
                        break;
                    }
                    completeJoin( outbound, (Message) stanza );
                } else {
                    hold( outbound, pending, stanza );
                }
                break;
            case PRIVATE_MESSAGE:
                hold( outbound, pending, stanza );
                break;
            case COLLISION:
                // A peer without R80 returns a collision for the request's occupant in place of an answer: the occupant
                // is removed and the room asks again for another occupant, if it has one (R80).
                handler.collisionReceived( outbound, stanza, parsed );
                break;
            default:
                if ( Log.isDebugEnabled() ) {
                    Log.debug( "(room: '{}'): Ignoring a stanza from '{}' while a join is in progress: {}", room.getJID(), parsed.peer(), stanza.toXML() );
                }
                break;
        }
    }

    /**
     * Handles the subject that completes the answer to an earlier join request than the latest one (R84): the peer
     * echoed that request's id on it. The answer to the latest request is still awaited, and is not completed by this
     * subject. The occupants and history that arrived since the latest request belong to the earlier answer, because a
     * peer sends what it sends one room in order, so they are dropped: the latest answer lists the peer's occupants and
     * history afresh. Live traffic held for the join is kept, to be handled once the join completes (R76).
     *
     * @param outbound the federation with the outbound peer.
     * @param pending the answer that is kept aside for the latest request.
     */
    private void forgetEarlierAnswer( @Nonnull final FMUCFederation outbound, @Nonnull final FMUCState.PendingAnswer pending )
    {
        Log.info( "(room: '{}'): The answer of '{}' to an earlier join request completed; it is not applied. The room awaits the answer to its latest request.", room.getJID(), outbound.getPeer() );
        pending.presences.clear();
        pending.history.clear();
    }

    /**
     * Returns the number of history messages that the room asks for in a join request (R7), which is also the most that
     * the answer to it may make the room hold (R79): the number that the room's history keeps, at most
     * {@link FMUCLimits#HISTORY_IN_ANSWER} when it keeps all, and zero when it keeps none.
     *
     * @return the number of history messages.
     */
    private int historyInAnswer()
    {
        final int keeps = room.getHistoryLimit();
        if ( keeps <= 0 ) {
            return 0;
        }
        return Math.min( keeps, FMUCLimits.HISTORY_IN_ANSWER.get() );
    }

    /**
     * Removes from history held for an answer the message with the earliest original time (the first of those, when
     * several share it, or one without a time that can be read).
     *
     * @param history the history held for an answer, in order of arrival; not empty.
     */
    private static void dropOldest( @Nonnull final List<Message> history )
    {
        int oldest = 0;
        Instant oldestTime = FMUCStanzas.delayStamp( history.get( 0 ) );
        for ( int i = 1; i < history.size() && oldestTime != null; i++ ) {
            final Instant time = FMUCStanzas.delayStamp( history.get( i ) );
            if ( time == null || time.isBefore( oldestTime ) ) {
                oldest = i;
                oldestTime = time;
            }
        }
        history.remove( oldest );
    }

    /**
     * Holds live traffic that arrives while a join is in progress (R76), discarding the answer when more than the limit
     * of R79 is held.
     *
     * @param outbound the federation with the outbound peer.
     * @param pending the answer that is kept aside.
     * @param stanza the stanza to hold.
     */
    private void hold( @Nonnull final FMUCFederation outbound, @Nonnull final FMUCState.PendingAnswer pending, @Nonnull final Packet stanza )
    {
        pending.held.add( stanza );
        final int limit = FMUCLimits.HELD_DURING_JOIN.get();
        if ( pending.held.size() > limit ) {
            discardAnswer( outbound, FMUCCause.tooManyLiveStanzas( limit ) );
        }
    }

    /**
     * Discards an answer that exceeds a limit of R79: the join has failed and the room is Waiting (R13).
     *
     * @param outbound the federation with the outbound peer.
     * @param cause the limit that was exceeded.
     */
    private void discardAnswer( @Nonnull final FMUCFederation outbound, @Nonnull final FMUCCause cause )
    {
        state.pending = null;
        outbound.joinFailed( cause, clock.instant(), settingsFor( outbound ) );
        Log.info( "(room: '{}'): The join of '{}' failed: {}. The room tries again later.", room.getJID(), outbound.getPeer(), cause );
    }

    /**
     * Records a refusal of the join request (R13): the room is Waiting, and any occupant of the peer that is still
     * listed is removed. The room's own users are told nothing.
     *
     * @param outbound the federation with the outbound peer.
     * @param text the reason that the peer gave, or null.
     */
    private void refused( @Nonnull final FMUCFederation outbound, @Nullable final String peerText )
    {
        // The text is the peer's: keep it free of line breaks before it is logged or kept.
        final String text = FMUCStanzas.printable( peerText );
        Log.info( "(room: '{}'): The room '{}' refused the join request: {}", room.getJID(), outbound.getPeer(), text );
        joinRefused( outbound, FMUCCause.refused( text ) );
    }

    /**
     * Records that the peer room answered the join request with an error (R13), such as 'forbidden' from a room that
     * the request's occupant may not enter, or 'registration-required' from a members-only room: the attempt has
     * ended as with a refusal, and the reason shown names the error's condition.
     *
     * @param outbound the federation with the outbound peer, Joining.
     * @param stanza the error stanza.
     * @param parsed the error as parsed.
     */
    void joinAnsweredWithError( @Nonnull final FMUCFederation outbound, @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        if ( state.pending == null ) {
            Log.debug( "(room: '{}'): Ignoring an error from '{}': no answer is expected.", room.getJID(), parsed.peer() );
            return;
        }
        final String condition = parsed.error() == null ? "undefined-condition" : parsed.error().toXMPP();
        Log.info( "(room: '{}'): The room '{}' answered the join request with the error '{}'.", room.getJID(), outbound.getPeer(), condition );
        joinRefused( outbound, FMUCCause.returnedWithError( stanza.getElement().getName(), condition ) );
    }

    /**
     * Ends a join attempt that the peer room refused or answered with an error (R13): the room is Waiting, and any
     * occupant of the peer that is still listed is removed. The room's own users are told nothing.
     *
     * @param outbound the federation with the outbound peer.
     * @param cause the reason to show.
     */
    private void joinRefused( @Nonnull final FMUCFederation outbound, @Nonnull final FMUCCause cause )
    {
        state.pending = null;
        outbound.joinFailed( cause, clock.instant(), settingsFor( outbound ) );
        // Occupants kept listed after a failure or an end notice (R57) are removed now, so the link timeout has
        // nothing left to remove.
        outbound.clearLinkDeadline();
        handler.removeOccupantsThrough( outbound.getPeer(), null );
    }

    /**
     * Completes a join (R10): applies the answer that was kept aside in one step, by difference from what the room
     * already shows, then catches the peer up (R12).
     *
     * @param outbound the federation with the outbound peer.
     * @param subject the subject that completes the answer.
     */
    private void completeJoin( @Nonnull final FMUCFederation outbound, @Nonnull final Message subject )
    {
        final FMUCState.PendingAnswer pending = state.pending;
        state.pending = null;
        final JID peer = outbound.getPeer();
        // R63 selects what to send back by the time last confirmed, which the join completing does not move: the
        // catch-up is sent after it, and may be lost with the next failure. The probe that follows the catch-up moves it.
        final Instant confirmedBefore = outbound.joinCompleted( clock.instant() );
        // A collision for the request's occupant may follow the subject that completed the answer (R80).
        handler.announced( outbound, pending.requestAuthor, pending.requestNickname, settingsFor( outbound ).joinTimeout(), true );
        final Instant sendBackAfter = confirmedBefore != null ? confirmedBefore : outbound.getFirstAttempt();
        Log.info( "(room: '{}'): Joined '{}'.", room.getJID(), peer );
        try {
            applyAnswer( outbound, pending, subject, sendBackAfter );
        } catch ( final RuntimeException e ) {
            // A join applied in part would stand with nothing to repair it: fail it, so that the retry applies the
            // next answer by difference (R10).
            Log.warn( "(room: '{}'): An exception occurred while applying the answer of '{}'. The join has failed; the room tries again later.", room.getJID(), peer, e );
            outbound.joinFailed( FMUCCause.ANSWER_NOT_APPLIED, clock.instant(), settingsFor( outbound ) );
        }
    }

    /**
     * Applies an answer that completed a join (R10), and catches the peer up (R12).
     *
     * @param outbound the federation with the outbound peer, now Federated.
     * @param pending the answer that was kept aside.
     * @param subject the subject that completed it.
     * @param sendBackAfter the messages that the room accepted after this time are sent back to the peer (R63), or
     * null to send none.
     */
    void applyAnswer( @Nonnull final FMUCFederation outbound, @Nonnull final FMUCState.PendingAnswer pending, @Nonnull final Message subject, @Nullable final Instant sendBackAfter )
    {
        final JID peer = outbound.getPeer();

        // R63: what the peer missed is taken from the history as it stands before the answer's history is merged into
        // it, as merging can push a message that was never sent out of a full history (R37). It is sent after the
        // presences, as R12 orders the catch-up.
        final List<FMUCMessageIdentity.HeldMessage> toSendBack = missedBy( peer, sendBackAfter );

        // Occupants: admit or update those of the answer, remove those that it does not list.
        final Set<JID> announced = new HashSet<>();
        for ( final Presence presence : pending.presences.values() ) {
            final FMUCStanzas.Parsed parsed = FMUCStanzas.parse( presence, clock.instant() );
            if ( isContributedBy( parsed.author(), peer ) ) {
                Log.trace( "(room: '{}'): Ignoring the echo of occupant '{}' in the answer of '{}'.", room.getJID(), parsed.author(), peer );
                continue;
            }
            announced.add( parsed.author() );
            handler.announce( peer, presence, parsed );
            outbound.received( clock.instant(), FMUCHandler.timestampToHandBack( parsed ) );
        }
        for ( final MUCOccupant occupant : handler.occupantsThrough( peer ) ) {
            if ( !announced.contains( occupant.getUserAddress() ) ) {
                handler.removeRemote( occupant, null );
            }
        }

        // History: what the room does not hold yet is merged in order of its original time, delivered and passed on
        // (R36). The timestamps of what the room accepted or already held count (R62): that history need not be sent
        // again. Those of messages that it dropped do not, so that a later join asks for them again.
        for ( final Message message : handler.messageIdentity().acceptHistory( peer, pending.history ) ) {
            outbound.applied( clock.instant(), FMUCStanzas.parse( message, clock.instant() ).stamp() );
        }
        applyJoinSubject( peer, subject );
        catchUp( outbound, pending, toSendBack );

        // Live traffic that arrived during the join is handled now, in order of arrival (R76).
        for ( final Packet held : pending.held ) {
            if ( outbound.getPhase() != FMUCFederation.Phase.FEDERATED ) {
                break;
            }
            final FMUCStanzas.Parsed parsed = FMUCStanzas.parse( held, clock.instant() );
            outbound.received( clock.instant(), FMUCHandler.timestampToHandBack( parsed ) );
            handler.processLiveTraffic( outbound, held, parsed );
        }
    }

    /**
     * Returns whether a real address is that of an occupant that the local room contributes to its federation with a
     * node.
     *
     * @param author the real address.
     * @param node the bare address of the node.
     * @return true when the room knows the address other than through the node.
     */
    private boolean isContributedBy( @Nonnull final JID author, @Nonnull final JID node )
    {
        return room.getOccupants().stream().anyMatch( occupant -> author.equals( occupant.getUserAddress() ) && !node.equals( occupant.getFmucNode() ) );
    }

    /**
     * Applies the subject with which the peer completed its answer, from the peer's bare address.
     *
     * @param peer the bare address of the peer.
     * @param subject the subject message as received.
     */
    private void applyJoinSubject( @Nonnull final JID peer, @Nonnull final Message subject )
    {
        // R34: the joining node adopts the joined node's subject whatever the times say, keeping the time it came with:
        // that of its delayed-delivery element, otherwise its timestamp, otherwise the time of receipt.
        final FMUCStanzas.Parsed parsed = FMUCStanzas.parse( subject, clock.instant() );
        final Instant now = clock.instant();
        Instant setAt = parsed.delayStamp() != null ? parsed.delayStamp() : parsed.stamp() != null ? parsed.stamp() : now;
        if ( FMUCPeerPolicy.isTooFarAhead( setAt, now ) ) {
            // R49's aim: a peer cannot fix the subject by dating it in the future, which would make every later live
            // change look older here and travel down to the rooms that join this one. The text is adopted all the same
            // (R34), with the time it arrived.
            Log.debug( "(room: '{}'): The subject of the answer of '{}' is dated {}, more than {} ahead of this server's clock; it is kept with the time it arrived.", room.getJID(), peer, setAt, FMUCLimits.MAX_CLOCK_AHEAD.get() );
            setAt = now;
        }
        // A subject that the room already shows is not shown again: after a join that re-establishes a federation the
        // occupants see only what really changed (R61). It is kept with the time it came with.
        final Message held = room.getSubjectStanza();
        if ( held != null && FMUCHandler.textOf( held ).equals( FMUCHandler.textOf( subject ) ) ) {
            Log.trace( "(room: '{}'): The subject of the answer of '{}' is the one the room shows. Only its time is recorded.", room.getJID(), peer );
            room.restampSubject( setAt );
            return;
        }
        // Only the text is adopted: the room stores and shows this subject from its own bare address, which clients
        // trust more than an occupant, so nothing else that the peer put on the stanza is carried over.
        final Message adopted = new Message();
        adopted.setType( Message.Type.groupchat );
        adopted.setSubject( FMUCHandler.textOf( subject ) );
        adopted.setFrom( peer );
        adopted.setTo( room.getJID() );
        room.applyFederatedSubject( adopted, setAt );
        // The rooms federated with this one other than the peer learn the subject too, with the time it came with
        // (R22, R33): otherwise each keeps the subject this room held until it next joins.
        handler.passOnRoomSubject( adopted.getSubject(), setAt, peer );
    }

    /**
     * Catches the peer up straight after a join completed (R12): the leave of the request's occupant if it has left
     * meanwhile, the current presence of every other contributed occupant, and then the messages that the peer has
     * missed (R63).
     *
     * @param outbound the federation with the outbound peer, now Federated.
     * @param pending what was kept for the join that completed.
     * @param missed the messages to send back, oldest first, as {@link #missedBy(JID, Instant)} chose them.
     */
    private void catchUp( @Nonnull final FMUCFederation outbound, @Nonnull final FMUCState.PendingAnswer pending, @Nonnull final List<FMUCMessageIdentity.HeldMessage> missed )
    {
        final JID peer = outbound.getPeer();
        final Instant now = clock.instant();
        final List<MUCOccupant> contributed = handler.contributedTo( peer );
        final boolean requestOccupantPresent = contributed.stream().anyMatch( occupant -> isRequestOccupant( occupant, pending ) );
        if ( !requestOccupantPresent ) {
            handler.sendVia( outbound, FMUCStanzas.leave( new JID( room.getJID().getNode(), room.getJID().getDomain(), pending.requestNickname ),
                new JID( peer.getNode(), peer.getDomain(), pending.requestNickname ), pending.requestAuthor, now ), FMUCPeerTransmit.Traffic.CATCH_UP );
        }
        for ( final MUCOccupant occupant : contributed ) {
            if ( isRequestOccupant( occupant, pending ) && !presenceChangedSinceTheRequest( occupant, pending ) ) {
                continue;
            }
            final Presence presence = handler.withoutWithheldAddress( FMUCStanzas.enrich( occupant.getPresence(), occupant.getUserAddress(), now, null ) );
            presence.setFrom( occupant.getOccupantJID() );
            presence.setTo( new JID( peer.getNode(), peer.getDomain(), occupant.getNickname() ) );
            handler.sendVia( outbound, presence, FMUCPeerTransmit.Traffic.CATCH_UP );
        }
        // R63: each as a groupchat message with its original time as a delay and its identity. The peer's memory of
        // messages (R28) drops what it had received after all.
        for ( final FMUCMessageIdentity.HeldMessage held : missed ) {
            handler.sendVia( outbound, handler.messageIdentity().toSend( held, peer ), FMUCPeerTransmit.Traffic.CATCH_UP );
        }
    }

    /**
     * Returns the messages that the peer missed while the federation was down (R63): each message in the room's history
     * that did not come from the peer and that the room accepted at or after the given time, oldest first. To be read
     * before the history of a join answer is merged into the room's history, which can push such a message out of a
     * full history (R37).
     *
     * @param peer the bare address of the peer.
     * @param after the time after which the messages were accepted: the time last confirmed, which is the time at
     * which the last probe that the peer answered was sent, or the first attempt to join when none was; null to send
     * none.
     * @return the messages to send back, oldest first; empty when there are none.
     */
    @Nonnull
    private List<FMUCMessageIdentity.HeldMessage> missedBy( @Nonnull final JID peer, @Nullable final Instant after )
    {
        if ( after == null ) {
            return List.of();
        }
        final List<FMUCMessageIdentity.HeldMessage> result = new ArrayList<>();
        for ( final FMUCMessageIdentity.HeldMessage held : handler.messageIdentity().heldHistory() ) {
            final FMUCState.Remembered remembered = held.remembered();
            if ( remembered != null && peer.equals( remembered.node() ) ) {
                continue;
            }
            // A message accepted at that very time is sent as well: the peer drops it if it had it (R28), whereas
            // leaving it out could lose it.
            if ( held.acceptedAt() == null || held.acceptedAt().isBefore( after ) ) {
                continue;
            }
            result.add( held );
        }
        return result;
    }

    /**
     * Returns whether the occupant of a join request changed its presence while the join was in progress: the peer
     * knows it as the request announced it, and live presences are not sent while Joining.
     *
     * @param occupant the occupant of the join request.
     * @param pending what was kept for the join.
     * @return true when its presence differs from the one that the request carried, or that one is not known.
     */
    private boolean presenceChangedSinceTheRequest( @Nonnull final MUCOccupant occupant, @Nonnull final FMUCState.PendingAnswer pending )
    {
        return pending.requestPresence == null || !pending.requestPresence.equals( withRoleAndAffiliation( occupant.getPresence(), occupant ).toXML() );
    }

    static boolean isRequestOccupant( @Nonnull final MUCOccupant occupant, @Nonnull final FMUCState.PendingAnswer pending )
    {
        return pending.requestAuthor.equals( occupant.getUserAddress() ) && FMUCHandler.sameNickname( pending.requestNickname, occupant.getNickname() );
    }

    // ================================================================================================================
    // The joined side
    // ================================================================================================================

    /**
     * Accepts a join request from a permitted room (R9): sends it the room's occupants, history and subject, and then
     * admits the request's occupant.
     *
     * @param request the join request.
     * @param parsed the join request as parsed.
     */
    void acceptJoin( @Nonnull final Presence request, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final JID peer = parsed.peer();
        final FMUCFederation inbound = new FMUCFederation( peer, FMUCFederation.Role.JOINED );
        state.putInbound( inbound );
        inbound.received( clock.instant(), parsed.stamp() );
        inbound.joinCompleted( clock.instant() );
        Log.info( "(room: '{}'): The room '{}' joined this room, for occupant '{}'.", room.getJID(), peer, parsed.nickname() );

        sendAnswer( inbound, parsed.history(), request.getID() );
        if ( answerWasRefused( inbound ) ) {
            return;
        }
        handler.announce( peer, request, parsed );
    }

    /**
     * Returns whether the sender refused a stanza of the answer that was just sent to a joining node, which is a
     * failure of the link (R55) and interrupts the federation: the node cannot complete its join with what is left of
     * the answer, and asks again. The occupant of its request is then not admitted or updated, so that the local
     * occupants are not shown a user of a room that is still waiting for its answer; the request that follows is
     * handled as that of an interrupted node.
     *
     * @param inbound the federation with the joining node, to which the answer was sent.
     * @return true when the federation is no longer Federated.
     */
    private boolean answerWasRefused( @Nonnull final FMUCFederation inbound )
    {
        if ( inbound.getPhase() == FMUCFederation.Phase.FEDERATED ) {
            return false;
        }
        Log.debug( "(room: '{}'): The answer to the join request of '{}' could not be sent in full. The occupant of the request is left as it was until the room asks again.", room.getJID(), inbound.getPeer() );
        return true;
    }

    /**
     * Sends the answer to a join request (R9): one presence for each occupant that is not known through the joining
     * node, the history, then the subject from the room's bare address. The answer is repair traffic, which is paced.
     * What is not yet sent of an answer to an earlier request of the same node is dropped first: this answer replaces
     * it, and the node would otherwise be sent every answer in full, one behind the other. The subject carries the id of
     * the request (R84).
     *
     * @param inbound the federation with the joining node.
     * @param historyRequest the amount of history that the request asked for, or null.
     * @param requestId the id of the join request, or null when it has none.
     */
    private void sendAnswer( @Nonnull final FMUCFederation inbound, @Nullable final HistoryRequest historyRequest, @Nullable final String requestId )
    {
        final JID peer = inbound.getPeer();
        final Instant now = clock.instant();
        handler.supersedeAnswer( peer );
        for ( final MUCOccupant occupant : handler.contributedTo( peer ) ) {
            final Presence presence = handler.withoutWithheldAddress( FMUCStanzas.enrich( occupant.getPresence(), occupant.getUserAddress(), now, null ) );
            presence.setType( null );
            presence.setFrom( occupant.getOccupantJID() );
            presence.setTo( peer );
            handler.sendVia( inbound, presence, FMUCPeerTransmit.Traffic.JOIN_ANSWER );
        }
        for ( final FMUCMessageIdentity.HeldMessage held : handler.messageIdentity().historyFor( historyRequest ) ) {
            handler.sendVia( inbound, handler.messageIdentity().toSend( held, peer ), FMUCPeerTransmit.Traffic.JOIN_ANSWER );
        }
        final Message current = room.getSubjectStanza();
        final Message subject = current == null ? FMUCStanzas.generateEmptySubject( room.getJID() ) : current;
        final Instant setAt = room.getSubjectTime();
        // R34: from the room's bare address, with the time the subject was set as its delay and its timestamp.
        final Instant subjectTime = setAt == null ? now : setAt;
        final Message enriched = FMUCStanzas.enrich( subject, room.getJID(), subjectTime, null );
        enriched.setType( Message.Type.groupchat );
        enriched.setFrom( room.getJID() );
        enriched.setTo( peer );
        FMUCStanzas.withDelay( enriched, subjectTime, room.getJID() );
        if ( requestId != null ) {
            // R84: the subject, which completes the answer, echoes the request's id, so that the joining room can tell
            // this answer from one to an earlier request of its own that is still arriving.
            enriched.setID( requestId );
        }
        handler.sendVia( inbound, enriched, FMUCPeerTransmit.Traffic.JOIN_ANSWER );
    }

    /**
     * Processes a join request from a node that is already Federated (R15, R16).
     *
     * A request with the first-join marker resets what the room holds for that node. A request without it is read in
     * this order: when its author awaits confirmation after a reset, it confirms and updates that occupant; when its
     * author's full address is a confirmed occupant known through the node, or its nickname is held through the node
     * by an occupant with another bare address, the node has lost its state and is joining again, which is a reset;
     * otherwise it is one more occupant joining, which is what older servers send for every occupant.
     *
     * @param inbound the federation with the joining node.
     * @param request the presence.
     * @param parsed the presence as parsed.
     */
    void processJoinRequestFromFederatedNode( @Nonnull final FMUCFederation inbound, @Nonnull final Presence request, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final JID node = inbound.getPeer();
        final JID author = parsed.author();
        if ( parsed.initial() ) {
            reset( inbound, request, parsed );
            return;
        }
        if ( inbound.isAwaitingConfirmation( author ) ) {
            inbound.confirmed( author );
            handler.announce( node, request, parsed );
            return;
        }
        final boolean knownByFullAddress = handler.occupantThrough( node, author ) != null;
        final boolean nicknameHeldByAnother = handler.occupantsThrough( node ).stream()
            .anyMatch( occupant -> FMUCHandler.sameNickname( parsed.nickname(), occupant.getNickname() ) && !author.asBareJID().equals( occupant.getUserAddress().asBareJID() ) );
        if ( knownByFullAddress || nicknameHeldByAnother ) {
            reset( inbound, request, parsed );
            return;
        }
        handler.announce( node, request, parsed );
    }

    /**
     * Handles a join request from a node that the room already knows as a new join (R15): the occupants known through
     * the node await confirmation, the node is sent the answer of R9, and the request's occupant is confirmed and
     * admitted or updated. An occupant that the node does not announce again is removed when its first message,
     * subject change or probe arrives, or when the link timeout has passed (counted from the failure that interrupted
     * the federation or, if there was none, from the first request), so that the room's occupants see only real
     * changes.
     *
     * @param inbound the federation with the joining node.
     * @param request the join request.
     * @param parsed the join request as parsed.
     */
    void reset( @Nonnull final FMUCFederation inbound, @Nonnull final Presence request, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final JID node = inbound.getPeer();
        final JID author = parsed.author();
        final Instant now = clock.instant();
        inbound.resetRequested( handler.addressesThrough( node ), now, settingsFor( inbound ) );
        inbound.rejoined( now, settingsFor( inbound ) );
        Log.info( "(room: '{}'): The room '{}' joined this room again, for occupant '{}'. What the room knows of it is replaced by what it announces.", room.getJID(), node, parsed.nickname() );

        sendAnswer( inbound, parsed.history(), request.getID() );
        if ( answerWasRefused( inbound ) ) {
            return;
        }

        inbound.confirmed( author );
        for ( final MUCOccupant stale : handler.occupantsThrough( node ) ) {
            // The node now gives this nickname to another user: the occupant that held it is gone.
            if ( FMUCHandler.sameNickname( parsed.nickname(), stale.getNickname() ) && !author.asBareJID().equals( stale.getUserAddress().asBareJID() ) && inbound.isAwaitingConfirmation( stale.getUserAddress() ) ) {
                inbound.confirmed( stale.getUserAddress() );
                handler.removeRemote( stale, null );
            }
        }
        handler.announce( node, request, parsed );
    }

    /**
     * Ends a reset (R15): removes the occupants known through the node that it did not announce again.
     *
     * @param inbound the federation with the joining node.
     */
    void removeUnconfirmed( @Nonnull final FMUCFederation inbound )
    {
        final JID node = inbound.getPeer();
        for ( final JID address : inbound.endConfirmation() ) {
            final MUCOccupant occupant = handler.occupantThrough( node, address );
            if ( occupant != null ) {
                Log.debug( "(room: '{}'): Removing '{}', which '{}' did not announce again after it joined again.", room.getJID(), address, node );
                handler.removeRemote( occupant, null );
            }
        }
    }
}
