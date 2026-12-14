/*
 * Copyright (C) 2020-2026 Ignite Realtime Foundation. All rights reserved.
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

import org.dom4j.Attribute;
import org.dom4j.Element;
import org.dom4j.QName;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.streammanagement.RequestingStreamManager;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MUCRoomFMUCAdapter;
import org.jivesoftware.openfire.muc.Role;
import org.jivesoftware.util.LocaleUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.helpers.MessageFormatter;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Federates a chat room with rooms on other servers, as XEP-0289 (Federated MUC for Constrained Environments)
 * describes it, with the additions and decisions of Openfire's FMUC protocol profile: the numbered rules (R1, R2 and
 * so on) that the comments of the FMUC classes cite.
 *
 * A handler is built for a room for each call, over the room and the state that the coordinator of the room's service
 * ({@link FMUCServiceCoordinator}) keeps for it by room address. The room, the MUC service and the admin console reach
 * it only through that coordinator, so it is not part of the public API. It classifies each stanza that another node sends, applies the rules of the
 * profile, and drives the state of the room's federations: the one with the room that this room joins (its outbound
 * peer) and those with the rooms that join it. That state is held in {@link FMUCState}; deadlines are kept by each
 * {@link FMUCFederation} and acted on when the ticker of the room's service ({@link FMUCTicker}, owned by its
 * coordinator) calls {@link #tick(Instant)}. What a join moves (the request, the answer and the catch-up, and on the
 * joined side the answer and the reset) is done by its {@link FMUCSynchroniser}; which rooms may federate and what a
 * peer may claim are decided by its {@link FMUCPeerPolicy}; the memory of messages and the room's history are kept by
 * its {@link FMUCMessageIdentity}; and private messages are handled by its {@link FMUCPrivateMessages}.
 *
 * Every method that changes state is to be invoked while holding the lock of the room.
 */
class FMUCHandler
{
    private static final Logger Log = LoggerFactory.getLogger( FMUCHandler.class );

    /**
     * Qualified name of the element that denotes FMUC functionality, as specified by XEP-0289.
     */
    static final QName FMUC = FMUCStanzas.FMUC;

    /**
     * The element of a presence that marks it as a request to join a room (XEP-0045).
     */
    private static final QName MUC_JOIN = QName.get( "x", "http://jabber.org/protocol/muc" );

    /**
     * The element of a presence that carries an occupant's role, affiliation and status codes (XEP-0045).
     */
    static final QName MUC_USER = QName.get( "x", "http://jabber.org/protocol/muc#user" );

    /**
     * The status code of XEP-0045 with which a presence announces a new nickname.
     */
    private static final String STATUS_NICKNAME_CHANGE = "303";

    /**
     * The status code of XEP-0045 for an occupant that a moderator kicked.
     */
    private static final String STATUS_KICKED = "307";

    /**
     * The prefix of the 'id' of a kick that a local moderator relayed to the node of a remote occupant (R88), by which a
     * refusal of the kick is matched to it.
     */
    static final String KICK_ID_PREFIX = "fmuc-kick-";

    /**
     * The status code of XEP-0045 with which an occupant is shown as removed because of a system or network failure.
     */
    private static final int STATUS_REMOVED_BY_FAILURE = 333;

    /**
     * The largest number of occupants that a room admits through one node, and that the answer to a join request may
     * announce (R79).
     */
    static final int MAX_OCCUPANTS_THROUGH_ONE_NODE = 1000;

    /**
     * The largest number of live stanzas that a room holds while a join is in progress (R76, R79).
     */
    static final int MAX_HELD_DURING_JOIN = 100;

    /**
     * The largest number of history messages that a room asks for in a join request and that the answer to it may make
     * the room hold, when the room keeps all its history (R7, R79): the number of messages whose identity a room
     * remembers (R28).
     */
    static final int MAX_HISTORY_IN_ANSWER_WHEN_ALL_KEPT = 1000;

    /**
     * The largest number of characters of text supplied by another node (the reason of a refusal) that is logged or
     * kept.
     */
    static final int MAX_PEER_TEXT_LENGTH = 200;

    /**
     * How far ahead of the local clock the time of a live subject change may be (R49).
     */
    static final Duration MAX_CLOCK_AHEAD = Duration.ofMinutes( 1 );

    /**
     * A control character, which a peer could put in what is logged of a stanza that the room drops to break the line.
     */
    private static final Pattern CONTROL_CHARACTER = Pattern.compile( "\\p{Cntrl}" );

    /**
     * How far before the latest timestamp received from a peer the history asked for at a join starts (R62).
     */
    static final Duration SINCE_MARGIN = Duration.ofMinutes( 1 );

    /**
     * The error conditions with which a stanza of any kind, a probe included, comes back when the server cannot deliver
     * it to the other server: a failure of the link (R55).
     */
    private static final Set<PacketError.Condition> LINK_FAILURES = EnumSet.of(
        PacketError.Condition.remote_server_not_found,
        PacketError.Condition.remote_server_timeout );

    /**
     * The error conditions with which an answer to a probe that is no longer pending does not show that the peer can
     * be reached (R14, R54): those of LINK_FAILURES, and 'service-unavailable', with which Stream Management returns
     * a probe that it held unacknowledged when the session that carried it ends without being resumed (as after the
     * close of R91). This server, not the peer's, sends that error, from the address the probe was sent to.
     */
    private static final Set<PacketError.Condition> NOT_FROM_THE_PEER = EnumSet.of(
        PacketError.Condition.remote_server_not_found,
        PacketError.Condition.remote_server_timeout,
        PacketError.Condition.service_unavailable );

    /**
     * The further error conditions that are a failure of the link when a presence or message comes back with them
     * (R55).
     */
    private static final Set<PacketError.Condition> DELIVERY_FAILURES = EnumSet.of(
        PacketError.Condition.service_unavailable,
        PacketError.Condition.recipient_unavailable );

    /**
     * Sends stanzas through the packet router of the server.
     */
    private static final FMUCOutbox ROUTER_OUTBOX = stanza -> XMPPServer.getInstance().getPacketRouter().route(stanza);

    /**
     * The room for which this handler operates.
     */
    private final FMUCRoom room;

    /**
     * Sends stanzas to other FMUC nodes.
     */
    private final FMUCOutbox outbox;

    /**
     * The source of the current time.
     */
    private final Clock clock;

    /**
     * The source of the durations and limits that govern the federations with each peer server (R86).
     */
    private final FMUCSettings.Source settings;

    /**
     * The source of the setting that lists the presence extensions removed from what is sent to a peer (R85); it
     * supplies null or nothing when no extension is listed.
     */
    private final Supplier<String> strippedPresenceExtensions;

    /**
     * Takes the stanzas that the room sends to other nodes, and has them written when their turn comes: the sender of
     * the room's service, which schedules what all its rooms send to each peer server.
     */
    private final FMUCTransmitter transmitter;

    /**
     * Returns the ticker with which the room registers its deadlines (that of the room's service), or null for a
     * handler that is driven by its caller (in tests) or whose room's service has none.
     */
    private final Supplier<FMUCTicker> ticker;

    /**
     * Returns the state of the outgoing server-to-server session from the room's service to a peer server's domain
     * (R90).
     */
    private final Function<String, FMUCLinkCloseSource.SessionState> outgoingSessions;

    /**
     * Closes the outgoing server-to-server session from the room's service to a peer server's domain over which a
     * probe went unanswered (R91).
     */
    private final FMUCLinkCloseSource.StalledSessionCloser stalledSessions;

    /**
     * Everything that FMUC remembers for the room: the state that the coordinator of the room's service keeps for it,
     * by room address. Its monitor is held by each method of this handler that is invoked from outside, as handlers for
     * the same room are built for each call and share only this state.
     */
    private final FMUCState state;

    /**
     * What the coordinator of the room's service keeps for the room on this server only: the times of stray end
     * notices, and two warnings.
     */
    private final FMUCRoomLocalState local;

    /**
     * Invoked when FMUC is found switched off for the server or the room, after its federations are ended, so that the
     * coordinator forgets the room's state (R1).
     */
    private final Runnable forget;

    /**
     * Where the room's high-water mark is kept across a restart (R64).
     */
    private final FMUCHighWaterMarkStore marks;

    /**
     * The part that synchronises the room with a peer whenever a federation is set up: the join request, the answer and
     * the catch-up on the joining side, and the answer and the reset on the joined side.
     */
    private final FMUCSynchroniser synchroniser;

    /**
     * The part that decides which rooms may federate with the room and what a peer may claim.
     */
    private final FMUCPeerPolicy peerPolicy;

    /**
     * The part that remembers the messages the room accepted and handles the room's history for federations.
     */
    private final FMUCMessageIdentity messageIdentity;

    /**
     * The part that sends, routes and returns private messages that cross a federation.
     */
    private final FMUCPrivateMessages privateMessages;

    /**
     * Creates a handler for a room, over the state that the given coordinator keeps for it, so that every handler for
     * the room, and every copy of the room, finds the same state. A room whose service has no coordinator gets state of
     * its own, which nothing keeps after the call.
     *
     * @param chatroom the room.
     * @param coordinator the coordinator of the room's service, or null when the service has none.
     */
    FMUCHandler(@Nonnull MUCRoom chatroom, @Nullable FMUCServiceCoordinator coordinator) {
        this.room = MUCRoomFMUCAdapter.of( chatroom, FMUCRoom.Access.GRANTED );
        this.outbox = ROUTER_OUTBOX;
        this.clock = Clock.systemUTC();
        this.settings = coordinator == null ? peerDomain -> FMUCSettings.fromProperties() : coordinator.getSettings();
        if ( coordinator == null ) {
            this.state = new FMUCState();
            this.local = new FMUCRoomLocalState();
            this.forget = () -> {};
            // Nothing sends for a room whose service has no coordinator: what the room queues is never written.
            this.transmitter = new FMUCTransmitter( ROUTER_OUTBOX, clock, settings, task -> {
                throw new RejectedExecutionException( "The service of room '" + chatroom.getName() + "' has no FMUC sender." );
            }, FMUCPeerTransmit.WINDOW_SIZE, FMUCPeerTransmit.QUEUE_BOUND );
            this.ticker = () -> null;
            this.outgoingSessions = peerDomain -> FMUCLinkCloseSource.SessionState.NONE;
            this.stalledSessions = (peerDomain, probeSentAt, now) -> false;
            this.strippedPresenceExtensions = () -> null;
            this.marks = FMUCHighWaterMarkStore.NONE;
        } else {
            final JID address = chatroom.getJID();
            this.state = coordinator.stateFor( chatroom );
            this.local = coordinator.localStateFor( address );
            this.forget = () -> coordinator.forget( address );
            this.transmitter = coordinator.getTransmitter();
            this.ticker = coordinator::getTicker;
            this.outgoingSessions = coordinator::outgoingSessionTo;
            this.stalledSessions = coordinator::closeStalledOutgoingSession;
            this.strippedPresenceExtensions = coordinator::getStrippedPresenceExtensions;
            this.marks = coordinator.getHighWaterMarks();
        }
        this.synchroniser = new FMUCSynchroniser( this, room, clock, settings, state, local );
        this.peerPolicy = new FMUCPeerPolicy( room );
        this.messageIdentity = new FMUCMessageIdentity( this, room, clock, state );
        this.privateMessages = new FMUCPrivateMessages( this, room, clock, settings, local );
    }

    /**
     * Creates a handler that operates on an abstraction of a room, sends through the given outbox and reads the given
     * clock, which allows it to be used without a running server. It has state of its own. Its deadlines are acted on
     * only when its caller invokes {@link #tick(Instant)}.
     *
     * @param room what the handler needs from the room for which it operates.
     * @param outbox sends stanzas to other FMUC nodes.
     * @param clock the source of the current time.
     * @param settings the source of the durations and limits that govern federations.
     * @param executor runs the task that writes the stanzas that the handler queued. Repairs are not paced: everything
     * is written, in order, when the task runs.
     */
    FMUCHandler(@Nonnull FMUCRoom room, @Nonnull FMUCOutbox outbox, @Nonnull Clock clock, @Nonnull Supplier<FMUCSettings> settings, @Nonnull Executor executor) {
        this( room, outbox, clock, settings, new FMUCTransmitter( outbox, clock, settings, executor, Integer.MAX_VALUE, FMUCPeerTransmit.QUEUE_BOUND ) );
    }

    /**
     * Creates a handler that operates on an abstraction of a room and sends through the given sender, which allows it
     * to be used without a running server. It has state of its own. Its deadlines are acted on only when its caller
     * invokes {@link #tick(Instant)}.
     *
     * @param room what the handler needs from the room for which it operates.
     * @param outbox answers an IQ request while FMUC is off, which is not queued.
     * @param clock the source of the current time.
     * @param settings the source of the durations and limits that govern federations.
     * @param transmitter takes the stanzas that the handler sends to other FMUC nodes.
     */
    FMUCHandler(@Nonnull FMUCRoom room, @Nonnull FMUCOutbox outbox, @Nonnull Clock clock, @Nonnull Supplier<FMUCSettings> settings, @Nonnull FMUCTransmitter transmitter) {
        this( room, outbox, clock, FMUCSettings.Source.same( settings ), transmitter, FMUCHighWaterMarkStore.NONE,
            peerDomain -> FMUCLinkCloseSource.SessionState.NONE, ( peerDomain, probeSentAt, now ) -> false );
    }

    /**
     * Creates a handler that operates on an abstraction of a room, sends through the given sender, keeps the room's
     * high-water mark in the given store, reads the state of the outgoing session to each peer server from the given
     * source and asks the given closer to close the outgoing session to a peer server over which a probe went
     * unanswered (R91), which allows it to be used without a running server. It has state of its own. Its deadlines are
     * acted on only when its caller invokes {@link #tick(Instant)}.
     *
     * @param room what the handler needs from the room for which it operates.
     * @param outbox answers an IQ request while FMUC is off, which is not queued.
     * @param clock the source of the current time.
     * @param settings the source of the durations and limits that govern the federations with each peer server.
     * @param transmitter takes the stanzas that the handler sends to other FMUC nodes.
     * @param marks where the room's high-water mark is kept across a restart.
     * @param outgoingSessions returns the state of the outgoing session to a peer server's domain (R90).
     * @param stalledSessions closes the outgoing session to a peer server's domain over which a probe went unanswered.
     */
    FMUCHandler(@Nonnull FMUCRoom room, @Nonnull FMUCOutbox outbox, @Nonnull Clock clock, @Nonnull FMUCSettings.Source settings, @Nonnull FMUCTransmitter transmitter, @Nonnull FMUCHighWaterMarkStore marks, @Nonnull Function<String, FMUCLinkCloseSource.SessionState> outgoingSessions, @Nonnull FMUCLinkCloseSource.StalledSessionCloser stalledSessions) {
        this.marks = marks;
        this.room = room;
        this.outbox = outbox;
        this.clock = clock;
        this.settings = settings;
        this.transmitter = transmitter;
        this.outgoingSessions = outgoingSessions;
        this.stalledSessions = stalledSessions;
        this.ticker = () -> null;
        this.strippedPresenceExtensions = () -> null;
        this.state = new FMUCState();
        this.local = new FMUCRoomLocalState();
        this.forget = () -> {};
        this.synchroniser = new FMUCSynchroniser( this, room, clock, settings, state, local );
        this.peerPolicy = new FMUCPeerPolicy( room );
        this.messageIdentity = new FMUCMessageIdentity( this, room, clock, state );
        this.privateMessages = new FMUCPrivateMessages( this, room, clock, settings, local );
    }

    /**
     * Returns the settings that govern a federation: those for the server of its peer, as the room's service resolves
     * them (R86).
     *
     * @param federation the federation.
     * @return the settings.
     */
    @Nonnull
    private FMUCSettings settingsFor( @Nonnull final FMUCFederation federation )
    {
        return settings.forPeer( federation.getPeer().getDomain() );
    }

    /**
     * Returns the part of this handler that synchronises the room with a peer whenever a federation is set up.
     *
     * @return the synchroniser, which shares this handler's room and state.
     */
    @Nonnull
    FMUCSynchroniser synchroniser()
    {
        return synchroniser;
    }

    /**
     * Returns the part of this handler that decides which rooms may federate with the room and what a peer may claim.
     *
     * @return the peer policy, which reads this handler's room.
     */
    @Nonnull
    FMUCPeerPolicy peerPolicy()
    {
        return peerPolicy;
    }

    /**
     * Returns the part of this handler that remembers the messages the room accepted and handles its history.
     *
     * @return the message identity, which shares this handler's room and state.
     */
    @Nonnull
    FMUCMessageIdentity messageIdentity()
    {
        return messageIdentity;
    }

    /**
     * Returns the part of this handler that sends, routes and returns private messages that cross a federation.
     *
     * @return the private messages part, which shares this handler's room.
     */
    @Nonnull
    FMUCPrivateMessages privateMessages()
    {
        return privateMessages;
    }

    // ================================================================================================================
    // Entry points
    // ================================================================================================================

    /**
     * Acts on every deadline of the federations of the room that has passed. To be invoked periodically, while
     * holding the lock of the room.
     *
     * A room for which FMUC is off keeps no federation: should one be left (FMUC was switched off and the handler was
     * not yet told, which happens when the ticker reaches the room before the listener of the switch does), it is ended
     * as a switch-off ends it (R51): the peers are sent the leaves and end notices, the occupants known through them are
     * removed, and no state or deadline is left (R1).
     *
     * @param now the current time.
     * @return true when anything changed, so that the room needs to be synchronised with the cluster.
     */
    boolean tick(@Nonnull Instant now) {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                final boolean changed = hasFederations();
                if ( changed ) {
                    endAll( switchedOffCause() );
                }
                afterChange();
                forgetWhenSwitchedOff();
                return changed;
            }
            boolean changed = false;

            final FMUCFederation outbound = state.getOutbound();
            if ( outbound != null && outbound.isPeerWithoutFmuc() && outbound.getOwedOrdinaryLeave() != null ) {
                sendOwedOrdinaryLeave( outbound );
                changed |= outbound.getOwedOrdinaryLeave() == null;
            }
            if ( outbound != null ) {
                final FMUCSettings s = settingsFor( outbound );
                final boolean outboundWasHeld = outbound.isHeldForResumption();
                final List<FMUCFederation.Action> actions = outbound.tick( now, s, windowConfirmedBy( outbound ), windowPingOf( outbound ), outgoingSessionOf( outbound ) );
                changed |= !actions.isEmpty() || outboundWasHeld != outbound.isHeldForResumption();
                for ( final FMUCFederation.Action action : actions ) {
                    if ( action instanceof FMUCFederation.JoinTimedOut ) {
                        // What arrived of the answer is kept: should the rest of it arrive after all, the join resumes
                        // and completes with all of it (see FMUCSynchroniser#processWhileWaiting).
                        Log.info( "(room: '{}'): Nothing arrived from '{}' for the join timeout while the room awaited the answer to its join request. The room keeps what arrived of the answer, probes the link, and asks again once a probe is answered.", room.getJID(), outbound.getPeer() );
                    } else if ( action instanceof FMUCFederation.RetryJoin ) {
                        retryJoin( outbound, now, s );
                    } else if ( action instanceof FMUCFederation.SendProbe && outbound.getPhase() == FMUCFederation.Phase.WAITING && !synchroniser.wouldAskAgain( outbound ) ) {
                        // The outbound peer was changed or cleared, or the room has no occupant left for it: there is
                        // no link to probe, and the retry ends the federation or joins the new peer.
                        retryJoin( outbound, now, s );
                    } else if ( action instanceof FMUCFederation.SendProbe && outbound.getPhase() == FMUCFederation.Phase.WAITING ) {
                        Log.debug( "(room: '{}'): Nothing was heard from '{}' since the link failed. Probing the link before asking to join again.", room.getJID(), outbound.getPeer() );
                        actOnLinkAction( outbound, action );
                    } else if ( action instanceof FMUCFederation.Lost ) {
                        Log.info( "(room: '{}'): The link timeout passed without the federation with '{}' being re-established. Its occupants are removed.", room.getJID(), outbound.getPeer() );
                        removeOccupantsThrough( outbound.getPeer(), STATUS_REMOVED_BY_FAILURE );
                    } else {
                        actOnLinkAction( outbound, action );
                    }
                }
            }

            for ( final FMUCFederation inbound : new ArrayList<>( state.getInbound() ) ) {
                final FMUCSettings s = settingsFor( inbound );
                final Instant windowConfirmed = windowConfirmedBy( inbound );
                final Instant windowPing = windowPingOf( inbound );
                // Repair traffic that moved since the last tick is progress of a reset (R83): it is counted before the
                // deadline of the reset is read, so that occupants whose announcement waits behind it are not removed.
                inbound.linkProgressed( windowConfirmed, windowPing, s );
                if ( inbound.isConfirmationDue( now ) ) {
                    synchroniser.removeUnconfirmed( inbound );
                    changed = true;
                }
                final boolean inboundWasHeld = inbound.isHeldForResumption();
                final List<FMUCFederation.Action> actions = inbound.tick( now, s, windowConfirmed, windowPing, outgoingSessionOf( inbound ) );
                changed |= !actions.isEmpty() || inboundWasHeld != inbound.isHeldForResumption();
                for ( final FMUCFederation.Action action : actions ) {
                    if ( action instanceof FMUCFederation.Lost ) {
                        Log.info( "(room: '{}'): The link timeout passed without '{}' joining again. Its occupants are removed.", room.getJID(), inbound.getPeer() );
                        state.removeInbound( inbound.getPeer() );
                        removeOccupantsThrough( inbound.getPeer(), STATUS_REMOVED_BY_FAILURE );
                    } else {
                        actOnLinkAction( inbound, action );
                    }
                }
            }
            expireRelayedKicks( now );
            afterChange();
            return changed;
        }
    }

    /**
     * Returns when the server of a federation's peer last confirmed a window of repair stanzas: progress, other than
     * stanzas of the peer room itself, from which the deadlines of the link are measured (R83).
     *
     * @param federation the federation.
     * @return when the peer's server last confirmed a window of repair stanzas, or null when it never did.
     */
    @Nullable
    private Instant windowConfirmedBy( @Nonnull final FMUCFederation federation )
    {
        return transmitter.windowConfirmedAt( federation.getPeer().getDomain() );
    }

    /**
     * Returns when the server of a federation's peer last sent the ping that follows a window of its own repair
     * stanzas: progress from which the deadlines of the link are measured, a probe's for one further probe timeout
     * at most (R83).
     *
     * @param federation the federation.
     * @return when the peer's server last sent such a ping, or null when it never did.
     */
    @Nullable
    private Instant windowPingOf( @Nonnull final FMUCFederation federation )
    {
        return transmitter.windowPingAt( federation.getPeer().getDomain() );
    }

    /**
     * Returns the state of the outgoing server-to-server session that carries what the room sends to a federation's
     * peer (R90).
     *
     * @param federation the federation.
     * @return the state of the session from the room's service to the domain of the peer room.
     */
    @Nonnull
    private FMUCLinkCloseSource.SessionState outgoingSessionOf( @Nonnull final FMUCFederation federation )
    {
        return outgoingSessions.apply( federation.getPeer().getDomain() );
    }

    /**
     * Sends a new join request to the outbound peer, or ends the federation when the room has no occupant left for
     * it (R14). A request that cannot be built leaves a retry scheduled, so that one failure does not stop the room
     * joining for good.
     *
     * @param outbound the federation with the outbound peer, which is Waiting.
     * @param now the current time.
     * @param s the settings.
     */
    private void retryJoin( @Nonnull final FMUCFederation outbound, @Nonnull final Instant now, @Nonnull final FMUCSettings s )
    {
        try {
            synchroniser.retryJoin( outbound );
        } catch ( final RuntimeException e ) {
            Log.warn( "(room: '{}'): Could not send a join request to '{}'. The room tries again later.", room.getJID(), outbound.getPeer(), e );
            state.pending = null;
            outbound.joinFailed( FMUCCause.JOIN_REQUEST_NOT_SENT, now, s );
        }
    }

    /**
     * Carries out an action about the link of a federation: sends a probe (R14, R54, R58), records that the federation
     * was interrupted (R56), or closes the outgoing session to the peer's server over which a probe went unanswered
     * (R91).
     *
     * @param federation the federation that returned the action.
     * @param action the action.
     */
    private void actOnLinkAction( @Nonnull final FMUCFederation federation, @Nonnull final FMUCFederation.Action action )
    {
        if ( action instanceof FMUCFederation.SendProbe ) {
            Log.trace( "(room: '{}'): Probing the link to '{}'.", room.getJID(), federation.getPeer() );
            send( FMUCStanzas.probe( room.getJID(), federation.getPeer(), ((FMUCFederation.SendProbe) action).id() ) );
        } else if ( action instanceof FMUCFederation.Interrupted ) {
            logInterrupted( federation, ((FMUCFederation.Interrupted) action).cause() );
            // What is not yet sent of a repair is stale: the peer would drop it, and the next probe and join request would wait behind it.
            discardRepairs( federation.getPeer() );
        } else if ( action instanceof FMUCFederation.CloseStalledSession close ) {
            // R91: the connection that the unanswered probe went over may be stalled; what the room sends next opens a
            // new one. The source logs the close, once for all the rooms whose probes went over that connection.
            if ( !stalledSessions.closeStalledOutgoingSession( federation.getPeer().getDomain(), close.probeSentAt(), clock.instant() ) ) {
                Log.debug( "(room: '{}'): No outgoing server-to-server session to '{}' was closed after the probe went unanswered: none has a connection, or it was closed since the probe was sent.", room.getJID(), federation.getPeer().getDomain() );
            }
        }
    }

    /**
     * Logs that a federation was interrupted (R56, R72).
     *
     * @param federation the federation.
     * @param cause the failure that interrupted it.
     */
    private void logInterrupted( @Nonnull final FMUCFederation federation, @Nonnull final FMUCCause cause )
    {
        if ( federation.getRole() == FMUCFederation.Role.JOINING ) {
            Log.info( "(room: '{}'): The link to '{}' failed: {}. Nothing more is sent to it, its occupants stay listed, and the room joins it again.", room.getJID(), federation.getPeer(), cause );
        } else {
            Log.info( "(room: '{}'): The link to '{}' failed: {}. Nothing more is sent to it, its occupants stay listed, and the room waits for it to join again.", room.getJID(), federation.getPeer(), cause );
        }
    }

    /**
     * Returns whether the room holds any federation, in any phase.
     *
     * @return true when there is an outbound or an inbound federation.
     */
    private boolean hasFederations()
    {
        return state.getOutbound() != null || !state.getInbound().isEmpty();
    }

    /**
     * Returns whether any federation of the room has a deadline, so that the room needs to be told the time.
     *
     * @return true when a deadline is set.
     */
    boolean hasDeadlines() {
        synchronized ( state ) {
            if ( !local.pendingKicks.isEmpty() || !local.passedKicks.isEmpty() ) {
                return true;
            }
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound != null && outbound.hasDeadline() ) {
                return true;
            }
            return state.getInbound().stream().anyMatch( FMUCFederation::hasDeadline );
        }
    }

    /**
     * Processes an error stanza that was returned by, or on behalf of, a room with which the local room is federated
     * or federating.
     *
     * @param stanza the error stanza.
     * @return true when the error came from a room with which the local room has a federation, so that it is not to be
     * processed any further; false when it is not for FMUC.
     */
    boolean processPeerError(@Nonnull Packet stanza) {
        synchronized ( state ) {
            if ( !isEnabled() || stanza.getFrom() == null ) {
                return false;
            }
            final FMUCFederation federation = federationWith( stanza.getFrom().asBareJID() );
            if ( federation == null ) {
                return false;
            }
            final PacketError.Condition condition = conditionOf( stanza );
            final boolean generatedHere = isGeneratedByThisServer( stanza );
            if ( stanza instanceof Message && privateMessages.returnedForRelayed( federation.getPeer(), (Message) stanza, null ) ) {
                // R31: an error for a private message that the room relayed is given to its sender. It is a failure of
                // the link only when this server, not the peer's, could not deliver it (R55): an occupant that cannot
                // be reached there says nothing about the link.
                if ( generatedHere || ( condition != null && LINK_FAILURES.contains( condition ) ) ) {
                    linkFailed( federation, FMUCCause.returnedWithError( stanza.getElement().getName(), condition == null ? "undefined-condition" : condition.toXMPP() ) );
                    afterChange();
                }
                return true;
            }
            if ( generatedHere ) {
                // This server gave up on the stanza without knowing whether the peer received it (R55, R66).
                linkFailed( federation, FMUCCause.returnedWithError( stanza.getElement().getName(), condition == null ? "undefined-condition" : condition.toXMPP() ) );
                afterChange();
                return true;
            }
            if ( condition == null || !( LINK_FAILURES.contains( condition ) || DELIVERY_FAILURES.contains( condition ) ) ) {
                if ( relayedKickRefused( stanza ) ) {
                    afterChange();
                    return true;
                }
                // Any other error is not a failure of the link (R55): it is logged and changes nothing.
                if ( Log.isDebugEnabled() ) {
                    Log.debug( "(room: '{}'): An error returned by '{}' is not a failure of the link, and changes nothing: {}", room.getJID(), stanza.getFrom(), stanza.toXML() );
                }
                return true;
            }
            linkFailed( federation, FMUCCause.returnedWithError( stanza.getElement().getName(), condition.toXMPP() ) );
            afterChange();
            return true;
        }
    }

    /**
     * Processes a presence or message without an 'fmuc' element from the room's outbound peer (R14). While the room is
     * joining that peer, such a stanza that is not an error shows that the peer's server does not implement FMUC: it
     * took the join request for an ordinary join, and answers as a group chat service answers a user (a self-presence,
     * history, the subject). The room then leaves that room as an ordinary user leaves, logs a warning, records why for
     * the Federation page, and does not ask to join it again until its federation settings change. Once that is known,
     * further stanzas without an 'fmuc' element from that room are claimed and dropped.
     *
     * An Openfire peer is not taken for such a server: with FMUC off it claims a join request and sends nothing back,
     * and with FMUC on every answer carries an 'fmuc' element (R78).
     *
     * @param stanza a stanza without an 'fmuc' element, addressed to the room.
     * @return true when the stanza is from the outbound peer and was processed here; false when it is not FMUC's.
     */
    boolean processStanzaWithoutFmuc( @Nonnull final Packet stanza )
    {
        synchronized ( state ) {
            if ( !isEnabled() || stanza.getFrom() == null || stanza instanceof IQ || "error".equals( stanza.getElement().attributeValue( "type" ) ) ) {
                return false;
            }
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound == null || !outbound.getPeer().equals( stanza.getFrom().asBareJID() ) ) {
                return false;
            }
            if ( outbound.isPeerWithoutFmuc() ) {
                sendOwedOrdinaryLeave( outbound );
                if ( Log.isTraceEnabled() ) {
                    Log.trace( "(room: '{}'): Dropping a stanza without FMUC from '{}', whose server does not implement FMUC: {}", room.getJID(), outbound.getPeer(), stanza.toXML() );
                }
                return true;
            }
            final FMUCState.PendingAnswer pending = state.pending;
            if ( outbound.getPhase() != FMUCFederation.Phase.JOINING || pending == null ) {
                return false;
            }
            final JID peer = outbound.getPeer();
            final Presence leave = new Presence( Presence.Type.unavailable );
            leave.setFrom( new JID( room.getJID().getNode(), room.getJID().getDomain(), pending.requestNickname ) );
            leave.setTo( new JID( peer.getNode(), peer.getDomain(), pending.requestNickname ) );
            final boolean leaveSent = send( leave );
            state.pending = null;
            final Instant now = clock.instant();
            outbound.peerWithoutFmuc( FMUCCause.PEER_WITHOUT_FMUC, now, settingsFor( outbound ) );
            if ( !leaveSent ) {
                // The sender refused the leave: it is sent again later, so that the room's ordinary occupant does not
                // stay in the peer room.
                outbound.owesOrdinaryLeave( pending.requestNickname );
            }
            discardRepairs( peer );
            // Occupants that a federation before this join left listed (R57) are removed now: no join will complete to
            // replace them, and the link deadline no longer stands.
            removeOccupantsThrough( peer, null );
            if ( FMUCDropLog.PEERS_WITHOUT_FMUC.shouldWarn( peer.getDomain(), now ) ) {
                Log.warn( "(room: '{}'): The server of '{}', the room to join, does not implement FMUC: it took the join request for an ordinary join. The room left it, and will not ask to join it again until its federation settings change.", room.getJID(), peer );
            }
            afterChange();
            return true;
        }
    }

    /**
     * Sends the leave of the room's ordinary occupant in an outbound peer that does not implement FMUC, when the sender
     * refused it before.
     *
     * @param outbound the federation with the outbound peer, found not to implement FMUC.
     */
    private void sendOwedOrdinaryLeave( @Nonnull final FMUCFederation outbound )
    {
        final String nickname = outbound.getOwedOrdinaryLeave();
        if ( nickname == null ) {
            return;
        }
        final JID peer = outbound.getPeer();
        final Presence leave = new Presence( Presence.Type.unavailable );
        leave.setFrom( new JID( room.getJID().getNode(), room.getJID().getDomain(), nickname ) );
        leave.setTo( new JID( peer.getNode(), peer.getDomain(), nickname ) );
        if ( send( leave ) ) {
            outbound.owesOrdinaryLeave( null );
        }
    }

    /**
     * Acts on a failure of the link to a peer (R55). While the request is the only thing sent (Joining), the join has
     * failed and the room is Waiting (R13). A Federated federation is interrupted (R56): nothing more is sent to the
     * peer, its occupants stay listed (R57), a joining room joins again after the retry interval and a joined room
     * waits to be joined. No end notice is sent because of a failure. In any other phase the failure changes nothing.
     *
     * @param federation the federation with the peer.
     * @param cause the failure.
     */
    private void linkFailed( @Nonnull final FMUCFederation federation, @Nonnull final FMUCCause cause )
    {
        final Instant now = clock.instant();
        // Whatever was sent into the link may be lost: the room probes it before it asks to join again (R14).
        federation.linkWentSilent();
        if ( federation.getRole() == FMUCFederation.Role.JOINING && federation.getPhase() == FMUCFederation.Phase.JOINING ) {
            state.pending = null;
            federation.joinFailed( cause, now, settingsFor( federation ) );
            Log.info( "(room: '{}'): The join request to '{}' failed: {}. The room tries again later.", room.getJID(), federation.getPeer(), cause );
            return;
        }
        if ( federation.getPhase() == FMUCFederation.Phase.WAITING && federation.hasPendingProbe() ) {
            federation.probeBeforeJoinFailed( now, settingsFor( federation ) );
            Log.debug( "(room: '{}'): The probe that precedes a join request to '{}' failed: {}. The room tries again later.", room.getJID(), federation.getPeer(), cause );
            return;
        }
        final List<FMUCFederation.Action> actions = federation.failure( cause, now, settingsFor( federation ) );
        if ( actions.isEmpty() ) {
            Log.debug( "(room: '{}'): The link to '{}' failed again ({}), while it is {}.", room.getJID(), federation.getPeer(), cause, federation.getPhase() );
        }
        for ( final FMUCFederation.Action action : actions ) {
            actOnLinkAction( federation, action );
        }
    }

    /**
     * Processes the answer to a probe that the local room sent to a room with which it is federated (R54).
     *
     * A result, or an error that shows that the peer's server received the probe, confirms the link as of the time the
     * probe was sent. An error that this server generated (one with which it could not deliver the probe, or one that
     * names this server as the entity that generated it, with which Stream Management returns a probe that it gave
     * up on) is a failure of the link (R55): the peer did not answer, and what the probe covers may be lost. An answer
     * whose identifier matches no pending probe, or that arrives after the probe timed out, confirms nothing; to a
     * room that is Waiting it shows that the peer can be reached (R14), unless it is an error that this server returns
     * in the peer's name (NOT_FROM_THE_PEER, or one that names this server).
     *
     * @param answer the answer (a result or an error).
     * @return true when the answer came from a room with which the local room has a federation, so that it is not to be
     * processed any further; false when it is not for FMUC.
     */
    boolean processProbeAnswer(@Nonnull IQ answer) {
        synchronized ( state ) {
            if ( !isEnabled() || answer.getFrom() == null ) {
                return false;
            }
            final FMUCFederation federation = federationWith( answer.getFrom().asBareJID() );
            if ( federation == null ) {
                return false;
            }
            final PacketError.Condition condition = answer.getType() == IQ.Type.error ? conditionOf( answer ) : null;
            final boolean generatedHere = answer.getType() == IQ.Type.error && isGeneratedByThisServer( answer );
            if ( !federation.isProbePending( answer.getID() ) ) {
                if ( Log.isDebugEnabled() ) {
                    Log.debug( "(room: '{}'): Ignoring an answer from '{}' that matches no pending probe: {}", room.getJID(), answer.getFrom(), answer.toXML() );
                }
                if ( federation.getPhase() == FMUCFederation.Phase.WAITING && !generatedHere && ( condition == null || !NOT_FROM_THE_PEER.contains( condition ) ) ) {
                    // It confirms nothing, but it came from the peer's server: a room that waits to join again into a
                    // link that it had not heard from need not wait any longer (R14). After a silent outage the
                    // answers to the probes sent during it arrive together, the pending one not always among them.
                    federation.received( clock.instant(), null );
                    afterChange();
                }
                return true;
            }
            if ( generatedHere || ( condition != null && LINK_FAILURES.contains( condition ) ) ) {
                // The peer did not answer: this server returned the probe, because it could not reach the peer's
                // server, or because Stream Management gave up on it. What the probe covers may be lost (R55, R66).
                linkFailed( federation, FMUCCause.returnedWithError( "probe", condition == null ? "undefined-condition" : condition.toXMPP() ) );
                afterChange();
                return true;
            }
            if ( condition == PacketError.Condition.item_not_found && federation.getPhase() != FMUCFederation.Phase.WAITING ) {
                // The peer room no longer exists (R78): this is read as an end notice from it (R52).
                Log.info( "(room: '{}'): '{}' answered a probe with 'item-not-found': the room no longer exists. This is taken as an end notice.", room.getJID(), answer.getFrom() );
                endNoticeReceived( federation );
                afterChange();
                return true;
            }
            final Instant now = clock.instant();
            if ( federation.probeAnswered( answer.getID(), now ) ) {
                Log.debug( "(room: '{}'): '{}' answered the probe that precedes a join request: the link works. Asking to join again.", room.getJID(), answer.getFrom() );
                retryJoin( federation, now, settingsFor( federation ) );
            } else {
                Log.trace( "(room: '{}'): '{}' answered a probe.", room.getJID(), answer.getFrom() );
            }
            afterChange();
            return true;
        }
    }

    /**
     * Acts on a server-to-server session that closed (R58): every federation of the room that is Federated with a room
     * on the given domain, and for which no probe awaits its answer, probes the link at once. A peer whose server
     * stopped or crashed is then found out without waiting for the probe interval; a session that Openfire closed for
     * being idle is opened again by the probe, which is answered (R67). Nothing is done for a federation in any other
     * phase, or for a domain on which no peer room is. To be invoked while holding the lock of the room.
     *
     * @param domain a domain that the session that closed served, compared with the domain of each peer room's address
     *               (for example a conference service of the other server).
     * @return true when a probe was sent, so that the room needs to be synchronised with the cluster.
     */
    boolean serverSessionClosed(@Nonnull final String domain) {
        return serverSessionClosed( domain, false );
    }

    /**
     * Acts on a server-to-server session that closed, as {@link #serverSessionClosed(String)} does. When the session was
     * the outgoing one, which carries what the room sends, a hold that its detachment began ends (R90); and a probe
     * that was sent while it was detached was held by it and is lost with it, so the room sends a new probe at once
     * in its place, rather than waiting out the probe timeout on the lost one.
     *
     * @param domain a domain that the session that closed served.
     * @param outgoing whether the session was an outgoing session of this server.
     * @return true when a probe was sent, so that the room needs to be synchronised with the cluster.
     */
    boolean serverSessionClosed(@Nonnull final String domain, final boolean outgoing) {
        return serverSessionClosed( domain, outgoing, null );
    }

    /**
     * Acts on a server-to-server session that closed, as {@link #serverSessionClosed(String, boolean)} does. When this
     * server closed that outgoing session because a probe sent over it went unanswered (R91), a probe of this room that
     * awaits its answer and was sent no later than that close went over the closed connection: it is lost, and the room
     * sends a new probe at once in its place.
     *
     * @param domain a domain that the session that closed served.
     * @param outgoing whether the session was an outgoing session of this server.
     * @param closedForStallAt when this server closed the session because a probe went unanswered, or null when it
     *                         closed for any other reason.
     * @return true when a probe was sent, so that the room needs to be synchronised with the cluster.
     */
    boolean serverSessionClosed(@Nonnull final String domain, final boolean outgoing, @Nullable final Instant closedForStallAt) {
        return serverSessionClosed( domain, outgoing, closedForStallAt, closedForStallAt != null );
    }

    /**
     * Acts on a server-to-server session that closed, as {@link #serverSessionClosed(String, boolean, Instant)} does,
     * and on one that ended. When the outgoing session ended, rather than only lost a connection that Stream Management
     * may replace, whatever the room sent over it and that the peer has not confirmed may be lost with it: a Federated
     * federation with anything unconfirmed is interrupted (R55), so that a join repairs it, and one with nothing
     * unconfirmed probes at once, also in place of a probe that awaits its answer, which went over the session that
     * ended.
     *
     * @param domain a domain that the session that closed served.
     * @param outgoing whether the session was an outgoing session of this server.
     * @param closedForStallAt when this server closed the session because a probe went unanswered, or null when it
     *                         closed for any other reason.
     * @param ended whether the session ended; false when only its connection closed.
     * @return true when a probe was sent or a federation was interrupted, so that the room needs to be synchronised
     * with the cluster.
     */
    boolean serverSessionClosed(@Nonnull final String domain, final boolean outgoing, @Nullable final Instant closedForStallAt, final boolean ended) {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                return false;
            }
            final List<FMUCFederation> federations = new ArrayList<>( state.getInbound() );
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound != null ) {
                federations.add( 0, outbound );
            }
            boolean changed = false;
            final Instant now = clock.instant();
            for ( final FMUCFederation federation : federations ) {
                if ( !domain.equalsIgnoreCase( federation.getPeer().getDomain() ) ) {
                    continue;
                }
                final boolean wasHeld = federation.isHeldForResumption();
                final List<FMUCFederation.Action> actions = federation.serverSessionClosed( now, outgoing, closedForStallAt, ended, settingsFor( federation ) );
                if ( !actions.isEmpty() ) {
                    Log.debug( "(room: '{}'): A server-to-server session for '{}' {}. Acting on the link to '{}': {}", room.getJID(), domain, ended ? "ended" : "closed", federation.getPeer(), actions );
                    changed = true;
                }
                // The hold that a detached session began has ended (R90): the deadlines run again.
                changed |= wasHeld && !federation.isHeldForResumption();
                for ( final FMUCFederation.Action action : actions ) {
                    actOnLinkAction( federation, action );
                }
            }
            if ( changed ) {
                afterChange();
            }
            return changed;
        }
    }

    /**
     * Returns whether a ping from the bare address of another room is for FMUC, so that the service hands it to
     * {@link #probeReceived(JID)}: the local room has a federation with that room, in any phase, or that room is its
     * outbound peer or on its permitted list (R54, R60). Any other ping is answered as before FMUC, and the handler is
     * not told of it. Always false while the room may not federate (R1, R81).
     *
     * @param from the address that sent the ping.
     * @return true when the ping is for FMUC.
     */
    boolean isProbeFromPeer(@Nonnull JID from) {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                return false;
            }
            final JID peer = from.asBareJID();
            return federationWith( peer ) != null || peerPolicy.isPermittedOrOutboundPeer( peer );
        }
    }

    /**
     * Informs the handler that a ping addressed to the local room was received from the bare address of another room
     * (R60), one for which {@link #isProbeFromPeer(JID)} is true. A ping from a node with which the room is federated
     * counts as something received from it (R58). A ping from a room to which R48 would answer an FMUC stanza with an
     * end notice (a permitted room or the outbound peer, with neither a federation in the Federated state nor a join in
     * progress or awaiting its retry) is followed by an end notice, so that a node whose peer restarted learns it
     * within one probe interval.
     *
     * @param from the address that sent the ping.
     */
    void probeReceived(@Nonnull JID from) {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                return;
            }
            final JID peer = from.asBareJID();
            final Instant now = clock.instant();
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound != null && outbound.getPeer().equals( peer ) && outbound.getPhase() != FMUCFederation.Phase.NOT_FEDERATED ) {
                if ( outbound.getPhase() == FMUCFederation.Phase.FEDERATED || outbound.getPhase() == FMUCFederation.Phase.WAITING ) {
                    // While Waiting it shows that the link works, so that the room need not probe it before it asks
                    // to join again (R14).
                    outbound.received( now, null );
                    afterChange();
                }
                return;
            }
            final FMUCFederation inbound = state.getInbound( peer );
            if ( inbound != null && inbound.getPhase() == FMUCFederation.Phase.FEDERATED ) {
                inbound.received( now, null );
                inbound.peerActive( now );
                // A node probes only after its presences of R12, so anything it did not announce again by now is gone (R15).
                if ( inbound.isConfirming() ) {
                    synchroniser.removeUnconfirmed( inbound );
                }
                return;
            }
            final JID outboundPeer = room.getOutboundPeer() == null ? null : room.getOutboundPeer().asBareJID();
            if ( peerPolicy.isPermittedOrOutboundPeer( peer ) ) {
                Log.debug( "(room: '{}'): Received a ping from '{}', with which this room is not federated. Sending it an end notice.", room.getJID(), peer );
                sendStrayEndNotice( peer, !peer.equals( outboundPeer ) );
            }
        }
    }

    /**
     * Returns what a room that does not exist answers to an FMUC stanza addressed to it (R78): a join request is
     * refused, and a presence, message or subject change of a federation is answered with an end notice, both from the
     * address of the room. An IQ request is answered with 'item-not-found', as RFC 6120 requires an answer to every IQ
     * request. Anything else (an end notice, a refusal, an error, an IQ answer, a stanza that is not one of the forms of
     * FMUC) is not answered.
     *
     * To be used only while FMUC is switched on for the server.
     *
     * @param stanza the FMUC stanza.
     * @param roomAddress the address of the room that the stanza is addressed to.
     * @param now the current time.
     * @return the answer to send, or null when nothing is to be sent.
     */
    @Nullable
    static Packet answerForMissingRoom( @Nonnull final Packet stanza, @Nonnull final JID roomAddress, @Nonnull final Instant now )
    {
        if ( stanza instanceof IQ && ((IQ) stanza).isRequest() ) {
            final IQ notFound = IQ.createResultIQ( (IQ) stanza );
            notFound.setError( PacketError.Condition.item_not_found );
            return notFound;
        }
        final FMUCStanzas.Parsed parsed = FMUCStanzas.parse( stanza, now );
        if ( parsed.peer() == null ) {
            return null;
        }
        final JID missingRoom = roomAddress.asBareJID();
        if ( parsed.kind() == FMUCStanzas.Kind.JOIN_REQUEST ) {
            return FMUCStanzas.reject( missingRoom, parsed.peer(), "The room " + missingRoom + " does not exist." );
        }
        if ( isTraffic( parsed.kind() ) ) {
            return FMUCStanzas.endNotice( missingRoom, parsed.peer(), true );
        }
        return null;
    }

    /**
     * Sends an end notice to a room with which this room is not federated, in answer to a stanza or a ping from it
     * (R48, R60), at most once in each initial retry interval for each room. A room that has been told needs that long
     * before it joins again, so further notices in that time would tell it nothing; an answer of many stanzas that
     * arrives after the federation was given up is answered once, not once a stanza.
     *
     * @param peer the bare address of the room.
     * @param fromJoinedNode true when the notice is from the side that is joined (it then carries 'left' as well).
     */
    private void sendStrayEndNotice( @Nonnull final JID peer, final boolean fromJoinedNode )
    {
        final Instant now = clock.instant();
        // Each entry holds the end of its own peer's interval, as peers can have intervals of their own.
        local.strayEndNoticeUntil.values().removeIf( until -> !now.isBefore( until ) );
        if ( local.strayEndNoticeUntil.containsKey( peer ) ) {
            Log.trace( "(room: '{}'): Not sending '{}' another end notice so soon after the last.", room.getJID(), peer );
            return;
        }
        // A notice that the sender refuses was not sent: the next stray stanza is answered with one again.
        if ( send( FMUCStanzas.endNotice( room.getJID(), peer, fromJoinedNode ) ) ) {
            local.strayEndNoticeUntil.put( peer, now.plus( settings.forPeer( peer.getDomain() ).retryInitial() ) );
        }
    }

    /**
     * Returns the federation with a room: the outbound federation when the room is the outbound peer and that federation
     * is not Not federated, otherwise the inbound federation with that room.
     *
     * @param peer the bare address of the room.
     * @return the federation, or null when there is none.
     */
    @Nullable
    FMUCFederation federationWith( @Nonnull final JID peer )
    {
        final FMUCFederation outbound = state.getOutbound();
        if ( outbound != null && outbound.getPeer().equals( peer ) && outbound.getPhase() != FMUCFederation.Phase.NOT_FEDERATED ) {
            return outbound;
        }
        return state.getInbound( peer );
    }

    /**
     * Returns the condition of the error that a stanza carries.
     *
     * @param stanza an error stanza.
     * @return the condition, or null when the stanza carries no error or one with a condition that is not known.
     */
    @Nullable
    private static PacketError.Condition conditionOf( @Nonnull final Packet stanza )
    {
        final PacketError error = stanza.getError();
        if ( error == null ) {
            return null;
        }
        try {
            return error.getCondition();
        } catch ( final IllegalArgumentException e ) {
            return null;
        }
    }

    /**
     * Returns whether an error stanza was generated by this server for a stanza that Stream Management gave up on,
     * rather than returned by the peer: its error names this server as the entity that generated it (RFC 6120 section
     * 8.3.2). Such an error comes from the address that the stanza was sent to, as an error of the peer does.
     *
     * @param stanza an error stanza.
     * @return true when this server generated the error.
     */
    private static boolean isGeneratedByThisServer( @Nonnull final Packet stanza )
    {
        final XMPPServer server = XMPPServer.getInstance();
        return server != null && server.getServerInfo() != null
            && RequestingStreamManager.isErrorGeneratedBy( stanza, server.getServerInfo().getXMPPDomain() );
    }

    /**
     * Acts on a stanza that the room sent to a room with which it has a federation, and that this server dropped
     * without knowing whether the peer's server received it and without returning an error for it, as Stream Management
     * does with a presence that the peer's server did not acknowledge. The peer room may have missed it, which nothing
     * but a join repairs: this is a failure of the link (R55, R66). A Federated federation is interrupted; a join
     * request that was dropped has failed, and the room tries again later. In any other phase nothing is done.
     *
     * @param stanza the stanza that was dropped, as the room sent it.
     * @return true when the stanza was addressed to a room with which the local room has a federation.
     */
    boolean stanzaDropped( @Nonnull final Packet stanza )
    {
        synchronized ( state ) {
            if ( !isEnabled() || stanza.getTo() == null ) {
                return false;
            }
            final FMUCFederation federation = federationWith( stanza.getTo().asBareJID() );
            if ( federation == null ) {
                return false;
            }
            final FMUCFederation.Phase phase = federation.getPhase();
            if ( phase != FMUCFederation.Phase.FEDERATED && phase != FMUCFederation.Phase.JOINING ) {
                Log.debug( "(room: '{}'): A stanza to '{}' was dropped unacknowledged while the federation is {}. Nothing changes.", room.getJID(), stanza.getTo(), phase );
                return true;
            }
            linkFailed( federation, FMUCCause.DROPPED_UNACKNOWLEDGED );
            afterChange();
            return true;
        }
    }

    /**
     * Returns the federation in which the local room is the joining node.
     *
     * @return the outbound federation, or null when there is none.
     */
    @Nullable
    FMUCFederation getOutboundFederation() {
        return state.getOutbound();
    }

    /**
     * Writes the room's high-water mark, as at shutdown, when it differs from the one last written (R64).
     */
    void storeHighWaterMark()
    {
        synchronized ( state ) {
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound != null ) {
                storeHighWaterMark( outbound );
            }
        }
    }

    /**
     * Returns the federations in which the local room is the joined node.
     *
     * @return an unmodifiable view of the inbound federations.
     */
    @Nonnull
    Collection<FMUCFederation> getInboundFederations() {
        return state.getInbound();
    }

    /**
     * Returns what the admin console shows of each federation of the room that is under way (R71): the federation with
     * the room that this room joins first, then those with the rooms that joined it, in order of their address. A
     * federation that is Not federated is left out, so an empty list means that the room has no ongoing federation.
     *
     * @return a snapshot of the state of each ongoing federation.
     */
    @Nonnull
    public List<FederationStatus> getFederationStatus()
    {
        synchronized ( state ) {
            final List<FederationStatus> result = new ArrayList<>();
            if ( isStoppedByClustering() ) {
                // R81: the page shows the reason instead (getUnavailableReason).
                return result;
            }
            final Instant now = clock.instant();
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound != null && outbound.getPhase() != FMUCFederation.Phase.NOT_FEDERATED ) {
                result.add( FederationStatus.of( outbound, occupantsThrough( outbound.getPeer() ).size(), now ) );
            }
            state.getInbound().stream()
                .filter( inbound -> inbound.getPhase() != FMUCFederation.Phase.NOT_FEDERATED )
                .sorted( Comparator.comparing( inbound -> inbound.getPeer().toString() ) )
                .forEach( inbound -> result.add( FederationStatus.of( inbound, occupantsThrough( inbound.getPeer() ).size(), now ) ) );
            return result;
        }
    }

    /**
     * Returns why the room does not federate although federation is switched on for the server and the room, for the
     * admin console to show in place of the state of its federations: while clustering is enabled or started on this
     * server, a text that says so (R81).
     *
     * @return the reason, in the language of the server, or null when nothing stops the room federating.
     */
    @Nullable
    public String getUnavailableReason()
    {
        synchronized ( state ) {
            return isStoppedByClustering() ? LocaleUtils.getLocalizedString( "muc.room.federation.unavailable.clustering" ) : null;
        }
    }

    /**
     * Stops federation, which will cause any joined and joining nodes to be disconnected. Invoked when the room is
     * destroyed.
     */
    public void stop()
    {
        synchronized ( state ) {
            // The kicks that local moderators relayed can no longer be confirmed: their requests are answered now.
            local.abandonKicks();
            endAll( FMUCCause.ROOM_DESTROYED );
            forgetHighWaterMark();
            afterChange();
        }
    }

    /**
     * Stops inbound federation, which will cause existing federation with all of the inbound ('joining') nodes, if any
     * are established, to be ended.
     */
    public void stopInbound() {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                return;
            }
            for ( final FMUCFederation inbound : new ArrayList<>( state.getInbound() ) ) {
                endInbound( inbound, FMUCCause.STOPPED_BY_ADMINISTRATOR );
            }
            afterChange();
        }
    }

    /**
     * Stops inbound federation, which will cause existing federation with one specific inbound ('joining') nodes to be
     * ended.
     *
     * @param peer the address of the remote node (must be a bare JID).
     */
    public void stopInbound( @Nonnull JID peer )
    {
        synchronized ( state ) {
            if ( !peer.asBareJID().equals(peer) ) {
                throw new IllegalArgumentException( "Expected argument 'peer' to be a bare JID, but it was not: " + peer );
            }
            if ( !isEnabled() ) {
                return;
            }
            final FMUCFederation inbound = state.getInbound( peer );
            if ( inbound != null ) {
                endInbound( inbound, FMUCCause.STOPPED_BY_ADMINISTRATOR );
            }
            afterChange();
        }
    }

    /**
     * Stops outbound federation, which will cause existing federation with the outbound ('joined') node, if one is
     * established or being established, to be ended. The room joins again after the retry interval while it has
     * occupants (R51, R71).
     */
    public void stopOutbound()
    {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                return;
            }
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound != null && outbound.getPhase() != FMUCFederation.Phase.NOT_FEDERATED ) {
                endOutbound( outbound, FMUCCause.STOPPED_BY_ADMINISTRATOR, true );
            }
            afterChange();
        }
    }

    /**
     * Reads configuration from the room instance that is being serviced by this handler, and applies relevant
     * changes.
     */
    public void applyConfigurationChanges()
    {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                // The kicks that local moderators relayed can no longer be confirmed, also when clustering alone keeps
                // the room from federating (R81) and its state is kept: their requests are answered now.
                local.abandonKicks();
                endAll( switchedOffCause() );
                if ( !isStoppedByClustering() ) {
                    // Federation is switched off: the room keeps no federation state (R1). A room that clustering
                    // keeps from federating (R81) keeps its mark, to ask from when it federates again.
                    forgetHighWaterMark();
                }
                afterChange();
                forgetWhenSwitchedOff();
                local.noPermittedRoomsWarned = false;
                return;
            }
            warnWhenNoRoomMayJoin();

            final JID desired = synchroniser.desiredOutboundPeer();
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound != null && !outbound.getPeer().equals( desired ) ) {
                if ( outbound.getPhase() != FMUCFederation.Phase.NOT_FEDERATED ) {
                    endOutbound( outbound, desired == null ? FMUCCause.OUTBOUND_PEER_CLEARED : FMUCCause.outboundPeerChanged( desired ), false );
                }
                state.setOutbound( null );
                forgetHighWaterMark();
            }

            // A joining room that is taken off the permitted list is no longer federated (R51). Nor is one that this room
            // is now configured to join: a room does not accept a join from its outbound peer (R2, R4), and while it
            // joins that room it would take the peer's traffic as part of the answer to its own join request.
            for ( final FMUCFederation inbound : new ArrayList<>( state.getInbound() ) ) {
                if ( !peerPolicy.isPermitted( inbound.getPeer() ) ) {
                    endInbound( inbound, FMUCCause.NO_LONGER_PERMITTED );
                } else if ( inbound.getPeer().equals( desired ) ) {
                    endInbound( inbound, FMUCCause.BECAME_OUTBOUND_PEER );
                }
            }

            // A change to the room's federation settings causes an immediate attempt (R14), also to a peer that was
            // found not to implement FMUC.
            if ( state.getOutbound() != null ) {
                state.getOutbound().settingsChanged();
            }
            synchroniser.attemptOutbound();
            afterChange();
        }
    }

    /**
     * Sends the current presence of each local occupant to every federated node again, after the room changed whether
     * its occupants' real addresses are shown (the 'whois' setting). A node holds each occupant as it was announced,
     * with or without the real address: without this, a room that became semi-anonymous would leave the addresses on
     * every node until each occupant next changed presence, and a room that stopped being semi-anonymous would not
     * give them (R38). The presences are sent under the new rule, and a node applies the change of disclosure as an
     * update (R18). A node that is still joining is sent the occupants under the new rule when its join completes.
     */
    public void disclosureChanged()
    {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                return;
            }
            try {
                for ( final MUCOccupant occupant : new ArrayList<>( room.getOccupants() ) ) {
                    if ( occupant.isRemoteFmuc() || occupant.getUserAddress() == null ) {
                        continue;
                    }
                    sendToFederatedNodes( occupant.getPresence(), occupant, null );
                }
            } catch ( final RuntimeException e ) {
                Log.warn( "(room: '{}'): An exception occurred while sending the occupants' presences to federated rooms after a change of address disclosure.", room.getJID(), e );
            }
            afterChange();
        }
    }

    /**
     * Propagates a stanza to the FMUC set, if FMUC is active for this room.
     *
     * The stanza is sent to every federated node except the one through which its sender is known. A private message
     * to an occupant known through a node is sent to that node only (R30). A stanza of an occupant known through a node
     * is not sent here: it was passed on when it was accepted (R22). Nothing waits for the other nodes: the returned
     * future is always complete.
     *
     * @param stanza the stanza to be propagated through FMUC.
     * @param sender the occupant data of the sender that is the original author of the stanza.
     * @return A completed future.
     */
    public CompletableFuture<?> propagate( @Nonnull Packet stanza, @Nonnull MUCOccupant sender )
    {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                return CompletableFuture.completedFuture(null);
            }

            // A fault here must not stop the room's own broadcast, which the caller makes after this returns (R8, R13).
            try {
                if ( sender.isRemoteFmuc() ) {
                    // What the room shows of an occupant known through a node (its join, update, rename, leave, message or
                    // subject change) is passed on by this handler when it accepts it from that node (R22), with the author
                    // and identity it came with; the room's broadcast of it is not sent a second time.
                    if ( Log.isTraceEnabled() ) {
                        Log.trace( "(room: '{}'): Not propagating a stanza of an occupant known through another node; it was passed on when it was accepted: {}", room.getJID(), stanza.toXML() );
                    }
                } else if ( stanza instanceof Message && FMUCPrivateMessages.isPrivateMessage( (Message) stanza ) ) {
                    privateMessages.sendPrivateMessage( (Message) stanza, sender );
                } else if ( stanza instanceof Presence ) {
                    final Presence presence = (Presence) stanza;
                    final boolean leave = presence.getType() == Presence.Type.unavailable && !isNicknameChange( presence );
                    if ( presence.isAvailable() ) {
                        synchroniser.considerJoining( sender );
                    }
                    sendToFederatedNodes( presence, sender, null );
                    if ( isNicknameChange( presence ) ) {
                        renameOtherSessions( presence, sender );
                    }
                    if ( leave ) {
                        afterLeave( sender );
                    }
                } else if ( stanza instanceof Message && ((Message) stanza).getType() == Message.Type.groupchat
                    && ((Message) stanza).getBody() == null && stanza.getElement().element( "subject" ) == null ) {
                    // A groupchat message with neither body nor subject (a chat state, a marker) is not one of the forms of
                    // the wire format: a peer of this profile drops it as malformed (R43), so it is not sent at all.
                    if ( Log.isTraceEnabled() ) {
                        Log.trace( "(room: '{}'): Not propagating a groupchat message without body or subject: {}", room.getJID(), stanza.toXML() );
                    }
                } else if ( stanza instanceof Message && ((Message) stanza).getType() == Message.Type.groupchat ) {
                    final Message message = (Message) stanza;
                    String identity = null;
                    if ( message.getBody() != null ) {
                        // A message of a local occupant is given its identity here; one accepted from a node carries the
                        // identity that the handler wrote as the room's own stanza-id when it accepted it (R28).
                        identity = sender.getFmucNode() == null ? messageIdentity.identifyLocalMessage( message, sender ) : FMUCStanzas.ownStanzaId( message, room.getJID() );
                    }
                    sendToFederatedNodes( message, sender, identity );
                } else {
                    if ( Log.isTraceEnabled() ) {
                        Log.trace( "(room: '{}'): Not propagating a stanza that is neither a presence nor a groupchat message: {}", room.getJID(), stanza.toXML() );
                    }
                }
            } catch ( final RuntimeException e ) {
                Log.warn( "(room: '{}'): An exception occurred while passing a stanza on to federated rooms. The room goes on as an ordinary room.", room.getJID(), e );
            }
            afterChange();
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Sends the change of nickname of a local user to the federated nodes for the user's other sessions (R20). The room
     * renames every session that the user has under the old nickname when one of them asks, and shows its own
     * occupants one change, from the nickname. A node knows each session as an occupant of its own, by its full
     * address, so it is sent the two presences of XEP-0045 for each: without them it would keep the other sessions
     * under the old nickname until they left.
     *
     * @param change the unavailable presence with status code 303 that the room broadcasts for the session that asked.
     * @param sender the session that asked for the change.
     */
    private void renameOtherSessions( @Nonnull final Presence change, @Nonnull final MUCOccupant sender )
    {
        final Element changeX = change.getElement().element( MUC_USER );
        final Element changeItem = changeX == null ? null : changeX.element( "item" );
        final String newNickname = changeItem == null ? null : changeItem.attributeValue( "nick" );
        final String oldNickname = change.getFrom() != null && change.getFrom().getResource() != null ? change.getFrom().getResource() : sender.getNickname();
        if ( newNickname == null || newNickname.isBlank() || oldNickname == null ) {
            return;
        }
        for ( final MUCOccupant session : room.getOccupants() ) {
            if ( session == sender || session.getFmucNode() != null || session.getUserAddress() == null || !sameNickname( oldNickname, session.getNickname() ) ) {
                continue;
            }
            final Presence leaving = session.getPresence();
            leaving.setType( Presence.Type.unavailable );
            leaving.setStatus( null );
            leaving.setFrom( new JID( room.getJID().getNode(), room.getJID().getDomain(), oldNickname ) );
            Element x = leaving.getElement().element( MUC_USER );
            if ( x == null ) {
                x = leaving.getElement().addElement( MUC_USER );
            }
            Element item = x.element( "item" );
            if ( item == null ) {
                item = x.addElement( "item" );
            }
            item.addAttribute( "nick", newNickname );
            x.addElement( "status" ).addAttribute( "code", STATUS_NICKNAME_CHANGE );
            sendToFederatedNodes( leaving, session, null );

            final Presence renamed = session.getPresence();
            renamed.setFrom( new JID( room.getJID().getNode(), room.getJID().getDomain(), newNickname ) );
            sendToFederatedNodes( renamed, session, null );
        }
    }

    /**
     * Informs the handler that a user joins the room. When the room is configured to join another room and is not
     * federated with it, the user's presence is sent to that room as a join request (R6, R7). The user is admitted at
     * once, whatever the state of the federation (R8): the returned future is always complete.
     *
     * The join itself is sent to the federated nodes when the room propagates the user's presence.
     *
     * @param occupantData The occupant data in which the user is joining the room.
     * @return A completed future.
     */
    public Future<?> join( @Nonnull MUCOccupant occupantData )
    {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                return CompletableFuture.completedFuture(null);
            }
            // A fault here must not stop the user's join, which does not wait for the federation (R8).
            try {
                synchroniser.considerJoining( occupantData );
            } catch ( final RuntimeException e ) {
                Log.warn( "(room: '{}'): An exception occurred while starting a federation for a joining user. The room goes on as an ordinary room.", room.getJID(), e );
            }
            afterChange();
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Processes a stanza with an 'fmuc' element that another room sent to the local room.
     *
     * @param stanza the stanza.
     */
    public void process( @Nonnull final Packet stanza )
    {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                // R1: an IQ request is answered with 'service-unavailable'; anything else is ignored. The answer is sent at
                // once, not through the queue, so that a room for which FMUC is off never starts the thread that sends FMUC
                // stanzas. That thread exists so that a room never routes to another room of this server while holding its
                // own lock; with FMUC off no room sends FMUC stanzas, so the request does not come from such a room.
                if ( stanza instanceof IQ && ((IQ) stanza).isRequest() ) {
                    try {
                        outbox.send( FMUCStanzas.serviceUnavailable( (IQ) stanza ) );
                    } catch ( final RuntimeException e ) {
                        Log.warn( "(room: '{}'): Could not answer an FMUC IQ request from '{}'.", room.getJID(), stanza.getFrom(), e );
                    }
                }
                return;
            }

            final FMUCStanzas.Parsed parsed = FMUCStanzas.parse( stanza, clock.instant() );
            if ( parsed.kind() == FMUCStanzas.Kind.IQ ) {
                if ( ((IQ) stanza).isRequest() ) {
                    send( FMUCStanzas.serviceUnavailable( (IQ) stanza ) );
                }
                return;
            }
            if ( parsed.kind() == FMUCStanzas.Kind.MALFORMED ) {
                dropped( stanza.getFrom(), stanza, "Dropping a stanza that is not one of the forms of FMUC ({}).", parsed.malformedReason() );
                return;
            }
            if ( parsed.kind() == FMUCStanzas.Kind.ERROR && parsed.peer() != null && ( parsed.error() == null
                || !( LINK_FAILURES.contains( parsed.error() ) || DELIVERY_FAILURES.contains( parsed.error() ) ) ) && relayedKickRefused( stanza ) ) {
                afterChange();
                return;
            }
            if ( parsed.kind() == FMUCStanzas.Kind.ERROR && parsed.peer() != null ) {
                // A server that returns the original payload with a delivery error leaves the 'fmuc' element in place: such
                // an error from a federated peer is a failure as much as one without it (R55).
                final FMUCFederation federation = federationWith( parsed.peer() );
                final PacketError.Condition condition = parsed.error();
                if ( federation != null && condition != null && !LINK_FAILURES.contains( condition ) && DELIVERY_FAILURES.contains( condition )
                    && stanza instanceof Message && parsed.author() != null && privateMessages.returnedForRelayed( federation.getPeer(), (Message) stanza, parsed.author() ) ) {
                    // R31: a private message that the room relayed and that could not be delivered there is given back to
                    // its sender; it says nothing about the link.
                    return;
                }
                if ( federation != null && condition != null && ( LINK_FAILURES.contains( condition ) || DELIVERY_FAILURES.contains( condition ) ) ) {
                    linkFailed( federation, FMUCCause.returnedWithError( stanza.getElement().getName(), condition.toXMPP() ) );
                    afterChange();
                    return;
                }
            }

            final JID peer = parsed.peer();
            final FMUCFederation outbound = state.getOutbound();
            final FMUCFederation inbound = state.getInbound( peer );
            try {
                if ( outbound != null && outbound.getPeer().equals( peer ) && outbound.getPhase() != FMUCFederation.Phase.NOT_FEDERATED ) {
                    processFromOutboundPeer( outbound, stanza, parsed );
                } else if ( inbound != null && inbound.getPhase() == FMUCFederation.Phase.FEDERATED ) {
                    processFromJoiningNode( inbound, stanza, parsed );
                } else if ( inbound != null && inbound.getPhase() == FMUCFederation.Phase.INTERRUPTED && parsed.kind() == FMUCStanzas.Kind.JOIN_REQUEST ) {
                    processJoinRequestFromInterruptedNode( inbound, (Presence) stanza, parsed );
                } else if ( inbound != null && inbound.getPhase() == FMUCFederation.Phase.INTERRUPTED && parsed.kind() == FMUCStanzas.Kind.END_NOTICE ) {
                    // The node ends a federation that a failure interrupted here: its occupants are removed (R52).
                    endNoticeReceived( inbound );
                } else {
                    processFromRoomThatIsNotFederated( stanza, parsed );
                }
            } catch ( final RuntimeException e ) {
                // What another server sends must not end in an ERROR line with a stack trace for each stanza (R43, R72): a
                // stanza that could not be handled is dropped, and the fault is in the log for a developer.
                dropped( stanza.getFrom(), stanza, "Dropping a stanza from '{}' that could not be handled: {}.", peer, e.toString() );
                Log.debug( "(room: '{}'): The fault that stopped a stanza from being handled.", room.getJID(), e );
            }
            afterChange();
        }
    }

    /**
     * Logs a stanza from another room that this room refuses or drops (R72). It is logged in full at DEBUG every time,
     * and at WARN, without the stanza and without a stack trace, at most once a minute for each sending domain
     * ({@link FMUCDropLog}), so that a peer cannot fill the log.
     *
     * @param sender the address that sent the stanza, or null when it is not known.
     * @param stanza the stanza, or null when there is none to show.
     * @param template what happened, as an SLF4J message template without the room.
     * @param args the arguments of the template.
     */
    void dropped( @Nullable final JID sender, @Nullable final Packet stanza, @Nonnull final String template, @Nonnull final Object... args )
    {
        final String domain = sender == null ? "" : sender.getDomain();
        final boolean debug = Log.isDebugEnabled();
        final boolean warn = FMUCDropLog.SHARED.shouldWarn( domain, clock.instant() );
        if ( !debug && !warn ) {
            return;
        }
        // A peer chooses some of what is logged here (addresses, nicknames, reasons): it is kept on one line.
        final String what = CONTROL_CHARACTER.matcher( MessageFormatter.arrayFormat( template, args ).getMessage() ).replaceAll( " " );
        if ( debug ) {
            Log.debug( "(room: '{}'): {}{}", room.getJID(), what, stanza == null ? "" : " " + stanza.toXML() );
        }
        if ( warn ) {
            Log.warn( "(room: '{}'): {} Anything else refused or dropped from '{}' in the next minute is logged at DEBUG only.", room.getJID(), what, domain );
        }
    }


    // ================================================================================================================
    // The joining side
    // ================================================================================================================

    /**
     * Returns the occupants that the local room brings to its federation with a node: every occupant that is not known
     * through that node, in the order of the room's occupant list.
     *
     * @param node the bare address of the node.
     * @return the contributed occupants.
     */
    @Nonnull
    List<MUCOccupant> contributedTo( @Nonnull final JID node )
    {
        return room.getOccupants().stream()
            .filter( occupant -> occupant.getNickname() != null && !node.equals( occupant.getFmucNode() ) )
            .collect( Collectors.toList() );
    }

    /**
     * Returns the occupants that the room knows through a node.
     *
     * @param node the bare address of the node.
     * @return the occupants known through the node.
     */
    @Nonnull
    List<MUCOccupant> occupantsThrough( @Nonnull final JID node )
    {
        return room.getOccupants().stream()
            .filter( occupant -> node.equals( occupant.getFmucNode() ) )
            .collect( Collectors.toList() );
    }

    /**
     * Returns the occupant that the room knows through a node under a real address.
     *
     * @param node the bare address of the node.
     * @param author the real address of the occupant.
     * @return the occupant, or null when the room knows none.
     */
    @Nullable
    MUCOccupant occupantThrough( @Nonnull final JID node, @Nonnull final JID author )
    {
        for ( final MUCOccupant occupant : room.getOccupants() ) {
            if ( node.equals( occupant.getFmucNode() ) && author.equals( occupant.getUserAddress() ) ) {
                return occupant;
            }
        }
        return null;
    }

    /**
     * Processes a stanza from the room that this room joins, while joining it, federated with it, or waiting to retry.
     *
     * @param outbound the federation with the outbound peer.
     * @param stanza the stanza.
     * @param parsed the stanza as parsed.
     */
    private void processFromOutboundPeer( @Nonnull final FMUCFederation outbound, @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        // The timestamp that is handed back as 'since' (R62) advances only with a stanza that is applied: one that is
        // dropped while Waiting, or held in an answer that is then discarded, must be sent again by the next join.
        if ( parsed.kind() == FMUCStanzas.Kind.JOIN_REQUEST ) {
            // A room does not accept a join from the room that it is configured to join (R2, R4), in whatever phase the
            // federation with it is; two rooms configured to join each other are each told so. The request shows that
            // the link carries stanzas, but is no progress of the answer to this room's own join request.
            outbound.receivedOutsideTheAnswer( clock.instant() );
            refuse( parsed.peer(), "This room is configured to join " + parsed.peer() + ", so it does not accept a join from that room." );
            return;
        }
        if ( parsed.kind() == FMUCStanzas.Kind.ERROR && outbound.getPhase() == FMUCFederation.Phase.JOINING ) {
            // While Joining only the join request was sent: an error from the peer room answers it, and ends the
            // attempt as a refusal does (R13). It is no progress of the answer.
            outbound.receivedOutsideTheAnswer( clock.instant() );
            synchroniser.joinAnsweredWithError( outbound, stanza, parsed );
            return;
        }
        outbound.received( clock.instant(), null );
        switch ( outbound.getPhase() ) {
            case JOINING:
                synchroniser.processDuringJoin( outbound, stanza, parsed );
                break;
            case FEDERATED:
                if ( parsed.kind() != FMUCStanzas.Kind.REJECT ) {
                    outbound.received( clock.instant(), timestampToHandBack( parsed ) );
                    processLiveTraffic( outbound, stanza, parsed );
                }
                break;
            case WAITING:
                if ( synchroniser.processWhileWaiting( outbound, stanza, parsed ) ) {
                    break;
                }
                if ( Log.isDebugEnabled() ) {
                    Log.debug( "(room: '{}'): Ignoring a stanza from '{}', which this room awaits to join again: {}", room.getJID(), parsed.peer(), stanza.toXML() );
                }
                break;
            default:
                if ( Log.isDebugEnabled() ) {
                    Log.debug( "(room: '{}'): Ignoring a stanza from '{}', which this room awaits to join again: {}", room.getJID(), parsed.peer(), stanza.toXML() );
                }
                break;
        }
    }

    /**
     * Returns the timestamp of a stanza that a node later hands back as 'since' (R62) on receipt: that of a presence.
     * The timestamp of a message that is not a subject change counts only once the room has delivered or already holds
     * the message (see {@link FMUCFederation#applied(Instant, Instant)}): a later join must ask again for one that the
     * room dropped, and for anything older.
     *
     * @param parsed the stanza as parsed.
     * @return the timestamp, or null.
     */
    @Nullable
    static Instant timestampToHandBack( @Nonnull final FMUCStanzas.Parsed parsed )
    {
        switch ( parsed.kind() ) {
            case PRESENCE_AVAILABLE:
            case PRESENCE_UNAVAILABLE:
            case NICK_CHANGE:
            case JOIN_REQUEST:
                return parsed.stamp();
            default:
                return null;
        }
    }

    /**
     * Acts on the leave of an occupant: when it was the last occupant that the room contributes to its federation
     * with the outbound peer, that federation is over (R50, R51). Its leave has already been sent to a Federated peer;
     * a peer that the room is joining or waiting to join again is sent an end notice. The peer's occupants are
     * removed.
     *
     * @param leaver the occupant that leaves; it is still listed.
     */
    private void afterLeave( @Nonnull final MUCOccupant leaver )
    {
        final FMUCFederation outbound = state.getOutbound();
        if ( outbound == null || outbound.getPhase() == FMUCFederation.Phase.NOT_FEDERATED ) {
            return;
        }
        final JID peer = outbound.getPeer();
        if ( peer.equals( leaver.getFmucNode() ) ) {
            return;
        }
        final boolean othersRemain = contributedTo( peer ).stream().anyMatch( occupant -> occupant != leaver );
        if ( othersRemain ) {
            return;
        }
        // What is not yet sent of a repair is stale, and must not keep the sender from taking the end notice.
        discardRepairs( peer );
        // A Federated peer was sent the leave; one that is not Federated is sent an end notice (R50, R51).
        if ( outbound.getPhase() != FMUCFederation.Phase.FEDERATED ) {
            send( FMUCStanzas.endNotice( room.getJID(), peer, false ) );
        }
        state.pending = null;
        outbound.ended( FMUCCause.LAST_CONTRIBUTED_OCCUPANT_LEFT, false, false, clock.instant(), settingsFor( outbound ) );
        Log.info( "(room: '{}'): The federation with '{}' is over: the last occupant that this room contributes left.", room.getJID(), peer );
        removeOccupantsThrough( peer, null );
    }

    /**
     * Ends the federation with the outbound peer on purpose (R51): a Federated peer is sent an unavailable presence for
     * each contributed occupant and then an end notice, a peer that the room is joining or waiting to join is sent an
     * end notice, and the peer's occupants are removed.
     *
     * @param outbound the federation with the outbound peer.
     * @param cause the reason for ending it.
     * @param retry true when the room is to join again (an administrator's stop).
     */
    void endOutbound( @Nonnull final FMUCFederation outbound, @Nonnull final FMUCCause cause, final boolean retry )
    {
        final JID peer = outbound.getPeer();
        final Instant now = clock.instant();
        final List<MUCOccupant> contributed = contributedTo( peer );
        // What is not yet sent of a repair is stale, and must not keep the sender from taking the leaves and the end
        // notice: a sender that holds as much as it may refuses them, and the peer is then not told of the end.
        discardRepairs( peer );
        if ( outbound.getPhase() == FMUCFederation.Phase.FEDERATED ) {
            for ( final MUCOccupant occupant : contributed ) {
                send( FMUCStanzas.leave( occupant.getOccupantJID(), new JID( peer.getNode(), peer.getDomain(), occupant.getNickname() ), occupant.getUserAddress(), now ) );
            }
        }
        send( FMUCStanzas.endNotice( room.getJID(), peer, false ) );
        state.pending = null;
        outbound.ended( cause, retry && !contributed.isEmpty(), false, now, settingsFor( outbound ) );
        Log.info( "(room: '{}'): Ended the federation with '{}': {}.", room.getJID(), peer, cause );
        removeOccupantsThrough( peer, null );
    }

    // ================================================================================================================
    // The joined side
    // ================================================================================================================

    /**
     * Refuses a join request (R4): one presence from the room's bare address to the joining room's bare address.
     *
     * @param peer the bare address of the joining room.
     * @param reason the reason.
     */
    private void refuse( @Nonnull final JID peer, @Nonnull final String reason )
    {
        dropped( peer, null, "Refusing the join request of '{}': {}", peer, reason );
        send( FMUCStanzas.reject( room.getJID(), peer, reason ) );
    }

    /**
     * Processes a stanza from a room with which this room has no federation in the Federated state.
     *
     * @param stanza the stanza.
     * @param parsed the stanza as parsed.
     */
    private void processFromRoomThatIsNotFederated( @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        if ( parsed.kind() == FMUCStanzas.Kind.JOIN_REQUEST ) {
            final String reason = peerPolicy.refusalReason( parsed.peer() );
            if ( reason != null ) {
                refuse( parsed.peer(), reason );
            } else {
                synchroniser.acceptJoin( (Presence) stanza, parsed );
            }
            return;
        }
        if ( isTraffic( parsed.kind() ) ) {
            // R48: a room that may join this room, or that this room joins, is told that there is no federation, so
            // that it joins again.
            final JID peer = parsed.peer();
            final JID outboundPeer = room.getOutboundPeer() == null ? null : room.getOutboundPeer().asBareJID();
            if ( peerPolicy.isPermittedOrOutboundPeer( peer ) ) {
                if ( Log.isDebugEnabled() ) {
                    Log.debug( "(room: '{}'): Answering a stanza from '{}', with which this room is not federated, with an end notice: {}", room.getJID(), peer, stanza.toXML() );
                }
                sendStrayEndNotice( peer, !peer.equals( outboundPeer ) );
                return;
            }
        }
        dropped( stanza.getFrom(), stanza, "Ignoring a stanza from '{}', with which this room is not federated.", parsed.peer() );
    }

    /**
     * Returns whether a stanza is traffic of a federation (a presence, message or subject change of an occupant), as
     * opposed to a join request, a refusal, an end notice or an error.
     *
     * @param kind the kind of the stanza.
     * @return true for the traffic of a federation.
     */
    static boolean isTraffic( @Nonnull final FMUCStanzas.Kind kind )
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
     * Processes a stanza from a room that has joined this room and is Federated.
     *
     * @param inbound the federation with the joining node.
     * @param stanza the stanza.
     * @param parsed the stanza as parsed.
     */
    private void processFromJoiningNode( @Nonnull final FMUCFederation inbound, @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        inbound.received( clock.instant(), timestampToHandBack( parsed ) );
        if ( parsed.kind() == FMUCStanzas.Kind.JOIN_REQUEST ) {
            if ( !peerPolicy.isPermitted( parsed.peer() ) ) {
                refuse( parsed.peer(), "This room does not permit " + parsed.peer() + " to join it." );
                return;
            }
            synchroniser.processJoinRequestFromFederatedNode( inbound, (Presence) stanza, parsed );
            return;
        }
        // A collision answers one presence of the answer, and a node that applies an answer as it arrives returns it
        // before it has the rest: it does not show that the answer reached the node, as its other traffic does.
        if ( parsed.kind() != FMUCStanzas.Kind.COLLISION ) {
            inbound.peerActive( clock.instant() );
        }
        processLiveTraffic( inbound, stanza, parsed );
    }

    /**
     * Processes a join request from a node whose federation is Interrupted: the node is joining again after the
     * failure, with or without the first-join marker. What the room knows of it is replaced by difference (R15), so
     * that the room's occupants see only real changes; the occupants that it does not announce again are removed by
     * the deadline that counts from the failure.
     *
     * @param inbound the interrupted federation with the joining node.
     * @param request the join request.
     * @param parsed the join request as parsed.
     */
    private void processJoinRequestFromInterruptedNode( @Nonnull final FMUCFederation inbound, @Nonnull final Presence request, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final String reason = peerPolicy.refusalReason( parsed.peer() );
        if ( reason != null ) {
            refuse( parsed.peer(), reason );
            return;
        }
        inbound.received( clock.instant(), parsed.stamp() );
        synchroniser.reset( inbound, request, parsed );
    }

    // ================================================================================================================
    // Live traffic
    // ================================================================================================================

    /**
     * Processes a presence, message or subject change from a node with which the room is Federated, in either role.
     *
     * @param federation the federation with the node.
     * @param stanza the stanza.
     * @param parsed the stanza as parsed.
     */
    void processLiveTraffic( @Nonnull final FMUCFederation federation, @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final JID node = federation.getPeer();
        switch ( parsed.kind() ) {
            case PRESENCE_AVAILABLE:
            case JOIN_REQUEST:
                // An occupant that is announced again after a reset is confirmed (R15).
                federation.confirmed( parsed.author() );
                announce( node, (Presence) stanza, parsed );
                break;
            case PRESENCE_UNAVAILABLE:
                federation.confirmed( parsed.author() );
                occupantLeft( federation, (Presence) stanza, parsed );
                break;
            case NICK_CHANGE:
                federation.confirmed( parsed.author() );
                nicknameChanged( node, (Presence) stanza, parsed );
                break;
            case PRIVATE_MESSAGE:
                // A node sends its private messages only after its presences, as it does its groupchat messages (R15).
                if ( federation.isConfirming() ) {
                    synchroniser.removeUnconfirmed( federation );
                }
                privateMessages.routePrivateMessage( node, (Message) stanza, parsed );
                break;
            case ERROR:
                privateMessages.returnedPrivateMessage( node, stanza, parsed );
                break;
            case COLLISION:
                collisionReceived( federation, stanza, parsed );
                break;
            case MESSAGE:
                // A node sends its messages only after its presences, so anything it did not announce by now is gone (R15).
                if ( federation.isConfirming() ) {
                    synchroniser.removeUnconfirmed( federation );
                }
                final boolean applied;
                if ( parsed.delayed() ) {
                    // History passed on by the node, or messages that it sends back after a join (R36, R63).
                    applied = !messageIdentity.acceptHistory( node, List.of( (Message) stanza ) ).isEmpty();
                } else {
                    applied = deliverMessage( node, (Message) stanza, parsed );
                }
                if ( applied ) {
                    federation.applied( clock.instant(), parsed.stamp() );
                }
                break;
            case SUBJECT:
                if ( federation.isConfirming() ) {
                    synchroniser.removeUnconfirmed( federation );
                }
                applySubjectChange( node, (Message) stanza, parsed );
                break;
            case END_NOTICE:
                endNoticeReceived( federation );
                break;
            default:
                dropped( stanza.getFrom(), stanza, "Ignoring a stanza of kind {} from '{}'.", parsed.kind(), node );
                break;
        }
    }

    /**
     * Handles an available presence that a node announced for one of its occupants: an occupant that the room does not
     * know through that node joins, one that it knows is updated (R18), and one that it knows under another nickname is
     * renamed (R20).
     *
     * @param node the bare address of the node.
     * @param presence the presence.
     * @param parsed the presence as parsed.
     */
    void announce( @Nonnull final JID node, @Nonnull final Presence presence, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final MUCOccupant known = occupantThrough( node, parsed.author() );
        if ( known != null ) {
            if ( !sameNickname( known.getNickname(), parsed.nickname() ) ) {
                if ( !rename( known, parsed.nickname(), forRoom( presence ) ) ) {
                    return;
                }
            }
            applyUpdate( known, presence, parsed );
            return;
        }
        admit( node, presence, parsed );
    }

    /**
     * Handles an unavailable presence with status code 303 from a node (R20): the occupant that the room knows through
     * that node under the nickname it leaves takes the new nickname that the presence names. Anything else of that form
     * is dropped.
     *
     * @param node the bare address of the node.
     * @param presence the presence.
     * @param parsed the presence as parsed.
     */
    private void nicknameChanged( @Nonnull final JID node, @Nonnull final Presence presence, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final MUCOccupant known = occupantThrough( node, parsed.author() );
        if ( known == null || !sameNickname( known.getNickname(), parsed.nickname() ) ) {
            dropped( presence.getFrom(), presence, "Dropping a change of nickname from '{}' for '{}', which the room does not know through that node under '{}'.", node, parsed.author(), parsed.nickname() );
            return;
        }
        final Element x = presence.getElement().element( MUC_USER );
        final Element item = x == null ? null : x.element( "item" );
        final String newNickname = item == null ? null : item.attributeValue( "nick" );
        if ( newNickname == null || newNickname.isBlank() ) {
            dropped( presence.getFrom(), presence, "Dropping a change of nickname from '{}' for '{}' that names no new nickname.", node, parsed.author() );
            return;
        }
        // The occupant keeps its presence under the new nickname, with the address disclosed as this change discloses it.
        final Presence renamed = known.getPresence();
        final Element renamedX = renamed.getElement().element( MUC_USER );
        final Element renamedItem = renamedX == null ? null : renamedX.element( "item" );
        if ( renamedItem != null ) {
            final String jid = item.attributeValue( "jid" );
            if ( jid == null || jid.isBlank() ) {
                final Attribute disclosed = renamedItem.attribute( "jid" );
                if ( disclosed != null ) {
                    renamedItem.remove( disclosed );
                }
            } else {
                renamedItem.addAttribute( "jid", jid );
            }
        }
        rename( known, newNickname.trim(), renamed );
    }

    /**
     * Returns whether an occupant of the room holds its nickname against a user that a node announces, or renames,
     * under that nickname (R24). A nickname is held by one user on one route into the room: a node shares a nickname
     * only among the sessions of one of its own occupants (the same node and the same bare address). An occupant that
     * the room knows locally or through another node holds its nickname against the node whatever its address, so
     * that the node can neither speak as that occupant nor receive the private messages sent to it.
     *
     * @param holder an occupant that has the nickname.
     * @param node the bare address of the node that announces a user under the nickname.
     * @param author the real address of the user that the node announces.
     * @return true when the nickname is not free for that user of that node.
     */
    static boolean holdsNicknameAgainst( @Nonnull final MUCOccupant holder, @Nonnull final JID node, @Nonnull final JID author )
    {
        return !node.equals( holder.getFmucNode() ) || holder.getUserAddress() == null || !author.asBareJID().equals( holder.getUserAddress().asBareJID() );
    }

    /**
     * Renames an occupant known through a node (R20) and passes the change on to every other federated node as the two
     * presences of XEP-0045 (R22). A new nickname that is not a valid nickname, or that an occupant holds against the
     * occupant ({@link #holdsNicknameAgainst}), is not taken: the change is dropped. The other sessions of the same
     * user of the same node do not hold it against the occupant: a node renames a user with several sessions one
     * session at a time, so each session after the first finds the new nickname taken by the sessions before it.
     *
     * @param occupant the occupant, known through a node.
     * @param newNickname the nickname it takes.
     * @param presence the presence it has under the new nickname, without FMUC payload.
     * @return true when the occupant was renamed.
     */
    private boolean rename( @Nonnull final MUCOccupant occupant, @Nonnull final String newNickname, @Nonnull final Presence presence )
    {
        try {
            new JID( room.getJID().getNode(), room.getJID().getDomain(), newNickname );
        } catch ( final IllegalArgumentException e ) {
            dropped( presence.getFrom(), presence, "Dropping a change of nickname of '{}' to a nickname that is not valid.", occupant.getUserAddress() );
            return false;
        }
        for ( final MUCOccupant other : room.getOccupants() ) {
            if ( other != occupant && sameNickname( newNickname, other.getNickname() ) && holdsNicknameAgainst( other, occupant.getFmucNode(), occupant.getUserAddress() ) ) {
                dropped( presence.getFrom(), presence, "Dropping a change of nickname of '{}' to '{}', which another occupant holds.", occupant.getUserAddress(), newNickname );
                return false;
            }
        }
        final JID member = room.getMemberForReservedNickname( newNickname );
        if ( member != null && !member.asBareJID().equals( occupant.getUserAddress().asBareJID() ) ) {
            // Held for that member, as when an occupant of another node joins under it.
            dropped( presence.getFrom(), presence, "Dropping a change of nickname of '{}' to '{}', which is reserved for a member of this room.", occupant.getUserAddress(), newNickname );
            return false;
        }
        // The first presence of XEP-0045 7.6: unavailable under the old nickname, naming the new one, with status 303.
        final Presence leaving = leaveOf( occupant, null );
        final Element x = leaving.getElement().element( MUC_USER );
        x.element( "item" ).addAttribute( "nick", newNickname );
        x.addElement( "status" ).addAttribute( "code", STATUS_NICKNAME_CHANGE );

        room.renameRemoteOccupant( occupant, newNickname, presence );
        if ( occupant.isFmucAddressWithheld() ) {
            // The leave was copied from the presence before the rename; the node withholds the address from now on,
            // and a node that is passed the leave must not be given it (R38).
            final Element item = x.element( "item" );
            if ( item.attribute( "jid" ) != null ) {
                item.remove( item.attribute( "jid" ) );
            }
        }

        sendToFederatedNodes( leaving, occupant, null );
        sendToFederatedNodes( occupant.getPresence(), occupant, null );
        return true;
    }

    /**
     * Builds the presence with which the leave of an occupant is shown and passed on: a copy of its presence,
     * unavailable, without status text, with role 'none' in its 'muc#user' item and, when given, a status code.
     *
     * @param occupant the occupant.
     * @param statusCode a status code to add, or null.
     * @return the leave.
     */
    @Nonnull
    private static Presence leaveOf( @Nonnull final MUCOccupant occupant, @Nullable final Integer statusCode )
    {
        final Presence leave = occupant.getPresence();
        leave.setType( Presence.Type.unavailable );
        leave.setStatus( null );
        leave.setFrom( occupant.getOccupantJID() );
        Element x = leave.getElement().element( MUC_USER );
        if ( x == null ) {
            x = leave.getElement().addElement( MUC_USER );
        }
        Element item = x.element( "item" );
        if ( item == null ) {
            item = x.addElement( "item" );
        }
        item.addAttribute( "role", Role.none.toString() );
        if ( statusCode != null ) {
            x.addElement( "status" ).addAttribute( "code", String.valueOf( statusCode ) );
        }
        return leave;
    }

    /**
     * Removes an occupant known through a node, which the local occupants see as leaving, and passes its leave on to
     * every other federated node (R22), so that a chain of rooms does not keep listing it.
     *
     * @param occupant the occupant, known through a node.
     * @param statusCode a status code to show with the leave, or null.
     */
    void removeRemote( @Nonnull final MUCOccupant occupant, @Nullable final Integer statusCode )
    {
        final Presence leave = leaveOf( occupant, statusCode );
        room.removeRemoteOccupant( occupant, statusCode );
        sendToFederatedNodes( leave, occupant, null );
    }

    /**
     * Admits an occupant that a node announced. An announcement is dropped when its author is a user of a domain this
     * server hosts (R44), when the node has reached its limit of occupants (R79), or when the same full address is
     * already in the room (R45). An occupant whose nickname is held in the room by an occupant that the room knows
     * locally or through another node, or through the same node by a user with another bare address, or is reserved
     * for another member of the room, is not admitted and is returned to the node as a collision (R24).
     *
     * @param node the bare address of the node.
     * @param presence the presence that announced the occupant.
     * @param parsed the presence as parsed.
     */
    private void admit( @Nonnull final JID node, @Nonnull final Presence presence, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final JID author = parsed.author();
        if ( FMUCPeerPolicy.isOfThisServer( author ) ) {
            // R44: a node may not announce a user of a domain this server hosts, so that it can neither speak for that
            // user nor receive the private messages sent to that user's nickname (R30).
            dropped( presence.getFrom(), presence, "Dropping the announcement by '{}' of '{}', a user of a domain that this server hosts.", node, author );
            return;
        }
        if ( occupantsThrough( node ).size() >= MAX_OCCUPANTS_THROUGH_ONE_NODE ) {
            dropped( presence.getFrom(), presence, "Dropping the announcement by '{}' of '{}': the room admits no more than {} occupants through one node.", node, author, MAX_OCCUPANTS_THROUGH_ONE_NODE );
            return;
        }
        for ( final MUCOccupant occupant : room.getOccupants() ) {
            if ( author.equals( occupant.getUserAddress() ) ) {
                // R45: the same full address is already in the room, locally or through another node.
                dropped( presence.getFrom(), presence, "Dropping the announcement by '{}' of '{}', who is already in the room.", node, author );
                return;
            }
        }
        for ( final MUCOccupant occupant : room.getOccupants() ) {
            if ( !sameNickname( parsed.nickname(), occupant.getNickname() ) || occupant.getUserAddress() == null ) {
                continue;
            }
            // A node shares a nickname only with its own occupant's other sessions.
            if ( holdsNicknameAgainst( occupant, node, author ) ) {
                refuseForCollision( node, presence, parsed, node.equals( occupant.getFmucNode() ) ? "another user holds it" : "an occupant that the room knows other than through that node holds it" );
                return;
            }
        }
        final JID member = room.getMemberForReservedNickname( parsed.nickname() );
        if ( member != null && !member.asBareJID().equals( author.asBareJID() ) ) {
            // A nickname reserved for a member of this room is held for that member, as XEP-0045 holds it against a
            // user who joins directly.
            refuseForCollision( node, presence, parsed, "it is reserved for a member of this room" );
            return;
        }
        final MUCOccupant admitted = room.admitRemoteOccupant( node, author, parsed.nickname(), parsed.role(), parsed.affiliation(), forRoom( presence ) );
        if ( admitted != null ) {
            sendToFederatedNodes( admitted.getPresence(), admitted, null );
        }
    }

    /**
     * Returns an announced occupant whose nickname collides to the node that announced it (R24): a presence error with
     * 'conflict', from that nickname in the local room to the node's bare address, keeping the 'fmuc' element that
     * names the refused user. The occupant is not admitted, so what its node sends for it later is refused (R44) until
     * the node announces it under a nickname that is free.
     *
     * @param node the bare address of the node that announced the occupant.
     * @param presence the presence that announced it.
     * @param parsed the presence as parsed.
     * @param why why the nickname is not free, for the log.
     */
    private void refuseForCollision( @Nonnull final JID node, @Nonnull final Presence presence, @Nonnull final FMUCStanzas.Parsed parsed, @Nonnull final String why )
    {
        dropped( presence.getFrom(), presence, "Refusing the announcement by '{}' of '{}' under the nickname '{}': {}.", node, parsed.author(), parsed.nickname(), why );
        final FMUCFederation federation = federationWith( node );
        if ( federation == null ) {
            return;
        }
        final JID refusedNickname = new JID( room.getJID().getNode(), room.getJID().getDomain(), parsed.nickname() );
        sendVia( federation, FMUCStanzas.collision( presence, refusedNickname, node ) );
    }

    /**
     * Handles a collision that a federated node returned (R25, R80): the node refused an occupant that this room
     * announced to it, because a different user holds that nickname there.
     *
     * The collision names the refused user in its 'fmuc' element and the nickname in its sender's address. When that
     * is a local occupant under that nickname whose announcement to that node is still open (see
     * {@link FMUCFederation#isAnnouncementOpen}), the occupant is removed (see {@link #removeForCollision}). When it is
     * an occupant known through a third node, the collision is returned to that node, whose occupant it is. Anything
     * else (an occupant that has left or changed its nickname since, one known through the very node that returned the
     * collision, or a local occupant that the node had the time to refuse when it was announced) is ignored.
     *
     * @param federation the federation with the node that returned the collision.
     * @param stanza the collision.
     * @param parsed the collision as parsed.
     */
    void collisionReceived( @Nonnull final FMUCFederation federation, @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final JID node = federation.getPeer();
        MUCOccupant refused = null;
        for ( final MUCOccupant occupant : room.getOccupants() ) {
            if ( parsed.author().equals( occupant.getUserAddress() ) && sameNickname( parsed.nickname(), occupant.getNickname() ) ) {
                refused = occupant;
                break;
            }
        }
        if ( refused == null ) {
            dropped( stanza.getFrom(), stanza, "Ignoring a collision from '{}' for '{}' under '{}', which is not in the room under that nickname.", node, parsed.author(), parsed.nickname() );
            return;
        }
        final JID through = refused.getFmucNode();
        if ( through != null ) {
            if ( through.equals( node ) ) {
                dropped( stanza.getFrom(), stanza, "Ignoring a collision from '{}' for '{}', an occupant known through that same node.", node, parsed.author() );
                return;
            }
            // In a chain of rooms, the occupant belongs to the node it is known through: that node removes it (R25), and
            // its leave reaches this room and is passed on as any leave is (R22).
            final FMUCFederation owner = federationWith( through );
            if ( owner != null ) {
                Log.debug( "(room: '{}'): Returning a collision from '{}' for '{}' to '{}', through which the occupant is known.", room.getJID(), node, parsed.author(), through );
                sendVia( owner, FMUCStanzas.collision( (Presence) stanza, refused.getOccupantJID(), through ) );
            }
            return;
        }
        if ( !federation.isAnnouncementOpen( refused.getUserAddress(), refused.getNickname(), clock.instant() ) ) {
            // A node refuses an occupant only in answer to its announcement. Any other collision would let a node remove
            // a local occupant at will, as it learns their real addresses from the announcements (R72).
            dropped( stanza.getFrom(), stanza, "Ignoring a collision from '{}' for '{}' under '{}', whose announcement to that node is no longer open.", node, parsed.author(), parsed.nickname() );
            return;
        }
        removeForCollision( federation, refused );
    }

    /**
     * Removes a local occupant whose nickname a federated node refused (R25, R80). The occupant is removed with the
     * 'conflict' error of XEP-0045, and its leave is sent to every other federated node, which had admitted it; the
     * node that refused it never had it.
     *
     * Then, for the federation with the outbound peer: when the refused occupant was the one a join in progress was
     * requested for, a new request is sent at once for another contributed occupant, or, with none left, the room is
     * no longer federated (R80, for a peer that returns a collision in place of an answer). Otherwise, when no
     * contributed occupant is left, the federation is over: if the outbound peer refused the occupant, it is ended with
     * an end notice (R51, R80), since that peer never saw the occupant leave; if another node refused it, the leave
     * that was sent to the outbound peer ends it as any last leave does (R50).
     *
     * @param federation the federation with the node that refused the occupant.
     * @param occupant the local occupant.
     */
    private void removeForCollision( @Nonnull final FMUCFederation federation, @Nonnull final MUCOccupant occupant )
    {
        final JID refuser = federation.getPeer();
        final FMUCFederation outbound = state.getOutbound();
        final boolean refusedByOutboundPeer = outbound == federation;
        final FMUCState.PendingAnswer pending = state.pending;
        final boolean requestDuringJoin = refusedByOutboundPeer && outbound.getPhase() == FMUCFederation.Phase.JOINING
            && pending != null && FMUCSynchroniser.isRequestOccupant( occupant, pending );
        Log.info( "(room: '{}'): '{}' refused the nickname '{}' of '{}', which a different user holds there. The occupant is removed from this room.", room.getJID(), refuser, occupant.getNickname(), occupant.getUserAddress() );

        sendToFederatedNodes( leaveOf( occupant, null ), occupant, null, refuser );
        if ( outbound != null && !refusedByOutboundPeer ) {
            afterLeave( occupant );
        }
        room.removeLocalOccupantForConflict( occupant );

        if ( !refusedByOutboundPeer || outbound.getPhase() == FMUCFederation.Phase.NOT_FEDERATED ) {
            return;
        }
        final JID peer = outbound.getPeer();
        final List<MUCOccupant> remaining = contributedTo( peer );
        if ( requestDuringJoin ) {
            state.pending = null;
            if ( !remaining.isEmpty() ) {
                synchroniser.sendJoinRequest( outbound, remaining.get( 0 ) );
            } else {
                outbound.ended( FMUCCause.JOIN_OCCUPANT_REFUSED_FOR_NICKNAME, false, false, clock.instant(), settingsFor( outbound ) );
                discardRepairs( outbound.getPeer() );
                Log.info( "(room: '{}'): The room no longer federates with '{}': no occupant is left to federate.", room.getJID(), peer );
                removeOccupantsThrough( peer, null );
            }
        } else if ( remaining.isEmpty() ) {
            endOutbound( outbound, FMUCCause.LAST_CONTRIBUTED_OCCUPANT_REFUSED_FOR_NICKNAME, false );
        }
    }

    /**
     * Returns a copy of a presence from another node as the room shows it: without the 'fmuc' element and without the
     * 'muc' element that marks a join request.
     *
     * @param presence the presence as received.
     * @return the presence to show.
     */
    @Nonnull
    private static Presence forRoom( @Nonnull final Presence presence )
    {
        final Presence copy = FMUCStanzas.strip( presence );
        copy.getElement().elements( MUC_JOIN ).forEach( copy.getElement()::remove );
        return copy;
    }

    /**
     * Applies a presence update that a node sent for one of the occupants that the room knows through it (R18). An
     * update that changes nothing (the same payloads, role and affiliation) is neither shown to local occupants nor
     * passed on, so that receiving the same presence twice has the effect of receiving it once.
     *
     * @param occupant the occupant that it updates.
     * @param presence the presence that was received.
     * @param parsed the presence as parsed.
     */
    private void applyUpdate( @Nonnull final MUCOccupant occupant, @Nonnull final Presence presence, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final Presence stripped = forRoom( presence );
        if ( parsed.role() == occupant.getRole() && parsed.affiliation() == occupant.getAffiliation() && samePayloads( occupant.getPresence(), stripped )
            && occupant.isFmucAddressWithheld() == !disclosesRealAddress( stripped ) ) {
            Log.trace( "(room: '{}'): Presence update of '{}' from '{}' changes nothing. Ignoring it.", room.getJID(), occupant.getUserAddress(), parsed.peer() );
            return;
        }
        room.updateRemoteOccupant( occupant, parsed.role(), parsed.affiliation(), stripped );
        sendToFederatedNodes( occupant.getPresence(), occupant, null );
    }

    /**
     * Compares what two presences of one occupant say, ignoring what the room adds itself (the 'muc#user' item and the
     * occupant identifier) and the FMUC and join payloads.
     *
     * @param current the presence that the occupant has.
     * @param received the presence that was received.
     * @return true when both have the same type and the same other child elements, in the same order.
     */
    /**
     * Returns whether a presence from a node discloses the occupant's real address as 'jid' in its 'muc#user' item, as
     * the room reads it when it admits the occupant.
     *
     * @param presence the presence, without FMUC payload.
     * @return true when the item carries a non-blank 'jid' attribute.
     */
    private static boolean disclosesRealAddress( @Nonnull final Presence presence )
    {
        final Element x = presence.getElement().element( MUC_USER );
        final Element item = x == null ? null : x.element( "item" );
        return item != null && item.attributeValue( "jid" ) != null && !item.attributeValue( "jid" ).isBlank();
    }

    private static boolean samePayloads( @Nonnull final Presence current, @Nonnull final Presence received )
    {
        return current.getType() == received.getType() && payloads( current ).equals( payloads( received ) );
    }

    private static List<String> payloads( @Nonnull final Presence presence )
    {
        final List<String> result = new LinkedList<>();
        for ( final Element child : presence.getElement().elements() ) {
            final boolean addedByRoom = MUC_USER.equals( child.getQName() ) || MUC_JOIN.equals( child.getQName() )
                || FMUCStanzas.OCCUPANT_ID.equals( child.getQName() )
                || FMUC.equals( child.getQName() );
            if ( !addedByRoom ) {
                result.add( child.asXML() );
            }
        }
        return result;
    }

    /**
     * Handles an unavailable presence from a node: the occupant that the room knows through it leaves, shown as kicked
     * (status code 307) when the node announced its leave as a kick, which also confirms a kick that a local moderator
     * relayed to the node (R88). A kick of an occupant that the room does not know through that node is handled by
     * {@link #kickAnnounced}; anything else for an occupant that the room does not know is ignored (R18). When the last
     * occupant of a joining node leaves, the joined room ends that federation with an end notice (R50).
     *
     * @param federation the federation with the node.
     * @param presence the presence.
     * @param parsed the presence as parsed.
     */
    private void occupantLeft( @Nonnull final FMUCFederation federation, @Nonnull final Presence presence, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final JID node = federation.getPeer();
        final MUCOccupant occupant = occupantThrough( node, parsed.author() );
        if ( occupant == null ) {
            if ( !kickAnnounced( federation, presence, parsed ) ) {
                Log.trace( "(room: '{}'): Ignoring the leave of '{}', which the room does not know through '{}'.", room.getJID(), parsed.author(), node );
            }
            return;
        }
        final boolean last = occupantsThrough( node ).stream().allMatch( remaining -> remaining == occupant );
        final List<FMUCRoomLocalState.PendingKick> confirmed = new ArrayList<>();
        // A relayed kick names one session, by its real address: that session's leave, reported by its node, confirms it,
        // whatever nickname the session holds now and whoever else holds the nickname it had.
        for ( final FMUCRoomLocalState.PendingKick kick : List.copyOf( local.pendingKicks ) ) {
            if ( kick.node().equals( node ) && kick.user().equals( occupant.getUserAddress() ) ) {
                local.pendingKicks.remove( kick );
                confirmed.add( kick );
            }
        }
        local.passedKicks.removeIf( passed -> passed.node().equals( node ) && passed.user().equals( occupant.getUserAddress() ) );
        removeRemote( occupant, isKick( presence ) ? Integer.valueOf( STATUS_KICKED ) : null );
        // The moderators' requests that wait on a confirmed kick are answered with success after the leave is shown
        // (XEP-0045 section 8.2).
        confirmed.forEach( kick -> kick.answers().forEach( FMUCKickAnswer::carriedOut ) );
        if ( federation.getRole() == FMUCFederation.Role.JOINED && last ) {
            endAfterLastJoiningOccupantLeft( federation );
        }
    }

    /**
     * Returns whether a presence announces a kick: it has status code 307 in its 'muc#user' element.
     *
     * @param presence the presence.
     * @return true for a kick.
     */
    private static boolean isKick( @Nonnull final Presence presence )
    {
        final Element x = presence.getElement().element( MUC_USER );
        return x != null && x.elements( "status" ).stream().anyMatch( status -> STATUS_KICKED.equals( status.attributeValue( "code" ) ) );
    }

    /**
     * Ends the federation with a joining node whose last occupant left, with an end notice (R50).
     *
     * @param federation the federation with the joining node.
     */
    private void endAfterLastJoiningOccupantLeft( @Nonnull final FMUCFederation federation )
    {
        final JID node = federation.getPeer();
        Log.info( "(room: '{}'): The last occupant of '{}' left. The federation with it is over.", room.getJID(), node );
        state.removeInbound( node );
        federation.ended( FMUCCause.LAST_JOINING_OCCUPANT_LEFT, false, false, clock.instant(), settingsFor( federation ) );
        discardRepairs( federation.getPeer() );
        send( FMUCStanzas.endNotice( room.getJID(), node, true ) );
    }

    /**
     * Handles a kick that a node announced for an occupant that the room does not know through that node (XEP-0289
     * section 5.5, R87): an unavailable presence with status code 307, naming the kicked user in its 'fmuc' element and
     * the kicker in the 'actor' of its 'muc#user' item.
     *
     * The kick is acted on only when its actor is an occupant that the room knows through the same node, as a
     * moderator, whose affiliation is not lower than that of the kicked occupant; otherwise it is dropped. A local
     * owner or admin is never removed: the affiliation that the node announced for the actor cannot be checked here, so
     * the user is told, in a message from the room, and stays, whatever the settings. Another local occupant is then
     * removed as kicked, and its kick is passed on to every federated node, unless the settings of the service, of the
     * peer or of the room say not to carry out such kicks: the user is then told, in a message from the room, and
     * stays. A kick that is not carried out for the settings, or for the affiliations, is refused to the node (R88). An
     * occupant known through a third node is that node's to remove: the kick is passed to it.
     *
     * @param federation the federation with the node that announced the kick.
     * @param presence the presence.
     * @param parsed the presence as parsed.
     * @return false when the presence is not a kick of an occupant of the room, so that nothing was done.
     */
    private boolean kickAnnounced( @Nonnull final FMUCFederation federation, @Nonnull final Presence presence, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        if ( !isKick( presence ) ) {
            return false;
        }
        final Element x = presence.getElement().element( MUC_USER );
        MUCOccupant target = null;
        for ( final MUCOccupant occupant : room.getOccupants() ) {
            if ( parsed.author().equals( occupant.getUserAddress() ) && sameNickname( parsed.nickname(), occupant.getNickname() ) ) {
                target = occupant;
                break;
            }
        }
        if ( target == null ) {
            // No occupant has that address and nickname: it left, or changed its nickname while the kick was on its
            // way. A kick that Openfire relayed is refused, so that its moderator is told at once (R88).
            refuseKick( federation, presence );
            return false;
        }
        final JID node = federation.getPeer();
        final Element item = x.element( "item" );
        final MUCOccupant actor = actorThrough( node, item == null ? null : item.element( "actor" ) );
        if ( actor == null || actor.getRole() != Role.moderator ) {
            dropped( presence.getFrom(), presence, "Not carrying out a kick from '{}' of '{}', whose actor is not an occupant known through that room as a moderator.", node, parsed.author() );
            return true;
        }
        final String reason = item.elementTextTrim( "reason" );
        final JID through = target.getFmucNode();
        if ( through != null ) {
            // In a chain of rooms, the occupant belongs to the node it is known through: that node decides (R87), and
            // when it removes the occupant, its leave reaches this room and is passed on as any leave is (R22).
            final FMUCFederation owner = federationWith( through );
            // A refusal by that node, or a node that cannot be reached, is returned to the node that sent the kick, so
            // that its moderator is told at once (R88).
            final String id = owner != null && owner.getPhase() == FMUCFederation.Phase.FEDERATED ? sendKickVia( owner, target, actor.getNickname(), reason ) : null;
            if ( id == null ) {
                Log.debug( "(room: '{}'): Refusing a kick from '{}' of '{}': '{}', through which the occupant is known, cannot be reached.", room.getJID(), node, parsed.author(), through );
                refuseKick( federation, presence );
            } else {
                Log.debug( "(room: '{}'): Passed a kick from '{}' of '{}' to '{}', through which the occupant is known.", room.getJID(), node, parsed.author(), through );
                local.passedKicks.add( new FMUCRoomLocalState.PassedKick( id, through, target.getUserAddress(), node, presence.createCopy(), clock.instant().plus( settingsFor( owner ).linkTimeout() ) ) );
            }
            return true;
        }
        // The affiliation that a node announces for its own occupant cannot be checked here, so it cannot protect a
        // local owner or admin: their kick from another room is never carried out, whatever the settings.
        if ( target.getAffiliation() == Affiliation.owner || target.getAffiliation() == Affiliation.admin ) {
            Log.debug( "(room: '{}'): Not carrying out a kick from '{}' of '{}', who is an {} of this room.", room.getJID(), node, parsed.author(), target.getAffiliation() );
            room.tellOfRemoteKick( target, node, actor.getNickname() );
            refuseKick( federation, presence );
            return true;
        }
        // As for a local kick: a moderator does not kick an occupant with a higher affiliation than its own.
        if ( target.getAffiliation().getValue() < actor.getAffiliation().getValue() ) {
            dropped( presence.getFrom(), presence, "Not carrying out a kick from '{}' of '{}', whose affiliation is higher than that of its actor.", node, parsed.author() );
            refuseKick( federation, presence );
            return true;
        }
        if ( !settings.carriesOutRemoteKicks( room.getJID().getNode(), node.getDomain() ) ) {
            Log.debug( "(room: '{}'): Not carrying out a kick from '{}' of '{}': the room's settings do not carry out kicks from that room.", room.getJID(), node, parsed.author() );
            room.tellOfRemoteKick( target, node, actor.getNickname() );
            refuseKick( federation, presence );
            return true;
        }
        Log.debug( "(room: '{}'): Carrying out a kick from '{}' of '{}' by its moderator '{}'.", room.getJID(), node, parsed.author(), actor.getNickname() );
        sendToFederatedNodes( kickOf( target, actor.getNickname(), reason ), target, null );
        afterLeave( target );
        room.kickLocalOccupant( target, actor.getNickname(), reason );
        return true;
    }

    /**
     * Returns the occupant that the 'actor' element of a kick names, among those that the room knows through a node: by
     * its nickname or, when it gives none, by its real address.
     *
     * @param node the bare address of the node that announced the kick.
     * @param actor the 'actor' element, or null.
     * @return the occupant, or null when the element names none that the room knows through the node.
     */
    @Nullable
    private MUCOccupant actorThrough( @Nonnull final JID node, @Nullable final Element actor )
    {
        if ( actor == null ) {
            return null;
        }
        final String nickname = actor.attributeValue( "nick" );
        if ( nickname != null && !nickname.isEmpty() ) {
            return occupantsThrough( node ).stream().filter( occupant -> sameNickname( nickname, occupant.getNickname() ) ).findFirst().orElse( null );
        }
        final String address = actor.attributeValue( "jid" );
        if ( address == null || address.isEmpty() ) {
            return null;
        }
        final JID user;
        try {
            user = new JID( address );
        } catch ( final IllegalArgumentException e ) {
            return null;
        }
        return occupantsThrough( node ).stream()
            .filter( occupant -> user.equals( occupant.getUserAddress() ) || ( user.getResource() == null && user.equals( occupant.getUserAddress().asBareJID() ) ) )
            .findFirst().orElse( null );
    }

    /**
     * Builds the presence with which the kick of an occupant is shown and passed on: its leave, with status code 307
     * and, when given, the actor's nickname and the reason in its 'muc#user' item.
     *
     * @param occupant the occupant.
     * @param actorNickname the nickname of the moderator, or null.
     * @param reason the reason, or null.
     * @return the kick.
     */
    @Nonnull
    private static Presence kickOf( @Nonnull final MUCOccupant occupant, @Nullable final String actorNickname, @Nullable final String reason )
    {
        final Presence kick = leaveOf( occupant, Integer.valueOf( STATUS_KICKED ) );
        final Element item = kick.getElement().element( MUC_USER ).element( "item" );
        item.elements( "actor" ).forEach( item::remove );
        item.elements( "reason" ).forEach( item::remove );
        if ( reason != null && !reason.isEmpty() ) {
            item.addElement( "reason" ).setText( reason );
        }
        if ( actorNickname != null && !actorNickname.isEmpty() ) {
            item.addElement( "actor" ).addAttribute( "nick", actorNickname );
        }
        return kick;
    }

    /**
     * Sends the kick of an occupant known through a node to that node, which decides whether its user leaves it. The
     * kick is sent with an 'id' of its own, by which a refusal is matched to it.
     *
     * @param federation the federation with the node through which the occupant is known.
     * @param occupant the occupant.
     * @param actorNickname the nickname of the moderator, or null.
     * @param reason the reason, or null.
     * @return the 'id' of the kick that was sent, or null when the sender refused it, so that it was not sent.
     */
    @Nullable
    private String sendKickVia( @Nonnull final FMUCFederation federation, @Nonnull final MUCOccupant occupant, @Nullable final String actorNickname, @Nullable final String reason )
    {
        final JID node = federation.getPeer();
        final Presence kick = withoutWithheldAddress( FMUCStanzas.enrich( kickOf( occupant, actorNickname, reason ), occupant.getUserAddress(), clock.instant(), null ) );
        final String id = KICK_ID_PREFIX + UUID.randomUUID();
        kick.setID( id );
        kick.setFrom( occupant.getOccupantJID() );
        // A presence goes to the occupant's nickname in the joined room, and to the bare address of a joining room.
        kick.setTo( federation == state.getOutbound() ? new JID( node.getNode(), node.getDomain(), occupant.getNickname() ) : node );
        return sendVia( federation, kick ) ? id : null;
    }

    /**
     * Returns whether a kick of an occupant can be relayed now: it is known through a node with which the room is
     * federated.
     *
     * @param occupant the occupant.
     * @return true when the kick can be sent.
     */
    boolean canRelayKick( @Nonnull final MUCOccupant occupant )
    {
        synchronized ( state ) {
            final JID node = occupant.getFmucNode();
            final FMUCFederation federation = node == null ? null : federationWith( node );
            return federation != null && federation.getPhase() == FMUCFederation.Phase.FEDERATED;
        }
    }

    /**
     * Sends a local moderator's kick of an occupant known through a node to that node (R88), which decides, by its own
     * settings, whether its user leaves it. The occupant is not removed here: it leaves when the node reports it gone,
     * as for any leave (R18), so that the two rooms never disagree; the federation with a joining node ends only
     * through that leave (R50). The moderator is told, in a message from the room, when the node refuses the kick, or
     * when it does not report the occupant gone within the link timeout.
     *
     * The answer to the moderator's request, when given, waits on the kick (XEP-0045 section 8.2): it is sent with
     * success once the occupant has left, and with 'not-allowed' when the node refuses the kick, when the link timeout
     * passes first, or when the kick can no longer be confirmed.
     *
     * @param occupant the occupant.
     * @param moderator the local occupant who kicked it.
     * @param reason the reason that the moderator gave, or null.
     * @param answer the answer to the moderator's request, or null.
     * @return false when the occupant is local, the room is not federated with the node through which it is known, or
     * the sender refused the kick, so that nothing was relayed.
     */
    boolean kickRemoteOccupant( @Nonnull final MUCOccupant occupant, @Nonnull final MUCOccupant moderator, @Nullable final String reason, @Nullable final FMUCKickAnswer answer )
    {
        if ( !canRelayKick( occupant ) ) {
            return false;
        }
        synchronized ( state ) {
            final JID node = occupant.getFmucNode();
            final FMUCFederation federation = node == null ? null : federationWith( node );
            if ( federation == null || federation.getPhase() != FMUCFederation.Phase.FEDERATED ) {
                return false;
            }
            // One kick waits for each kicked session, whatever the number of moderators who kick it, so that one kick is
            // relayed and each request is answered by its outcome. The node removes the session that a kick names, so each
            // session of an occupant is kicked on its own.
            FMUCRoomLocalState.PendingKick pending = local.pendingKicks.stream()
                .filter( kick -> kick.node().equals( node ) && kick.user().equals( occupant.getUserAddress() ) )
                .findFirst().orElse( null );
            if ( pending == null ) {
                final String id = sendKickVia( federation, occupant, moderator.getNickname(), reason );
                if ( id == null ) {
                    Log.debug( "(room: '{}'): Not relaying the kick of '{}' to '{}': the sender refused it.", room.getJID(), occupant.getUserAddress(), node );
                    return false;
                }
                final Instant deadline = clock.instant().plus( settingsFor( federation ).linkTimeout() );
                pending = new FMUCRoomLocalState.PendingKick( id, node, occupant.getUserAddress(), occupant.getNickname(), moderator.getUserAddress(), deadline, new ArrayList<>() );
                local.pendingKicks.add( pending );
            }
            // A request waits once on the kick of each session that it kicks.
            if ( answer != null && !pending.answers().contains( answer ) ) {
                answer.await();
                pending.answers().add( answer );
            }
            Log.debug( "(room: '{}'): Relayed the kick of '{}' by '{}' to '{}'. The occupant stays until '{}' reports it gone.", room.getJID(), occupant.getUserAddress(), moderator.getNickname(), node, node );
            afterChange();
            return true;
        }
    }

    /**
     * Tells the moderators whose relayed kicks were neither confirmed nor refused within the link timeout that the
     * kick was not carried out (R88), and answers their requests with 'not-allowed'. A kick whose occupant is no longer
     * known through its node, although the node did not report its leave, is forgotten, and the requests that wait on
     * it are answered with 'not-allowed': the occupant was removed with its link, and the kick was never confirmed.
     * Kicks passed on to a third node are forgotten at their deadline.
     *
     * @param now the current time.
     */
    private void expireRelayedKicks( @Nonnull final Instant now )
    {
        local.passedKicks.removeIf( passed -> !now.isBefore( passed.deadline() ) );
        for ( final FMUCRoomLocalState.PendingKick kick : List.copyOf( local.pendingKicks ) ) {
            // Only the node's report of the session's leave confirms a kick (occupantLeft). A session that is gone
            // without that report was removed with its link: the kick was not confirmed.
            if ( occupantsThrough( kick.node() ).stream().noneMatch( occupant -> occupant.getUserAddress().equals( kick.user() ) ) ) {
                local.pendingKicks.remove( kick );
                Log.debug( "(room: '{}'): '{}' was removed without '{}' reporting the kick that was relayed to it.", room.getJID(), kick.user(), kick.node() );
                kick.answers().forEach( FMUCKickAnswer::notCarriedOut );
            } else if ( !now.isBefore( kick.deadline() ) ) {
                local.pendingKicks.remove( kick );
                Log.debug( "(room: '{}'): '{}' did not report '{}' gone within the link timeout of the kick that was relayed to it. The occupant stays.", room.getJID(), kick.node(), kick.user() );
                tellModeratorOfKickNotCarriedOutOnce( kick, false );
                kick.answers().forEach( FMUCKickAnswer::notCarriedOut );
            }
        }
    }

    /**
     * Acts on an error that refuses a kick that a local moderator relayed (R88): an error presence from the node that
     * the kick was sent to, with the kick's 'id'. The moderator is told at once, its request is answered with
     * 'not-allowed', and the occupant stays.
     *
     * @param stanza the error stanza.
     * @return true when the error refuses a relayed kick that was not yet confirmed or refused.
     */
    private boolean relayedKickRefused( @Nonnull final Packet stanza )
    {
        if ( !( stanza instanceof Presence ) || stanza.getID() == null || !stanza.getID().startsWith( KICK_ID_PREFIX ) || stanza.getFrom() == null ) {
            return false;
        }
        final JID node = stanza.getFrom().asBareJID();
        for ( final FMUCRoomLocalState.PendingKick kick : local.pendingKicks ) {
            if ( kick.id().equals( stanza.getID() ) && kick.node().equals( node ) ) {
                local.pendingKicks.remove( kick );
                Log.debug( "(room: '{}'): '{}' refused the kick of '{}' that was relayed to it. The occupant stays.", room.getJID(), node, kick.user() );
                tellModeratorOfKickNotCarriedOutOnce( kick, true );
                kick.answers().forEach( FMUCKickAnswer::notCarriedOut );
                return true;
            }
        }
        for ( final FMUCRoomLocalState.PassedKick passed : local.passedKicks ) {
            if ( passed.id().equals( stanza.getID() ) && passed.node().equals( node ) ) {
                local.passedKicks.remove( passed );
                Log.debug( "(room: '{}'): '{}' refused the kick of '{}' that '{}' sent. The refusal is returned to it.", room.getJID(), node, passed.user(), passed.origin() );
                final FMUCFederation origin = federationWith( passed.origin() );
                if ( origin != null ) {
                    refuseKick( origin, passed.kick() );
                }
                return true;
            }
        }
        return false;
    }

    /**
     * Tells the moderator of a relayed kick that is no longer pending that the kick was not carried out (R88), unless
     * the kick of another session of the same occupant still waits, so that the moderator is told once for the occupant.
     *
     * @param kick the relayed kick, no longer pending.
     * @param refused true when the node refused it; false when it did not report the occupant gone in time.
     */
    private void tellModeratorOfKickNotCarriedOutOnce( @Nonnull final FMUCRoomLocalState.PendingKick kick, final boolean refused )
    {
        if ( local.pendingKicks.stream().noneMatch( other -> other.node().equals( kick.node() ) && sameNickname( other.nickname(), kick.nickname() ) ) ) {
            tellModeratorOfKickNotCarriedOut( kick, refused );
        }
    }

    /**
     * Tells the moderator of a relayed kick, when still in the room, that the kick was not carried out (R88).
     *
     * @param kick the relayed kick.
     * @param refused true when the node refused it; false when it did not report the occupant gone in time.
     */
    private void tellModeratorOfKickNotCarriedOut( @Nonnull final FMUCRoomLocalState.PendingKick kick, final boolean refused )
    {
        room.getOccupants().stream()
            .filter( occupant -> occupant.getFmucNode() == null && kick.moderator().equals( occupant.getUserAddress() ) )
            .findFirst()
            .ifPresent( moderator -> room.tellOfKickNotCarriedOut( moderator, kick.nickname(), kick.node(), refused ) );
    }

    /**
     * Refuses a kick that a node announced and that the room does not carry out (R87), so that a node that relayed it
     * for one of its moderators can tell that moderator at once (R88): an error presence 'not-allowed' with the kick's
     * 'id', from the address that the kick was sent to. Only a kick whose 'id' has the prefix of a kick that Openfire
     * relays is answered, so that a node that does not expect such a refusal is never sent one.
     *
     * @param federation the federation with the node that announced the kick.
     * @param kick the kick.
     */
    private void refuseKick( @Nonnull final FMUCFederation federation, @Nonnull final Presence kick )
    {
        if ( kick.getID() == null || !kick.getID().startsWith( KICK_ID_PREFIX ) || kick.getFrom() == null || kick.getTo() == null ) {
            return;
        }
        final Presence refusal = new Presence( Presence.Type.error );
        refusal.setID( kick.getID() );
        refusal.setFrom( kick.getTo() );
        refusal.setTo( kick.getFrom() );
        refusal.setError( PacketError.Condition.not_allowed );
        sendVia( federation, refusal );
    }

    /**
     * Delivers a groupchat message that a node sent for one of the occupants that the room knows through it.
     *
     * @param node the bare address of the node.
     * @param message the message.
     * @param parsed the message as parsed.
     * @return whether the room delivered the message or already held it.
     */
    private boolean deliverMessage( @Nonnull final JID node, @Nonnull final Message message, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final MUCOccupant author = occupantThrough( node, parsed.author() );
        if ( author == null ) {
            dropped( message.getFrom(), message, "Dropping a message from '{}' for '{}', which the room does not know through that node.", node, parsed.author() );
            return false;
        }
        // R29: in a moderated room, only a remote occupant whose node announced it as a participant or a moderator has
        // voice. The announced role counts for this and for the subject (R32), and for nothing else (R39).
        if ( room.isModerated() && author.getRole() != Role.participant && author.getRole() != Role.moderator ) {
            dropped( message.getFrom(), message, "Dropping a message from '{}' by '{}', whose announced role '{}' has no voice in this moderated room.", node, author.getUserAddress(), author.getRole() );
            return false;
        }
        // The message as this room shows it: from its author's address here, whatever nickname the node put on it, so
        // that the second key of R28 is built from the author's nickname as this room knows it and a node can collide
        // only with its own occupants' messages.
        final Message stripped = withOccupantId( FMUCStanzas.strip( message ), author );
        stripped.setFrom( author.getOccupantJID() );
        stripped.setTo( room.getJID() );
        // A room delivers a given message once (R28): a message that it already holds is dropped, also when it comes
        // back in another way than it first arrived.
        final String identity = parsed.originId();
        final FMUCMessageIdentity.Keys keys = new FMUCMessageIdentity.Keys( identity, stripped );
        if ( messageIdentity.remembered( keys ) != null ) {
            if ( Log.isTraceEnabled() ) {
                Log.trace( "(room: '{}'): Dropping a message from '{}' that the room already holds: {}", room.getJID(), node, message.toXML() );
            }
            return true;
        }
        // The identity is kept with the history and the conversation log as the room's own stanza-id. A message without
        // one is given none: a node never invents an identity for a message that it did not first accept.
        FMUCStanzas.setOwnStanzaId( stripped, room.getJID(), identity );
        messageIdentity.remember( keys, node, author.getUserAddress(), clock.instant() );
        final Message toPassOn = stripped.createCopy();
        room.deliverFederatedMessage( stripped, author );
        // Passed on to every other federated node with its author and identity unchanged (R22).
        sendToFederatedNodes( toPassOn, author, identity );
        return true;
    }

    /**
     * Replaces the occupant identifiers (XEP-0421) of a stanza that a node sent with the one this room gave the occupant
     * it is from, or removes them when there is none to give. A node could otherwise stamp a stanza with the identifier
     * of another occupant, which clients use to attribute corrections, retractions and reactions (R44); and an honest
     * node's identifier is that of its own room, not this one's.
     *
     * @param stanza a copy of the stanza, which is changed.
     * @param author the occupant of this room that the stanza is from, or null.
     * @param <S> the type of stanza.
     * @return the same stanza.
     */
    @Nonnull
    static <S extends Packet> S withOccupantId( @Nonnull final S stanza, @Nullable final MUCOccupant author )
    {
        stanza.getElement().elements( FMUCStanzas.OCCUPANT_ID ).forEach( stanza.getElement()::remove );
        if ( author != null && author.getOccupantId() != null ) {
            stanza.getElement().addElement( FMUCStanzas.OCCUPANT_ID ).addAttribute( "id", author.getOccupantId() );
        }
        return stanza;
    }

    /**
     * Applies a subject change that a node sent for one of the occupants known through it (R32). The change is stored
     * as the room's subject, shown, passed on and announced to plugins when the room's own rule on who may change the
     * subject is satisfied by the role that the node announced for its author; otherwise it is dropped.
     *
     * A change is applied only when it is later than the subject that the room holds (R33), and is stored with the
     * time at which it was made.
     *
     * @param node the bare address of the node.
     * @param message the subject change.
     * @param parsed the subject change as parsed.
     */
    private void applySubjectChange( @Nonnull final JID node, @Nonnull final Message message, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        if ( parsed.nickname() == null ) {
            applyRoomSubjectChange( node, message, parsed );
            return;
        }
        final MUCOccupant author = parsed.author() == null || parsed.nickname() == null ? null : occupantThrough( node, parsed.author() );
        if ( author == null ) {
            dropped( message.getFrom(), message, "Ignoring a subject change from '{}' for an author that the room does not know through that node.", node );
            return;
        }
        final Role role = author.getRole();
        final boolean permitted = role == Role.moderator || ( room.canOccupantsChangeSubject() && role == Role.participant );
        if ( !permitted ) {
            dropped( message.getFrom(), message, "Refusing a subject change from '{}' by '{}', whose announced role '{}' may not change the subject of this room.", node, author.getUserAddress(), role );
            return;
        }
        // R33 and R49: a change is ordered by the time it was made, as its node states it; one without a timestamp is
        // given the time of receipt, and one dated more than a minute ahead of the local clock is refused.
        final Instant now = clock.instant();
        final Instant madeAt = parsed.stamp() == null ? now : parsed.stamp();
        if ( FMUCPeerPolicy.isTooFarAhead( madeAt, now ) ) {
            dropped( message.getFrom(), message, "Refusing a subject change from '{}' dated {}, which is more than {} ahead of this server's clock. The clocks of the two servers differ.", node, madeAt, MAX_CLOCK_AHEAD );
            return;
        }
        if ( !isLaterThanTheSubjectHeld( madeAt, message.getSubject() ) ) {
            Log.trace( "(room: '{}'): Not applying a subject change from '{}' made at {}: the subject held is as late or later.", room.getJID(), node, madeAt );
            return;
        }
        final Message stripped = withOccupantId( FMUCStanzas.strip( message ), author );
        stripped.setFrom( author.getOccupantJID() );
        stripped.setTo( room.getJID() );
        final Message toPassOn = stripped.createCopy();
        room.applyFederatedSubject( stripped, madeAt );
        // Passed on to every other federated node with its author and the time it was made unchanged (R22, R33): the
        // room now holds that time with the subject, which is the time a subject change is sent with.
        sendToFederatedNodes( toPassOn, author, null );
    }

    /**
     * Applies a subject change that a node sent from its room's bare address (R34): the subject that the node adopted
     * from another node when it joined it, which no occupant set. It is ordered by the time it was made as any live
     * change is (R33, R49), stored and shown from the room's own address, and passed on to every other federated node.
     *
     * @param node the bare address of the node.
     * @param message the subject change.
     * @param parsed the subject change as parsed.
     */
    private void applyRoomSubjectChange( @Nonnull final JID node, @Nonnull final Message message, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final Instant now = clock.instant();
        final Instant madeAt = parsed.stamp() == null ? now : parsed.stamp();
        if ( FMUCPeerPolicy.isTooFarAhead( madeAt, now ) ) {
            dropped( message.getFrom(), message, "Refusing a subject change of the room '{}' dated {}, which is more than {} ahead of this server's clock. The clocks of the two servers differ.", node, madeAt, MAX_CLOCK_AHEAD );
            return;
        }
        if ( !isLaterThanTheSubjectHeld( madeAt, message.getSubject() ) ) {
            Log.trace( "(room: '{}'): Not applying a subject change of the room '{}' made at {}: the subject held is as late or later.", room.getJID(), node, madeAt );
            return;
        }
        // Only the text is taken, as from the answer to a join request: nothing else that the node put on the stanza.
        final Message adopted = new Message();
        adopted.setType( Message.Type.groupchat );
        adopted.setSubject( textOf( message ) );
        adopted.setFrom( node );
        adopted.setTo( room.getJID() );
        room.applyFederatedSubject( adopted, madeAt );
        passOnRoomSubject( adopted.getSubject(), madeAt, node );
    }

    /**
     * Sends a subject that no occupant set (one that the room adopted from another node, R34) to every federated node
     * but one, from the room's bare address and with the time at which it was set (R33). It carries no delay, so that a
     * node that is joining this room takes it as a live change, not as the end of the answer to its join request
     * (R10).
     *
     * @param text the subject.
     * @param setAt the time at which the subject was set.
     * @param exceptNode the bare address of the node that the subject came from, which is not sent it.
     */
    void passOnRoomSubject( @Nullable final String text, @Nonnull final Instant setAt, @Nonnull final JID exceptNode )
    {
        final List<FMUCFederation> federations = new ArrayList<>( state.getInbound() );
        if ( state.getOutbound() != null ) {
            federations.add( state.getOutbound() );
        }
        for ( final FMUCFederation federation : federations ) {
            if ( federation.getPhase() != FMUCFederation.Phase.FEDERATED || federation.getPeer().equals( exceptNode ) ) {
                continue;
            }
            final Message subject = new Message();
            subject.setType( Message.Type.groupchat );
            subject.setSubject( text == null ? "" : text );
            final Message enriched = FMUCStanzas.enrich( subject, room.getJID(), setAt, null );
            enriched.setFrom( room.getJID() );
            enriched.setTo( federation.getPeer() );
            sendVia( federation, enriched );
        }
    }

    /**
     * Decides whether a live subject change replaces the subject that the room holds (R33): when it was made later, or,
     * for equal times, when its text is greater in code-point order. A subject received twice is therefore applied
     * once, and two nodes whose occupants change the subject at the same moment end with the same subject.
     *
     * @param madeAt the time the change was made.
     * @param text the text of the change.
     * @return true when the change is to be applied.
     */
    private boolean isLaterThanTheSubjectHeld( @Nonnull final Instant madeAt, @Nullable final String text )
    {
        final Instant heldAt = room.getSubjectTime();
        if ( heldAt == null ) {
            return true;
        }
        final int byTime = madeAt.compareTo( heldAt );
        if ( byTime != 0 ) {
            return byTime > 0;
        }
        final Message held = room.getSubjectStanza();
        final String heldText = held == null || held.getSubject() == null ? "" : held.getSubject();
        return compareCodePoints( text == null ? "" : text, heldText ) > 0;
    }

    /**
     * Returns the text of a subject message, an empty subject (or none) being the empty text.
     *
     * @param subject a message that carries a subject.
     * @return the text of the subject.
     */
    @Nonnull
    static String textOf( @Nonnull final Message subject )
    {
        return subject.getSubject() == null ? "" : subject.getSubject();
    }

    /**
     * Compares two texts in code-point order (which differs from the order of {@link String#compareTo(String)} for
     * characters outside the Basic Multilingual Plane).
     *
     * @param one a text.
     * @param other another text.
     * @return a negative number, zero or a positive number as the first text is smaller than, equal to or greater than
     * the second.
     */
    static int compareCodePoints( @Nonnull final String one, @Nonnull final String other )
    {
        int i = 0;
        int j = 0;
        while ( i < one.length() && j < other.length() ) {
            final int a = one.codePointAt( i );
            final int b = other.codePointAt( j );
            if ( a != b ) {
                return Integer.compare( a, b );
            }
            i += Character.charCount( a );
            j += Character.charCount( b );
        }
        return Integer.compare( one.length() - i, other.length() - j );
    }

    // ================================================================================================================
    // Sending
    // ================================================================================================================

    /**
     * Sends a stanza of an occupant to every federated node except the one through which the occupant is known (R22).
     * A groupchat message goes to the peer room's bare address in both directions (R26); a presence goes to the
     * occupant's nickname in a joined room and to a joining room's bare address. Stanzas of the room itself are not
     * sent.
     *
     * @param stanza the stanza, as the room broadcasts it.
     * @param sender the occupant that the stanza is from or about.
     * @param identityOrNull the identity of a message (R28), or null.
     */
    private void sendToFederatedNodes( @Nonnull final Packet stanza, @Nonnull final MUCOccupant sender, @Nullable final String identityOrNull )
    {
        sendToFederatedNodes( stanza, sender, identityOrNull, null );
    }

    /**
     * Sends a stanza of an occupant to every federated node except the one through which the occupant is known and,
     * when given, one more node.
     *
     * @param stanza the stanza, as the room broadcasts it.
     * @param sender the occupant that the stanza is from or about.
     * @param identityOrNull the identity of a message (R28), or null.
     * @param exceptNode the bare address of a node that is not sent the stanza, or null.
     * @see #sendToFederatedNodes(Packet, MUCOccupant, String)
     */
    private void sendToFederatedNodes( @Nonnull final Packet stanza, @Nonnull final MUCOccupant sender, @Nullable final String identityOrNull, @Nullable final JID exceptNode )
    {
        final JID from = stanza.getFrom() != null && room.getJID().equals( stanza.getFrom().asBareJID() ) && stanza.getFrom().getResource() != null
            ? stanza.getFrom() : sender.getOccupantJID();
        if ( from == null || from.getResource() == null || sender.getUserAddress() == null ) {
            return;
        }
        final Instant now = stampFor( stanza );

        final FMUCFederation outbound = state.getOutbound();
        if ( outbound != null && outbound.getPhase() == FMUCFederation.Phase.FEDERATED && !outbound.getPeer().equals( sender.getFmucNode() ) && !outbound.getPeer().equals( exceptNode ) ) {
            final Packet enriched = live( withoutWithheldAddress( FMUCStanzas.enrich( stanza, sender.getUserAddress(), now, identityOrNull ) ) );
            enriched.setFrom( from );
            // A groupchat message goes to the room's bare address in both directions, as the XEP's example shows (R26);
            // a presence goes to the occupant's nickname in the joined room.
            enriched.setTo( stanza instanceof Message ? outbound.getPeer() : new JID( outbound.getPeer().getNode(), outbound.getPeer().getDomain(), from.getResource() ) );
            sendVia( outbound, enriched );
        }
        for ( final FMUCFederation inbound : state.getInbound() ) {
            if ( inbound.getPhase() == FMUCFederation.Phase.FEDERATED && !inbound.getPeer().equals( sender.getFmucNode() ) && !inbound.getPeer().equals( exceptNode ) ) {
                final Packet enriched = live( withoutWithheldAddress( FMUCStanzas.enrich( stanza, sender.getUserAddress(), now, identityOrNull ) ) );
                enriched.setFrom( from );
                enriched.setTo( inbound.getPeer() );
                sendVia( inbound, enriched );
            }
        }
    }

    /**
     * Removes from a message that is sent live to another node every delayed-delivery element that it carries, as a
     * client may have put one on it. A delay on a stanza between nodes is FMUC's own: it marks history and the subject
     * that ends the answer to a join request (R10). Any other stanza is returned as it is.
     *
     * @param stanza a copy of the stanza, which is changed.
     * @return the same stanza.
     */
    @Nonnull
    private static Packet live( @Nonnull final Packet stanza )
    {
        if ( stanza instanceof Message ) {
            FMUCStanzas.withoutDelay( (Message) stanza );
        }
        return stanza;
    }

    /**
     * Removes the real address from the 'muc#user' item of a presence that is sent to another node, when the room is
     * semi-anonymous: a room that withholds its occupants' addresses from its own users must not have another node show
     * them (the wire format, R38, and XEP-0289 section 5.1: "the XEP-0045 rules apply for whether to include the jid").
     * The 'fmuc' element names the real address all the same, as the XEP requires. Any other stanza is returned as it
     * is.
     *
     * @param stanza a stanza to be sent to another node, which is changed.
     * @param <S> the type of stanza.
     * @return the same stanza.
     */
    @Nonnull
    <S extends Packet> S withoutWithheldAddress( @Nonnull final S stanza )
    {
        if ( stanza instanceof Presence && room.isSemiAnonymous() ) {
            for ( final Element x : stanza.getElement().elements( MUC_USER ) ) {
                for ( final Element item : x.elements( "item" ) ) {
                    if ( item.attribute( "jid" ) != null ) {
                        item.remove( item.attribute( "jid" ) );
                    }
                }
            }
        }
        return stanza;
    }

    /**
     * Returns the timestamp that a stanza of an occupant carries when it is sent or passed on to another node. A
     * presence or message carries the time at which this room accepted it, which is now, also when it is passed on
     * (R22, R62). A subject change carries the time at which the subject was set, which the room stored with it and
     * which is kept unchanged when the change is passed on (R33).
     *
     * @param stanza the stanza, as the room broadcasts it.
     * @return the timestamp to send.
     */
    @Nonnull
    private Instant stampFor( @Nonnull final Packet stanza )
    {
        final Instant now = clock.instant();
        if ( stanza instanceof Message && ((Message) stanza).getBody() == null && stanza.getElement().element( "subject" ) != null ) {
            final Instant setAt = room.getSubjectTime();
            return setAt == null ? now : setAt;
        }
        return now;
    }

    /**
     * Sends a live stanza to the peer of a federation, when the federation lets it be sent.
     *
     * @param federation the federation.
     * @param stanza the stanza.
     * @return true when the stanza was handed to the sender, which accepted it.
     */
    boolean sendVia( @Nonnull final FMUCFederation federation, @Nonnull final Packet stanza )
    {
        return sendVia( federation, stanza, FMUCPeerTransmit.Traffic.LIVE );
    }

    /**
     * Sends a stanza to the peer of a federation, when the federation lets it be sent.
     *
     * @param federation the federation.
     * @param stanza the stanza.
     * @param traffic whether the stanza is live traffic or part of a repair, which is paced.
     * @return true when the stanza was handed to the sender, which accepted it.
     */
    boolean sendVia( @Nonnull final FMUCFederation federation, @Nonnull final Packet stanza, @Nonnull final FMUCPeerTransmit.Traffic traffic )
    {
        boolean sent = false;
        for ( final FMUCFederation.Action action : federation.stanzaToSend( clock.instant() ) ) {
            if ( action instanceof FMUCFederation.Send ) {
                noteAnnouncement( federation, stanza, traffic );
                sent |= send( stanza, traffic );
            }
        }
        return sent;
    }

    /**
     * Records, for a presence of a local occupant that is sent to the peer of a federation, what the peer may refuse
     * with a collision (R25). An available presence announces the occupant under its nickname: the peer may refuse it
     * within the join timeout when it is sent live, and within the link timeout when it is part of a repair, which is
     * paced and may wait behind other repairs. An update under a nickname that was already announced opens nothing. An
     * unavailable presence (a leave, or the first presence of a change of nickname) ends the announcement.
     *
     * @param federation the federation.
     * @param stanza the stanza that is sent.
     * @param traffic whether the stanza is live traffic or part of a repair.
     */
    private void noteAnnouncement( @Nonnull final FMUCFederation federation, @Nonnull final Packet stanza, @Nonnull final FMUCPeerTransmit.Traffic traffic )
    {
        if ( !( stanza instanceof Presence ) || stanza.getFrom() == null || stanza.getFrom().getResource() == null ) {
            return;
        }
        final Presence presence = (Presence) stanza;
        if ( presence.getType() != null && presence.getType() != Presence.Type.unavailable ) {
            return;
        }
        final Element fmuc = presence.getElement().element( FMUC );
        final String from = fmuc == null ? null : fmuc.attributeValue( "from" );
        if ( from == null ) {
            return;
        }
        final JID author;
        try {
            author = new JID( from );
        } catch ( final IllegalArgumentException e ) {
            return;
        }
        if ( presence.getType() == Presence.Type.unavailable ) {
            federation.announcedLeaving( author );
            return;
        }
        if ( room.getOccupants().stream().noneMatch( occupant -> occupant.getFmucNode() == null && author.equals( occupant.getUserAddress() ) ) ) {
            return;
        }
        final FMUCSettings s = settingsFor( federation );
        announced( federation, author, stanza.getFrom().getResource(), traffic.isRepair() ? s.linkTimeout() : s.joinTimeout(), false );
    }

    /**
     * Records that a local occupant was announced to the peer of a federation under a nickname, which the peer may
     * refuse with a collision for the given time (R25).
     *
     * @param federation the federation.
     * @param occupant the real address of the local occupant.
     * @param nickname the nickname.
     * @param open how long a collision for it is honoured.
     * @param reopen true to extend that time when the occupant was already announced under that nickname.
     */
    void announced( @Nonnull final FMUCFederation federation, @Nonnull final JID occupant, @Nonnull final String nickname, @Nonnull final Duration open, final boolean reopen )
    {
        federation.announced( occupant, nickname, clock.instant().plus( open ), reopen );
    }

    /**
     * Sends a live stanza to another node.
     *
     * @param stanza the stanza.
     * @return false when the sender refused the stanza.
     * @see #send(Packet, FMUCPeerTransmit.Traffic)
     */
    boolean send( @Nonnull final Packet stanza )
    {
        return send( stanza, FMUCPeerTransmit.Traffic.LIVE );
    }

    /**
     * Sends a stanza to another node: hands it to the sender of the room's service, which writes what the rooms send
     * to each peer server in the order of each room, live traffic ahead of unsent repairs. Nothing is sent by the
     * thread that holds the room's lock, so that two federated rooms cannot wait for each other's locks, and no caller
     * has to remember to send what was queued.
     *
     * A stanza that the sender refuses, because too many stanzas wait for the peer server, is dropped. The sender logs
     * that, and its backlog view shows it. The peer room then misses a stanza, which nothing but a join repairs: when
     * the room has a federation with the room that the stanza is addressed to, this is a failure of its link (R55).
     *
     * @param stanza the stanza.
     * @param traffic whether the stanza is live traffic or part of a repair, which is paced.
     * @return false when the sender refused the stanza.
     */
    boolean send( @Nonnull final Packet stanza, @Nonnull final FMUCPeerTransmit.Traffic traffic )
    {
        if ( transmitter.submit( FMUCStanzas.withoutListedExtensions( stanza, strippedPresenceExtensions.get() ), traffic ) ) {
            return true;
        }
        Log.debug( "(room: '{}'): A stanza to '{}' was dropped: too many stanzas wait to be sent to that server.", room.getJID(), stanza.getTo() );
        final FMUCFederation federation = stanza.getTo() == null ? null : federationWith( stanza.getTo().asBareJID() );
        if ( federation != null ) {
            linkFailed( federation, FMUCCause.SEND_QUEUE_FULL );
        }
        return false;
    }

    /**
     * Drops what is not yet sent of the answer to an earlier join request of a peer, because the room is about to
     * answer a new request of that peer.
     *
     * @param peer the bare address of the peer room.
     */
    void supersedeAnswer( @Nonnull final JID peer )
    {
        transmitter.supersedeAnswer( room.getJID(), peer );
    }

    /**
     * Discards what is not yet sent of the repairs for a peer (the answer to its join request, the catch-up after a
     * join): the federation with it was interrupted or ended, or the room is about to ask it to join. Live stanzas
     * that wait behind them, such as an end notice, are kept in their order, and are sent without waiting any longer.
     *
     * @param peer the bare address of the peer room.
     */
    void discardRepairs( @Nonnull final JID peer )
    {
        transmitter.discardRepairs( room.getJID(), peer );
    }

    // ================================================================================================================
    // Ending
    // ================================================================================================================

    /**
     * Ends the federation with a joining node on purpose (R51): it is sent an end notice, its occupants are removed and
     * the federation is forgotten.
     *
     * @param inbound the federation with the joining node.
     * @param cause the reason for ending it.
     */
    private void endInbound( @Nonnull final FMUCFederation inbound, @Nonnull final FMUCCause cause )
    {
        final JID peer = inbound.getPeer();
        // What is not yet sent of the answer is stale, and must not keep the sender from taking the end notice.
        discardRepairs( peer );
        send( FMUCStanzas.endNotice( room.getJID(), peer, true ) );
        state.removeInbound( peer );
        inbound.ended( cause, false, false, clock.instant(), settingsFor( inbound ) );
        Log.info( "(room: '{}'): Ended the federation with '{}': {}.", room.getJID(), peer, cause );
        removeOccupantsThrough( peer, null );
    }

    /**
     * Acts on an end notice from a node with which the room is Federated (R52). Nothing is sent in reply (R53).
     *
     * A joined room removes the occupants it knows through the joining node and forgets the federation. A joining room
     * that still has a contributed occupant stops sending to the peer, keeps the peer's occupants listed until a join
     * completes, a refusal arrives or the link timeout passes (R57), and joins again after the retry interval, so that
     * a joined room that has only lost its state is rejoined without a visible change; one that has none regards the
     * federation as over and removes the peer's occupants.
     *
     * @param federation the federation with the node that sent the notice.
     */
    private void endNoticeReceived( @Nonnull final FMUCFederation federation )
    {
        final JID peer = federation.getPeer();
        final Instant now = clock.instant();
        if ( federation.getRole() == FMUCFederation.Role.JOINED ) {
            state.removeInbound( peer );
            federation.ended( FMUCCause.ENDED_BY_JOINING_ROOM, false, false, now, settingsFor( federation ) );
            discardRepairs( federation.getPeer() );
            Log.info( "(room: '{}'): The room '{}' ended its federation with this room.", room.getJID(), peer );
            removeOccupantsThrough( peer, null );
            return;
        }
        final boolean retry = !contributedTo( peer ).isEmpty();
        federation.ended( FMUCCause.ENDED_BY_JOINED_ROOM, retry, retry, now, settingsFor( federation ) );
        discardRepairs( federation.getPeer() );
        if ( retry ) {
            Log.info( "(room: '{}'): The room '{}' ended the federation with this room. Its occupants stay listed, and the room joins it again later.", room.getJID(), peer );
        } else {
            Log.info( "(room: '{}'): The room '{}' ended the federation with this room.", room.getJID(), peer );
            removeOccupantsThrough( peer, null );
        }
    }

    /**
     * Ends every federation of the room (R51), without a retry: when federation is switched off for the room or the
     * server, or the room is destroyed. The federations are ended before their occupants are removed, so that the
     * removals are not passed on to the nodes that are told the federation is over.
     *
     * @param cause the reason for ending them.
     */
    private void endAll( @Nonnull final FMUCCause cause )
    {
        final Instant now = clock.instant();
        final Set<JID> peers = new HashSet<>();
        for ( final FMUCFederation inbound : new ArrayList<>( state.getInbound() ) ) {
            // What is not yet sent of a repair is stale, and must not keep the sender from taking the end notice.
            discardRepairs( inbound.getPeer() );
            if ( inbound.getPhase() != FMUCFederation.Phase.NOT_FEDERATED ) {
                send( FMUCStanzas.endNotice( room.getJID(), inbound.getPeer(), true ) );
                Log.info( "(room: '{}'): Ended the federation with '{}': {}.", room.getJID(), inbound.getPeer(), cause );
            }
            inbound.ended( cause, false, false, now, settingsFor( inbound ) );
            state.removeInbound( inbound.getPeer() );
            peers.add( inbound.getPeer() );
        }
        final FMUCFederation outbound = state.getOutbound();
        if ( outbound != null ) {
            final JID peer = outbound.getPeer();
            final FMUCFederation.Phase phase = outbound.getPhase();
            discardRepairs( peer );
            if ( phase == FMUCFederation.Phase.FEDERATED ) {
                for ( final MUCOccupant occupant : contributedTo( peer ) ) {
                    send( FMUCStanzas.leave( occupant.getOccupantJID(), new JID( peer.getNode(), peer.getDomain(), occupant.getNickname() ), occupant.getUserAddress(), now ) );
                }
            }
            if ( phase != FMUCFederation.Phase.NOT_FEDERATED ) {
                send( FMUCStanzas.endNotice( room.getJID(), peer, false ) );
                Log.info( "(room: '{}'): Ended the federation with '{}': {}.", room.getJID(), peer, cause );
            }
            outbound.ended( cause, false, false, now, settingsFor( outbound ) );
            state.setOutbound( null );
            peers.add( peer );
        }
        state.pending = null;
        for ( final JID peer : peers ) {
            removeOccupantsThrough( peer, null );
        }
    }

    /**
     * Removes every occupant that the room knows through a node, which the local occupants see as leaving. A removal
     * that fails is logged and the others go on: the deadline that caused the removal has been spent, and nothing would
     * remove the rest later.
     *
     * @param node the bare address of the node.
     * @param statusCode a status code to show with each leave, or null.
     */
    void removeOccupantsThrough( @Nonnull final JID node, @Nullable final Integer statusCode )
    {
        for ( final MUCOccupant occupant : occupantsThrough( node ) ) {
            try {
                removeRemote( occupant, statusCode );
            } catch ( final RuntimeException e ) {
                Log.warn( "(room: '{}'): Could not remove occupant '{}', known through '{}'.", room.getJID(), occupant.getNickname(), node, e );
            }
        }
        // A kick relayed to the node for a removed occupant can no longer be confirmed: its requests are answered now.
        expireRelayedKicks( clock.instant() );
    }

    // ================================================================================================================
    // Helpers
    // ================================================================================================================

    /**
     * Returns whether FMUC is switched on for the server and for the room.
     *
     * @return true when the room may federate.
     */
    private boolean isEnabled()
    {
        if ( !room.isFederationEnabled() || !FMUCServiceCoordinator.FMUC_ENABLED.getValue() ) {
            local.clusteringWarned = false;
            return false;
        }
        if ( room.isClusteringConfiguredOrStarted() ) {
            // R81: FMUC keeps its state on one server, so it stays off while clustering is enabled or started.
            if ( !local.clusteringWarned ) {
                local.clusteringWarned = true;
                Log.warn( "(room: '{}'): Federation is switched on for this room, but stays off while clustering is enabled on this server: federated group chat (FMUC) does not support clustering.", room.getJID() );
            }
            return false;
        }
        local.clusteringWarned = false;
        return true;
    }

    /**
     * Logs a warning, once each time the room starts with federation on, when its list of permitted rooms is unset or
     * empty: such a room permits no room to join it (R3), which differs from earlier versions, where an unset list
     * permitted every room. The room can still join the room that it is configured to join; one that has no room to
     * join either cannot federate at all, and the warning says so (R89).
     */
    private void warnWhenNoRoomMayJoin()
    {
        final Set<JID> permitted = room.getPermittedNodes();
        if ( permitted != null && !permitted.isEmpty() ) {
            local.noPermittedRoomsWarned = false;
        } else if ( !local.noPermittedRoomsWarned ) {
            local.noPermittedRoomsWarned = true;
            if ( room.getOutboundPeer() == null ) {
                Log.warn( "(room: '{}'): Federation is switched on for this room, but it has no room to join and its list of permitted rooms is unset or empty, so it permits no room to join it: it cannot federate. Set the room to join, or add the rooms that may join, in the room's federation settings.", room.getJID() );
            } else {
                Log.warn( "(room: '{}'): Federation is switched on for this room, but its list of permitted rooms is unset or empty, so it permits no room to join it. Add the rooms that may join, in the room's federation settings.", room.getJID() );
            }
        }
    }

    /**
     * Has the coordinator forget the room's state when FMUC is switched off for the server or for the room, once its
     * federations are ended, so that a room that does not federate keeps no state (R1). A room that clustering alone
     * keeps from federating (R81) keeps its state, which is then empty, so that the warning about it is logged once.
     */
    private void forgetWhenSwitchedOff()
    {
        if ( !room.isFederationEnabled() || !FMUCServiceCoordinator.FMUC_ENABLED.getValue() ) {
            forget.run();
        }
    }

    /**
     * Returns the reason to give for ending the federations of the room because it may no longer federate.
     *
     * @return the reason: clustering (R81), or federation switched off.
     */
    @Nonnull
    private FMUCCause switchedOffCause()
    {
        return isStoppedByClustering() ? FMUCCause.CLUSTERING : FMUCCause.SWITCHED_OFF;
    }

    /**
     * Returns whether federation is switched on for the server and the room, and kept off only because clustering is
     * enabled or started on this server (R81).
     *
     * @return true when clustering alone stops the room federating.
     */
    private boolean isStoppedByClustering()
    {
        return room.isFederationEnabled() && FMUCServiceCoordinator.FMUC_ENABLED.getValue() && room.isClusteringConfiguredOrStarted();
    }

    /**
     * Compares two nicknames as the room does: without regard to case (XEP-0045, and MUCRoom when it checks whether a
     * nickname is in use).
     *
     * @param one a nickname, or null.
     * @param other another nickname, or null.
     * @return true when both are given and equal, ignoring case.
     */
    static boolean sameNickname( @Nullable final String one, @Nullable final String other )
    {
        return one != null && one.equalsIgnoreCase( other );
    }

    /**
     * Returns whether a presence announces a new nickname (status code 303).
     *
     * @param presence the presence.
     * @return true when the presence carries status code 303.
     */
    private static boolean isNicknameChange( @Nonnull final Presence presence )
    {
        final Element x = presence.getElement().element( MUC_USER );
        if ( x == null ) {
            return false;
        }
        for ( final Element status : x.elements( "status" ) ) {
            if ( STATUS_NICKNAME_CHANGE.equals( status.attributeValue( "code" ) ) ) {
                return true;
            }
        }
        return false;
    }

    /**
     * Brings up to date what depends on the state of the room's federations, after an event has changed it: the
     * room's registration with the ticker, and the stored high-water mark.
     */
    private void afterChange()
    {
        updateTicker();
        storeHighWaterMarkOnChangeOfPhase();
    }

    /**
     * Writes the room's high-water mark when the federation with the outbound peer has changed phase since the mark was
     * last considered (R64), so that it is written no more often than the phase changes, and never for each stanza.
     */
    private void storeHighWaterMarkOnChangeOfPhase()
    {
        final FMUCFederation outbound = state.getOutbound();
        final FMUCFederation.Phase phase = outbound == null ? null : outbound.getPhase();
        if ( phase == local.highWaterMarkPhase ) {
            return;
        }
        local.highWaterMarkPhase = phase;
        if ( outbound != null ) {
            storeHighWaterMark( outbound );
        }
    }

    /**
     * Writes the high-water mark of a federation with the outbound peer, when the room has its history back after a
     * restart and the mark differs from the one last written.
     *
     * @param outbound the federation with the outbound peer.
     */
    private void storeHighWaterMark( @Nonnull final FMUCFederation outbound )
    {
        final Instant mark = outbound.getLatestStamp();
        if ( mark == null || mark.equals( local.storedHighWaterMark ) || !room.keepsHistoryAcrossRestart() ) {
            return;
        }
        // A mark that the store failed to write stays eligible for the next write, such as the one at shutdown.
        if ( marks.save( room.getJID(), new FMUCHighWaterMarkStore.Stored( outbound.getPeer(), mark ) ) ) {
            local.storedHighWaterMark = mark;
        }
    }

    /**
     * Removes the room's stored high-water mark: the room no longer joins the peer it was received from, or no longer
     * federates (R1).
     */
    void forgetHighWaterMark()
    {
        marks.delete( room.getJID() );
        local.storedHighWaterMark = null;
        local.highWaterMarkPhase = null;
    }

    /**
     * Takes up the high-water mark stored for the room before a restart (R64), in a federation with the outbound peer
     * that was just created, when the room has its history back and the mark was received from that peer. The room
     * then asks for the history since that mark, as it would have without the restart (R62).
     *
     * @param outbound the federation with the outbound peer, just created.
     */
    void restoreHighWaterMark( @Nonnull final FMUCFederation outbound )
    {
        if ( !room.keepsHistoryAcrossRestart() ) {
            return;
        }
        final FMUCHighWaterMarkStore.Stored stored = marks.load( room.getJID() );
        if ( stored == null || !stored.peer().equals( outbound.getPeer() ) ) {
            return;
        }
        outbound.restoreLatestStamp( stored.mark() );
        local.storedHighWaterMark = stored.mark();
    }

    /**
     * Registers the room with the ticker of its service while any of its federations has a deadline, with the domains
     * of the rooms that it has a federation with, and deregisters it when none has.
     */
    private void updateTicker()
    {
        final FMUCTicker t = ticker.get();
        if ( t == null ) {
            return;
        }
        if ( hasDeadlines() ) {
            t.register( room.getJID(), peerDomains() );
        } else {
            t.deregister( room.getJID() );
        }
    }

    /**
     * Returns the domains of the addresses of the rooms that the room has a federation with, in any phase.
     *
     * @return the domains, possibly none.
     */
    @Nonnull
    private Set<String> peerDomains()
    {
        synchronized ( state ) {
            final Set<String> domains = new HashSet<>();
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound != null ) {
                domains.add( outbound.getPeer().getDomain() );
            }
            for ( final FMUCFederation inbound : state.getInbound() ) {
                domains.add( inbound.getPeer().getDomain() );
            }
            return domains;
        }
    }

    // ================================================================================================================
    // Used by the synchroniser, and by an administrator stopping a join
    // ================================================================================================================

    Set<JID> addressesThrough( @Nonnull final JID node )
    {
        return occupantsThrough( node ).stream().map( MUCOccupant::getUserAddress ).collect( Collectors.toSet() );
    }

    /**
     * Ends a join that is in progress with the room that this room joins, as an administrator's stop does: the peer is
     * sent an end notice and the room tries again after the retry interval. Nothing in the server calls it; the tests
     * use it to have the handler queue an end notice.
     */
    void abortOutboundJoinProgress()
    {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                return;
            }
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound != null && outbound.getPhase() == FMUCFederation.Phase.JOINING ) {
                endOutbound( outbound, FMUCCause.STOPPED_BY_ADMINISTRATOR, true );
            }
            afterChange();
        }
    }
}
