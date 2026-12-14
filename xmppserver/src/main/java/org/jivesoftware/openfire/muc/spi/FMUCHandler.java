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

import org.dom4j.Element;
import org.dom4j.QName;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.HistoryRequest;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MUCRoomFMUCAdapter;
import org.jivesoftware.openfire.muc.Role;
import org.jivesoftware.openfire.streammanagement.RequestingStreamManager;
import org.jivesoftware.util.LocaleUtils;
import org.jivesoftware.util.SystemProperty;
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
import java.io.Serializable;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Federates a chat room with rooms on other servers, as XEP-0289 (Federated MUC for Constrained Environments)
 * describes and the FMUC profile of Openfire (doc/plans/2026-11-28-fmuc-federated-muc-rework.md) specifies.
 *
 * A handler is built for a room for each call, over the room and the state that the coordinator of the room's service
 * ({@link FMUCServiceCoordinator}) keeps for it by room address; it is the only class that the room, the MUC service
 * and the admin console call for FMUC. It classifies each stanza that another node sends, applies the rules of the
 * profile, and drives the state of the room's federations: the one with the room that this room joins (its outbound
 * peer) and those with the rooms that join it. That state is held in {@link FMUCState}; deadlines are kept by each
 * {@link FMUCFederation} and acted on when the ticker of the room's service ({@link FMUCTicker}, owned by its
 * coordinator) calls {@link #tick(Instant)}.
 *
 * Every method that changes state is to be invoked while holding the lock of the room.
 */
public class FMUCHandler
{
    private static final Logger Log = LoggerFactory.getLogger( FMUCHandler.class );

    public static final SystemProperty<Boolean> FMUC_ENABLED = SystemProperty.Builder.ofType(Boolean.class)
        .setKey("xmpp.muc.room.fmuc.enabled")
        .setDynamic(true)
        .setDefaultValue(false)
        .addListener( isEnabled -> XMPPServer.getInstance().getMultiUserChatManager().getMultiUserChatServices().forEach(
            service -> {
                final FMUCServiceCoordinator coordinator = FMUCServiceCoordinator.of( service );
                if ( coordinator != null ) {
                    coordinator.fmucSwitched();
                }
            }
        ))
        .build();

    /**
     * How long a joining room waits for a complete answer to a join request.
     */
    static final SystemProperty<Duration> JOIN_TIMEOUT = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.join.timeout")
        .setDynamic(true)
        .setDefaultValue(Duration.ofSeconds(30))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * The interval after which a joining room first tries again to join.
     */
    static final SystemProperty<Duration> RETRY_INITIAL = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.retry.initial")
        .setDynamic(true)
        .setDefaultValue(Duration.ofSeconds(5))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * The longest interval between two attempts to join.
     */
    static final SystemProperty<Duration> RETRY_MAX = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.retry.max")
        .setDynamic(true)
        .setDefaultValue(Duration.ofMinutes(1))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * How long after sending a stanza to a federated room the link is probed.
     */
    static final SystemProperty<Duration> CONFIRM_DELAY = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.link.confirm-delay")
        .setDynamic(true)
        .setDefaultValue(Duration.ofSeconds(5))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * How long nothing may be received from a federated room before the link is probed.
     */
    static final SystemProperty<Duration> PROBE_INTERVAL = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.link.probe-interval")
        .setDynamic(true)
        .setDefaultValue(Duration.ofMinutes(5))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * How long a probe may go unanswered before the link is regarded as failed.
     */
    static final SystemProperty<Duration> PROBE_TIMEOUT = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.link.probe-timeout")
        .setDynamic(true)
        .setDefaultValue(Duration.ofSeconds(30))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * How long the occupants of a federated room stay listed after a failure or an end notice.
     */
    static final SystemProperty<Duration> LINK_TIMEOUT = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.link.timeout")
        .setDynamic(true)
        .setDefaultValue(Duration.ofSeconds(10))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * Qualified name of the element that denotes FMUC functionality, as specified by XEP-0289.
     */
    public static final QName FMUC = FMUCStanzas.FMUC;

    /**
     * The element of a presence that marks it as a request to join a room (XEP-0045).
     */
    private static final QName MUC_JOIN = QName.get( "x", "http://jabber.org/protocol/muc" );

    /**
     * The element of a presence that carries an occupant's role, affiliation and status codes (XEP-0045).
     */
    private static final QName MUC_USER = QName.get( "x", "http://jabber.org/protocol/muc#user" );

    /**
     * The element that carries an occupant's identifier in a room (XEP-0421).
     */
    private static final QName OCCUPANT_ID = QName.get( "occupant-id", "urn:xmpp:occupant-id:0" );

    /**
     * The status code of XEP-0045 with which a presence announces a new nickname.
     */
    private static final String STATUS_NICKNAME_CHANGE = "303";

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
    private static final int MAX_PEER_TEXT_LENGTH = 200;

    /**
     * The value of a room's setting of who may send private messages that lets anyone send them.
     */
    private static final String ANYONE_MAY_SEND_PRIVATE_MESSAGES = "anyone";

    /**
     * How far ahead of the local clock the time of a live subject change may be (R49).
     */
    static final Duration MAX_CLOCK_AHEAD = Duration.ofMinutes( 1 );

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
     * The source of the durations and limits that govern federations.
     */
    private final Supplier<FMUCSettings> settings;

    /**
     * Runs the task that sends queued stanzas.
     */
    private final Executor executor;

    /**
     * Returns the ticker with which the room registers its deadlines (that of the room's service), or null for a
     * handler that is driven by its caller (in tests) or whose room's service has none.
     */
    private final Supplier<FMUCTicker> ticker;

    /**
     * Everything that FMUC remembers for the room: the state that the coordinator of the room's service keeps for it,
     * by room address. Its monitor is held by each method of this handler that is invoked from outside, as handlers for
     * the same room are built for each call and share only this state.
     */
    private final FMUCState state;

    /**
     * What the coordinator of the room's service keeps for the room on this server only: the send queue, the times of
     * stray end notices, and two warnings.
     */
    private final FMUCRoomLocalState local;

    /**
     * Invoked when FMUC is found switched off for the server or the room, after its federations are ended, so that the
     * coordinator forgets the room's state (R1).
     */
    private final Runnable forget;

    /**
     * Creates a handler for a room, over the state that the given coordinator keeps for it, so that every handler for
     * the room, and every copy of the room, finds the same state. A room whose service has no coordinator gets state of
     * its own, which nothing keeps after the call.
     *
     * @param chatroom the room.
     * @param coordinator the coordinator of the room's service, or null when the service has none.
     */
    FMUCHandler(@Nonnull MUCRoom chatroom, @Nullable FMUCServiceCoordinator coordinator) {
        this.room = new MUCRoomFMUCAdapter(chatroom);
        this.outbox = ROUTER_OUTBOX;
        this.clock = Clock.systemUTC();
        this.settings = FMUCSettings::fromProperties;
        if ( coordinator == null ) {
            this.state = new FMUCState();
            this.local = new FMUCRoomLocalState();
            this.forget = () -> {};
            this.executor = task -> {
                throw new RejectedExecutionException( "The service of room '" + chatroom.getName() + "' has no FMUC send executor." );
            };
            this.ticker = () -> null;
        } else {
            final JID address = chatroom.getJID();
            this.state = coordinator.stateFor( chatroom );
            this.local = coordinator.localStateFor( address );
            this.forget = () -> coordinator.forget( address );
            // Never the task engine: it runs a task that its pool refuses on the caller's thread, which holds the
            // room's lock.
            this.executor = coordinator.getSendExecutor();
            this.ticker = coordinator::getTicker;
        }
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
     * @param executor runs the task that sends queued stanzas.
     */
    FMUCHandler(@Nonnull FMUCRoom room, @Nonnull FMUCOutbox outbox, @Nonnull Clock clock, @Nonnull Supplier<FMUCSettings> settings, @Nonnull Executor executor) {
        this.room = room;
        this.outbox = outbox;
        this.clock = clock;
        this.settings = settings;
        this.executor = executor;
        this.ticker = () -> null;
        this.state = new FMUCState();
        this.local = new FMUCRoomLocalState();
        this.forget = () -> {};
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
                updateTicker();
                forgetWhenSwitchedOff();
                return changed;
            }
            final FMUCSettings s = settings.get();
            boolean changed = false;

            final FMUCFederation outbound = state.getOutbound();
            if ( outbound != null ) {
                final List<FMUCFederation.Action> actions = outbound.tick( now, s );
                changed |= !actions.isEmpty();
                for ( final FMUCFederation.Action action : actions ) {
                    if ( action instanceof FMUCFederation.JoinTimedOut ) {
                        state.pending = null;
                        Log.info( "(room: '{}'): No complete answer from '{}' within the join timeout. The room tries again later.", room.getJID(), outbound.getPeer() );
                    } else if ( action instanceof FMUCFederation.RetryJoin ) {
                        try {
                            retryJoin( outbound );
                        } catch ( final RuntimeException e ) {
                            // Keep a retry scheduled, so that one failure to build a request does not stop the room
                            // joining for good.
                            Log.warn( "(room: '{}'): Could not send a join request to '{}'. The room tries again later.", room.getJID(), outbound.getPeer(), e );
                            state.pending = null;
                            outbound.joinFailed( FMUCCause.JOIN_REQUEST_NOT_SENT, now, s );
                        }
                    } else if ( action instanceof FMUCFederation.Lost ) {
                        Log.info( "(room: '{}'): The link timeout passed without the federation with '{}' being re-established. Its occupants are removed.", room.getJID(), outbound.getPeer() );
                        removeOccupantsThrough( outbound.getPeer(), STATUS_REMOVED_BY_FAILURE );
                    } else {
                        actOnLinkAction( outbound, action );
                    }
                }
            }

            for ( final FMUCFederation inbound : new ArrayList<>( state.getInbound() ) ) {
                if ( inbound.isConfirmationDue( now ) ) {
                    removeUnconfirmed( inbound );
                    changed = true;
                }
                final List<FMUCFederation.Action> actions = inbound.tick( now, s );
                changed |= !actions.isEmpty();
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
            updateTicker();
            return changed;
        }
    }

    /**
     * Carries out an action about the link of a federation: sends a probe (R54, R58), or records that the federation
     * was interrupted (R56).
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
        }
    }

    /**
     * Logs that a federation was interrupted (R56, R72).
     *
     * @param federation the federation.
     * @param cause the failure that interrupted it.
     */
    private void logInterrupted( @Nonnull final FMUCFederation federation, @Nonnull final String cause )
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
            if ( condition == null || !( LINK_FAILURES.contains( condition ) || DELIVERY_FAILURES.contains( condition ) ) ) {
                // Any other error is not a failure of the link (R55): it is logged and changes nothing.
                Log.debug( "(room: '{}'): An error returned by '{}' is not a failure of the link, and changes nothing: {}", room.getJID(), stanza.getFrom(), stanza.toXML() );
                return true;
            }
            linkFailed( federation, FMUCCause.returnedWithError( stanza.getElement().getName(), condition.toXMPP() ) );
            updateTicker();
            return true;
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
    private void linkFailed( @Nonnull final FMUCFederation federation, @Nonnull final String cause )
    {
        final Instant now = clock.instant();
        if ( federation.getRole() == FMUCFederation.Role.JOINING && federation.getPhase() == FMUCFederation.Phase.JOINING ) {
            state.pending = null;
            federation.joinFailed( cause, now, settings.get() );
            Log.info( "(room: '{}'): The join request to '{}' failed: {}. The room tries again later.", room.getJID(), federation.getPeer(), cause );
            return;
        }
        final List<FMUCFederation.Action> actions = federation.failure( cause, now, settings.get() );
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
     * probe was sent. An answer whose identifier matches no pending probe, or that arrives after the probe timed out,
     * is ignored.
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
            if ( !federation.isProbePending( answer.getID() ) ) {
                Log.debug( "(room: '{}'): Ignoring an answer from '{}' that matches no pending probe: {}", room.getJID(), answer.getFrom(), answer.toXML() );
                return true;
            }
            final PacketError.Condition condition = answer.getType() == IQ.Type.error ? conditionOf( answer ) : null;
            if ( condition != null && ( LINK_FAILURES.contains( condition ) || isGeneratedByAnotherServer( answer ) ) ) {
                // An error that another server generated, such as the one that Stream Management returns here for a probe
                // that it gave up on, does not show that the peer received the probe.
                linkFailed( federation, FMUCCause.returnedWithError( "probe", condition.toXMPP() ) );
                updateTicker();
                return true;
            }
            if ( condition == PacketError.Condition.item_not_found ) {
                // The peer room no longer exists (R78): this is read as an end notice from it (R52).
                Log.info( "(room: '{}'): '{}' answered a probe with 'item-not-found': the room no longer exists. This is taken as an end notice.", room.getJID(), answer.getFrom() );
                endNoticeReceived( federation );
                updateTicker();
                return true;
            }
            federation.probeAnswered( answer.getID(), clock.instant() );
            Log.trace( "(room: '{}'): '{}' answered a probe.", room.getJID(), answer.getFrom() );
            updateTicker();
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
                final List<FMUCFederation.Action> actions = federation.serverSessionClosed( now );
                if ( !actions.isEmpty() ) {
                    Log.debug( "(room: '{}'): A server-to-server session for '{}' closed. Probing the link to '{}'.", room.getJID(), domain, federation.getPeer() );
                    changed = true;
                }
                for ( final FMUCFederation.Action action : actions ) {
                    actOnLinkAction( federation, action );
                }
            }
            if ( changed ) {
                updateTicker();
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
            final JID outboundPeer = room.getOutboundPeer() == null ? null : room.getOutboundPeer().asBareJID();
            return federationWith( peer ) != null || isPermitted( peer ) || peer.equals( outboundPeer );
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
                if ( outbound.getPhase() == FMUCFederation.Phase.FEDERATED ) {
                    outbound.received( now, null );
                }
                return;
            }
            final FMUCFederation inbound = state.getInbound( peer );
            if ( inbound != null && inbound.getPhase() == FMUCFederation.Phase.FEDERATED ) {
                inbound.received( now, null );
                inbound.peerActive();
                // A node probes only after its presences of R12, so anything it did not announce again by now is gone (R15).
                if ( inbound.isConfirming() ) {
                    removeUnconfirmed( inbound );
                }
                return;
            }
            final JID outboundPeer = room.getOutboundPeer() == null ? null : room.getOutboundPeer().asBareJID();
            if ( isPermitted( peer ) || peer.equals( outboundPeer ) ) {
                Log.debug( "(room: '{}'): Received a ping from '{}', with which this room is not federated. Sending it an end notice.", room.getJID(), peer );
                sendStrayEndNotice( peer, !peer.equals( outboundPeer ) );
            }
        }
    }

    /**
     * Returns what a room that does not exist answers to an FMUC stanza addressed to it (R78): a join request is
     * refused, and a presence, message or subject change of a federation is answered with an end notice, both from the
     * address of the room. Anything else (an end notice, a refusal, an error, an IQ, a stanza that is not one of the
     * forms of FMUC) is not answered.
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
        final Duration interval = settings.get().retryInitial();
        local.lastStrayEndNotice.values().removeIf( sent -> !now.isBefore( sent.plus( interval ) ) );
        if ( local.lastStrayEndNotice.containsKey( peer ) ) {
            Log.trace( "(room: '{}'): Not sending '{}' another end notice so soon after the last.", room.getJID(), peer );
            return;
        }
        local.lastStrayEndNotice.put( peer, now );
        send( FMUCStanzas.endNotice( room.getJID(), peer, fromJoinedNode ) );
    }

    /**
     * Returns the federation with a room: the outbound federation when the room is the outbound peer and that federation
     * is not Not federated, otherwise the inbound federation with that room.
     *
     * @param peer the bare address of the room.
     * @return the federation, or null when there is none.
     */
    @Nullable
    private FMUCFederation federationWith( @Nonnull final JID peer )
    {
        final FMUCFederation outbound = state.getOutbound();
        if ( outbound != null && outbound.getPeer().equals( peer ) && outbound.getPhase() != FMUCFederation.Phase.NOT_FEDERATED ) {
            return outbound;
        }
        return state.getInbound( peer );
    }

    /**
     * Returns whether the error that a stanza carries names, as the entity that generated it (RFC 6120 section 8.3.2),
     * a server other than the one that the stanza comes from, as an error that Stream Management returns here for a
     * stanza it gave up on does.
     *
     * @param stanza an error stanza.
     * @return true when the error was generated by a server other than its sender.
     */
    private static boolean isGeneratedByAnotherServer( @Nonnull final Packet stanza )
    {
        final PacketError error = stanza.getError();
        if ( error == null ) {
            return false;
        }
        final String by = error.getElement().attributeValue( RequestingStreamManager.ERROR_GENERATED_BY_ATTRIBUTE );
        return by != null && ( stanza.getFrom() == null || !by.equalsIgnoreCase( stanza.getFrom().getDomain() ) );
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
     * Returns the federation in which the local room is the joining node.
     *
     * @return the outbound federation, or null when there is none.
     */
    @Nullable
    FMUCFederation getOutboundFederation() {
        return state.getOutbound();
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
     * admin console to show in place of the state of its federations: while clustering is started on this server, a
     * text that says so (R81).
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
     * A read-only snapshot of one federation of a room, as the admin console shows it (R71).
     */
    public static final class FederationStatus implements Serializable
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

    /**
     * Starts federation, which will cause a federation attempt with the outbound ('joined') node, if one is configured,
     * and there currently are occupants in the room.
     */
    public void startOutbound()
    {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                return;
            }
            attemptOutbound();
            updateTicker();
        }
    }

    /**
     * Stops federation, which will cause any joined and joining nodes to be disconnected. Invoked when the room is
     * destroyed.
     */
    public void stop()
    {
        synchronized ( state ) {
            endAll( FMUCCause.ROOM_DESTROYED );
            updateTicker();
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
            updateTicker();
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
            updateTicker();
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
            updateTicker();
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
                endAll( switchedOffCause() );
                updateTicker();
                forgetWhenSwitchedOff();
                return;
            }

            final JID desired = desiredOutboundPeer();
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound != null && !outbound.getPeer().equals( desired ) ) {
                if ( outbound.getPhase() != FMUCFederation.Phase.NOT_FEDERATED ) {
                    endOutbound( outbound, desired == null ? FMUCCause.OUTBOUND_PEER_CLEARED : FMUCCause.outboundPeerChanged( desired ), false );
                }
                state.setOutbound( null );
            }

            // A joining room that is taken off the permitted list is no longer federated (R51).
            for ( final FMUCFederation inbound : new ArrayList<>( state.getInbound() ) ) {
                if ( !isPermitted( inbound.getPeer() ) ) {
                    endInbound( inbound, FMUCCause.NO_LONGER_PERMITTED );
                }
            }

            // A change to the room's federation settings causes an immediate attempt (R14).
            attemptOutbound();
            updateTicker();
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
                    Log.trace( "(room: '{}'): Not propagating a stanza of an occupant known through another node; it was passed on when it was accepted: {}", room.getJID(), stanza.toXML() );
                } else if ( stanza instanceof Message && isPrivateMessage( (Message) stanza ) ) {
                    sendPrivateMessage( (Message) stanza, sender );
                } else if ( stanza instanceof Presence ) {
                    final Presence presence = (Presence) stanza;
                    final boolean leave = presence.getType() == Presence.Type.unavailable && !isNicknameChange( presence );
                    if ( presence.isAvailable() ) {
                        considerJoining( sender );
                    }
                    sendToFederatedNodes( presence, sender, null );
                    if ( leave ) {
                        afterLeave( sender );
                    }
                } else if ( stanza instanceof Message && ((Message) stanza).getType() == Message.Type.groupchat
                    && ((Message) stanza).getBody() == null && stanza.getElement().element( "subject" ) == null ) {
                    // A groupchat message with neither body nor subject (a chat state, a marker) is not one of the forms of
                    // the wire format: a peer of this profile drops it as malformed (R43), so it is not sent at all.
                    Log.trace( "(room: '{}'): Not propagating a groupchat message without body or subject: {}", room.getJID(), stanza.toXML() );
                } else if ( stanza instanceof Message && ((Message) stanza).getType() == Message.Type.groupchat ) {
                    final Message message = (Message) stanza;
                    String identity = null;
                    if ( message.getBody() != null ) {
                        // A message of a local occupant is given its identity here; one accepted from a node carries the
                        // identity that the handler wrote as the room's own stanza-id when it accepted it (R28).
                        identity = sender.getFmucNode() == null ? identifyLocalMessage( message, sender ) : FMUCStanzas.ownStanzaId( message, room.getJID() );
                    }
                    sendToFederatedNodes( message, sender, identity );
                } else {
                    Log.trace( "(room: '{}'): Not propagating a stanza that is neither a presence nor a groupchat message: {}", room.getJID(), stanza.toXML() );
                }
            } catch ( final RuntimeException e ) {
                Log.warn( "(room: '{}'): An exception occurred while passing a stanza on to federated rooms. The room goes on as an ordinary room.", room.getJID(), e );
            }
            updateTicker();
            return CompletableFuture.completedFuture(null);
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
                considerJoining( occupantData );
            } catch ( final RuntimeException e ) {
                Log.warn( "(room: '{}'): An exception occurred while starting a federation for a joining user. The room goes on as an ordinary room.", room.getJID(), e );
            }
            updateTicker();
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Informs the handler that a user joins the room.
     *
     * @param occupantData The occupant data in which the user is joining the room.
     * @param includeInbound ignored.
     * @param includeOutbound false to do nothing.
     * @return A completed future.
     * @deprecated The join of a user is sent to every federated node when the room propagates the user's presence, so
     * the flags have no meaning any more. Use {@link #join(MUCOccupant)}.
     */
    @Deprecated(forRemoval = true, since = "5.2.0") // Remove in or after Openfire 5.3.0
    protected Future<?> join(@Nonnull MUCOccupant occupantData, final boolean includeInbound, final boolean includeOutbound )
    {
        synchronized ( state ) {
            return includeOutbound ? join( occupantData ) : CompletableFuture.completedFuture(null);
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
            if ( parsed.kind() == FMUCStanzas.Kind.ERROR && parsed.peer() != null ) {
                // A server that returns the original payload with a delivery error leaves the 'fmuc' element in place: such
                // an error from a federated peer is a failure as much as one without it (R55).
                final FMUCFederation federation = federationWith( parsed.peer() );
                final PacketError.Condition condition = parsed.error();
                if ( federation != null && condition != null && ( LINK_FAILURES.contains( condition ) || DELIVERY_FAILURES.contains( condition ) ) ) {
                    linkFailed( federation, FMUCCause.returnedWithError( stanza.getElement().getName(), condition.toXMPP() ) );
                    updateTicker();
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
            updateTicker();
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
    private void dropped( @Nullable final JID sender, @Nullable final Packet stanza, @Nonnull final String template, @Nonnull final Object... args )
    {
        // A peer chooses some of what is logged here (addresses, nicknames, reasons): it is kept on one line.
        final String what = MessageFormatter.arrayFormat( template, args ).getMessage().replaceAll( "\\p{Cntrl}", " " );
        if ( Log.isDebugEnabled() ) {
            Log.debug( "(room: '{}'): {}{}", room.getJID(), what, stanza == null ? "" : " " + stanza.toXML() );
        }
        final String domain = sender == null ? "" : sender.getDomain();
        if ( FMUCDropLog.SHARED.shouldWarn( domain, clock.instant() ) ) {
            Log.warn( "(room: '{}'): {} Until a minute has passed, FMUC logs what it refuses or drops from '{}' at DEBUG only.", room.getJID(), what, domain );
        }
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
    private JID desiredOutboundPeer()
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
     * Returns the occupants that the local room brings to its federation with a node: every occupant that is not known
     * through that node, in the order of the room's occupant list.
     *
     * @param node the bare address of the node.
     * @return the contributed occupants.
     */
    @Nonnull
    private List<MUCOccupant> contributedTo( @Nonnull final JID node )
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
    private List<MUCOccupant> occupantsThrough( @Nonnull final JID node )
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
    private MUCOccupant occupantThrough( @Nonnull final JID node, @Nonnull final JID author )
    {
        for ( final MUCOccupant occupant : room.getOccupants() ) {
            if ( node.equals( occupant.getFmucNode() ) && author.equals( occupant.getUserAddress() ) ) {
                return occupant;
            }
        }
        return null;
    }

    /**
     * Starts a federation with the outbound peer for an occupant that the room contributes to it, when the room is to
     * join a peer and has no federation with it, nor one in progress or awaiting its retry (R6).
     *
     * @param candidate an occupant that joins the room or changes its presence.
     */
    private void considerJoining( @Nonnull final MUCOccupant candidate )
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
    private void attemptOutbound()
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
        final List<MUCOccupant> contributed = contributedTo( peer );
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
                endOutbound( outbound, FMUCCause.outboundPeerChanged( peer ), false );
            }
            outbound = null;
        }
        if ( outbound == null ) {
            outbound = new FMUCFederation( peer, FMUCFederation.Role.JOINING );
            state.setOutbound( outbound );
        }
        return outbound;
    }

    /**
     * Acts on a retry that is due (R14): sends a new join request for an occupant that is still present, or ends the
     * federation when the room has none left.
     *
     * @param outbound the federation with the outbound peer.
     */
    private void retryJoin( @Nonnull final FMUCFederation outbound )
    {
        final JID desired = desiredOutboundPeer();
        if ( !outbound.getPeer().equals( desired ) ) {
            // The outbound peer was changed or cleared and the handler not yet told: end the federation with the old
            // peer (R51), and join the new one, if any, at once.
            if ( desired == null ) {
                endOutbound( outbound, FMUCCause.OUTBOUND_PEER_CLEARED, false );
                state.setOutbound( null );
            } else {
                attemptOutbound();
            }
            return;
        }
        final List<MUCOccupant> contributed = contributedTo( outbound.getPeer() );
        if ( contributed.isEmpty() ) {
            outbound.ended( FMUCCause.NO_OCCUPANT_LEFT, false, false, clock.instant(), settings.get() );
            return;
        }
        sendJoinRequest( outbound, contributed.get( 0 ) );
    }

    /**
     * Sends a join request for one occupant (R7): the occupant's own presence, with the first-join marker.
     *
     * @param outbound the federation with the outbound peer.
     * @param occupant the occupant that the request is for.
     */
    private void sendJoinRequest( @Nonnull final FMUCFederation outbound, @Nonnull final MUCOccupant occupant )
    {
        final Instant now = clock.instant();
        final JID peer = outbound.getPeer();
        final Presence own = withRoleAndAffiliation( occupant.getPresence(), occupant );
        // R62: a room that has received timestamps from the peer asks for the history since the latest of them, less a
        // minute; one that has none (a first join, a peer without timestamps, or after a restart) asks for all of it.
        final Instant latest = outbound.getLatestStamp();
        final Instant since = latest == null ? null : latest.minus( SINCE_MARGIN );
        // R7: every request asks for no more history than the room keeps, in the way XEP-0045 limits a user's history.
        final Presence request = FMUCStanzas.joinRequest( occupant.getOccupantJID(), new JID( peer.getNode(), peer.getDomain(), occupant.getNickname() ),
            own, occupant.getUserAddress(), now, since, historyInAnswer(), !room.isSemiAnonymous() );

        state.pending = new FMUCState.PendingAnswer( occupant.getUserAddress(), occupant.getNickname() );
        outbound.joinRequested( now, settings.get() );
        Log.info( "(room: '{}'): Asking to join '{}' for occupant '{}'.", room.getJID(), peer, occupant.getNickname() );
        send( request );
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
        Element x = copy.getElement().element( MUC_USER );
        if ( x == null ) {
            x = copy.getElement().addElement( MUC_USER );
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
        outbound.received( clock.instant(), null );
        if ( parsed.kind() == FMUCStanzas.Kind.JOIN_REQUEST ) {
            // A room does not accept a join from the room that it is configured to join (R2, R4), in whatever phase the
            // federation with it is; two rooms configured to join each other are each told so.
            refuse( parsed.peer(), "This room is configured to join " + parsed.peer() + ", so it does not accept a join from that room." );
            return;
        }
        switch ( outbound.getPhase() ) {
            case JOINING:
                processDuringJoin( outbound, stanza, parsed );
                break;
            case FEDERATED:
                if ( parsed.kind() != FMUCStanzas.Kind.REJECT ) {
                    outbound.received( clock.instant(), timestampToHandBack( parsed ) );
                    processLiveTraffic( outbound, stanza, parsed );
                }
                break;
            default:
                Log.debug( "(room: '{}'): Ignoring a stanza from '{}', which this room awaits to join again: {}", room.getJID(), parsed.peer(), stanza.toXML() );
                break;
        }
    }

    /**
     * Returns the timestamp of a stanza that a node later hands back as 'since' (R62): that of a presence, or of a
     * message that is not a subject change.
     *
     * @param parsed the stanza as parsed.
     * @return the timestamp, or null.
     */
    @Nullable
    private static Instant timestampToHandBack( @Nonnull final FMUCStanzas.Parsed parsed )
    {
        switch ( parsed.kind() ) {
            case PRESENCE_AVAILABLE:
            case PRESENCE_UNAVAILABLE:
            case NICK_CHANGE:
            case JOIN_REQUEST:
            case MESSAGE:
                return parsed.stamp();
            default:
                return null;
        }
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
    private void processDuringJoin( @Nonnull final FMUCFederation outbound, @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final FMUCState.PendingAnswer pending = state.pending;
        if ( pending == null ) {
            Log.debug( "(room: '{}'): Ignoring a stanza from '{}': no answer is expected.", room.getJID(), parsed.peer() );
            return;
        }
        if ( parsed.stamp() != null && isTraffic( parsed.kind() ) ) {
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
                if ( pending.presences.size() > MAX_OCCUPANTS_THROUGH_ONE_NODE ) {
                    discardAnswer( outbound, FMUCCause.tooManyOccupants( MAX_OCCUPANTS_THROUGH_ONE_NODE ) );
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
                collisionReceived( outbound, stanza, parsed );
                break;
            default:
                Log.debug( "(room: '{}'): Ignoring a stanza from '{}' while a join is in progress: {}", room.getJID(), parsed.peer(), stanza.toXML() );
                break;
        }
    }

    /**
     * Returns the number of history messages that the room asks for in a join request (R7), which is also the most that
     * the answer to it may make the room hold (R79): the number that the room's history keeps, at most
     * {@link #MAX_HISTORY_IN_ANSWER_WHEN_ALL_KEPT} when it keeps all, and zero when it keeps none.
     *
     * @return the number of history messages.
     */
    private int historyInAnswer()
    {
        final int keeps = room.getHistoryLimit();
        if ( keeps <= 0 ) {
            return 0;
        }
        return Math.min( keeps, MAX_HISTORY_IN_ANSWER_WHEN_ALL_KEPT );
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
        if ( pending.held.size() > MAX_HELD_DURING_JOIN ) {
            discardAnswer( outbound, FMUCCause.tooManyLiveStanzas( MAX_HELD_DURING_JOIN ) );
        }
    }

    /**
     * Discards an answer that exceeds a limit of R79: the join has failed and the room is Waiting (R13).
     *
     * @param outbound the federation with the outbound peer.
     * @param cause the limit that was exceeded.
     */
    private void discardAnswer( @Nonnull final FMUCFederation outbound, @Nonnull final String cause )
    {
        state.pending = null;
        outbound.joinFailed( cause, clock.instant(), settings.get() );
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
        // The text is the peer's: keep it short and free of line breaks before it is logged or kept.
        final String text = FMUCStanzas.printable( peerText, MAX_PEER_TEXT_LENGTH );
        state.pending = null;
        outbound.joinFailed( FMUCCause.refused( text ), clock.instant(), settings.get() );
        Log.info( "(room: '{}'): The room '{}' refused the join request: {}", room.getJID(), outbound.getPeer(), text );
        // Occupants kept listed after a failure or an end notice (R57) are removed now, so the link timeout has
        // nothing left to remove.
        outbound.clearLinkDeadline();
        removeOccupantsThrough( outbound.getPeer(), null );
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
        // R63 selects what to send back by the time last confirmed as it stood before this join completed.
        final Instant confirmedBefore = outbound.joinCompleted( clock.instant() );
        final Instant sendBackAfter = confirmedBefore != null ? confirmedBefore : outbound.getFirstAttempt();
        Log.info( "(room: '{}'): Joined '{}'.", room.getJID(), peer );
        try {
            applyAnswer( outbound, pending, subject, sendBackAfter );
        } catch ( final RuntimeException e ) {
            // A join applied in part would stand with nothing to repair it: fail it, so that the retry applies the
            // next answer by difference (R10).
            Log.warn( "(room: '{}'): An exception occurred while applying the answer of '{}'. The join has failed; the room tries again later.", room.getJID(), peer, e );
            outbound.joinFailed( FMUCCause.ANSWER_NOT_APPLIED, clock.instant(), settings.get() );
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
    private void applyAnswer( @Nonnull final FMUCFederation outbound, @Nonnull final FMUCState.PendingAnswer pending, @Nonnull final Message subject, @Nullable final Instant sendBackAfter )
    {
        final JID peer = outbound.getPeer();

        // R63: what the peer missed is taken from the history as it stands before the answer's history is merged into
        // it, as merging can push a message that was never sent out of a full history (R37). It is sent after the
        // presences, as R12 orders the catch-up.
        final List<HeldMessage> toSendBack = missedBy( peer, sendBackAfter );

        // Occupants: admit or update those of the answer, remove those that it does not list.
        final Set<JID> announced = new HashSet<>();
        for ( final Presence presence : pending.presences.values() ) {
            final FMUCStanzas.Parsed parsed = FMUCStanzas.parse( presence, clock.instant() );
            if ( isContributedBy( parsed.author(), peer ) ) {
                Log.trace( "(room: '{}'): Ignoring the echo of occupant '{}' in the answer of '{}'.", room.getJID(), parsed.author(), peer );
                continue;
            }
            announced.add( parsed.author() );
            announce( peer, presence, parsed );
            outbound.received( clock.instant(), timestampToHandBack( parsed ) );
        }
        for ( final MUCOccupant occupant : occupantsThrough( peer ) ) {
            if ( !announced.contains( occupant.getUserAddress() ) ) {
                removeRemote( occupant, null );
            }
        }

        // History: what the room does not hold yet is merged in order of its original time, delivered and passed on
        // (R36). Its timestamps count as received, since the answer that holds it was taken (R62): the history it
        // holds need not be sent again.
        acceptHistory( peer, pending.history );
        for ( final Message message : pending.history ) {
            outbound.received( clock.instant(), timestampToHandBack( FMUCStanzas.parse( message, clock.instant() ) ) );
        }
        applyJoinSubject( peer, subject );
        catchUp( outbound, pending, toSendBack );

        // Live traffic that arrived during the join is handled now, in order of arrival (R76).
        for ( final Packet held : pending.held ) {
            if ( outbound.getPhase() != FMUCFederation.Phase.FEDERATED ) {
                break;
            }
            final FMUCStanzas.Parsed parsed = FMUCStanzas.parse( held, clock.instant() );
            outbound.received( clock.instant(), timestampToHandBack( parsed ) );
            processLiveTraffic( outbound, held, parsed );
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
        if ( setAt.isAfter( now.plus( MAX_CLOCK_AHEAD ) ) ) {
            // R49's aim: a peer cannot fix the subject by dating it in the future, which would make every later live
            // change look older here and travel down to the rooms that join this one. The text is adopted all the same
            // (R34), with the time it arrived.
            Log.debug( "(room: '{}'): The subject of the answer of '{}' is dated {}, more than {} ahead of this server's clock; it is kept with the time it arrived.", room.getJID(), peer, setAt, MAX_CLOCK_AHEAD );
            setAt = now;
        }
        // A subject that the room already shows is not shown again: after a join that re-establishes a federation the
        // occupants see only what really changed (R61). It is kept with the time it came with.
        final Message held = room.getSubjectStanza();
        if ( held != null && textOf( held ).equals( textOf( subject ) ) ) {
            Log.trace( "(room: '{}'): The subject of the answer of '{}' is the one the room shows. Only its time is recorded.", room.getJID(), peer );
            room.restampSubject( setAt );
            return;
        }
        // Only the text is adopted: the room stores and shows this subject from its own bare address, which clients
        // trust more than an occupant, so nothing else that the peer put on the stanza is carried over.
        final Message adopted = new Message();
        adopted.setType( Message.Type.groupchat );
        adopted.setSubject( textOf( subject ) );
        adopted.setFrom( peer );
        adopted.setTo( room.getJID() );
        room.applyFederatedSubject( adopted, setAt );
        // The rooms federated with this one other than the peer learn the subject too, with the time it came with
        // (R22, R33): otherwise each keeps the subject this room held until it next joins.
        passOnRoomSubject( adopted.getSubject(), setAt, peer );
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
    private void catchUp( @Nonnull final FMUCFederation outbound, @Nonnull final FMUCState.PendingAnswer pending, @Nonnull final List<HeldMessage> missed )
    {
        final JID peer = outbound.getPeer();
        final Instant now = clock.instant();
        final List<MUCOccupant> contributed = contributedTo( peer );
        final boolean requestOccupantPresent = contributed.stream().anyMatch( occupant -> isRequestOccupant( occupant, pending ) );
        if ( !requestOccupantPresent ) {
            sendVia( outbound, FMUCStanzas.leave( new JID( room.getJID().getNode(), room.getJID().getDomain(), pending.requestNickname ),
                new JID( peer.getNode(), peer.getDomain(), pending.requestNickname ), pending.requestAuthor, now ) );
        }
        for ( final MUCOccupant occupant : contributed ) {
            if ( isRequestOccupant( occupant, pending ) ) {
                continue;
            }
            final Presence presence = withoutWithheldAddress( FMUCStanzas.enrich( occupant.getPresence(), occupant.getUserAddress(), now, null ) );
            presence.setFrom( occupant.getOccupantJID() );
            presence.setTo( new JID( peer.getNode(), peer.getDomain(), occupant.getNickname() ) );
            sendVia( outbound, presence );
        }
        // R63: each as a groupchat message with its original time as a delay and its identity. The peer's memory of
        // messages (R28) drops what it had received after all.
        for ( final HeldMessage held : missed ) {
            sendVia( outbound, toSend( held, peer ) );
        }
    }

    /**
     * Returns the messages that the peer missed while the federation was down (R63): each message in the room's history
     * that did not come from the peer and that the room accepted at or after the given time, oldest first. To be read
     * before the history of a join answer is merged into the room's history, which can push such a message out of a
     * full history (R37).
     *
     * @param peer the bare address of the peer.
     * @param after the time after which the messages were accepted: the time last confirmed before this join, or the
     * first attempt to join; null to send none.
     * @return the messages to send back, oldest first; empty when there are none.
     */
    @Nonnull
    private List<HeldMessage> missedBy( @Nonnull final JID peer, @Nullable final Instant after )
    {
        if ( after == null ) {
            return List.of();
        }
        final List<HeldMessage> result = new ArrayList<>();
        for ( final HeldMessage held : heldHistory() ) {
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

    private static boolean isRequestOccupant( @Nonnull final MUCOccupant occupant, @Nonnull final FMUCState.PendingAnswer pending )
    {
        return pending.requestAuthor.equals( occupant.getUserAddress() ) && sameNickname( pending.requestNickname, occupant.getNickname() );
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
        // A Federated peer was sent the leave; one that is not Federated is sent an end notice (R50, R51).
        if ( outbound.getPhase() != FMUCFederation.Phase.FEDERATED ) {
            send( FMUCStanzas.endNotice( room.getJID(), peer, false ) );
        }
        state.pending = null;
        outbound.ended( FMUCCause.LAST_CONTRIBUTED_OCCUPANT_LEFT, false, false, clock.instant(), settings.get() );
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
    private void endOutbound( @Nonnull final FMUCFederation outbound, @Nonnull final String cause, final boolean retry )
    {
        final JID peer = outbound.getPeer();
        final Instant now = clock.instant();
        final List<MUCOccupant> contributed = contributedTo( peer );
        if ( outbound.getPhase() == FMUCFederation.Phase.FEDERATED ) {
            for ( final MUCOccupant occupant : contributed ) {
                send( FMUCStanzas.leave( occupant.getOccupantJID(), new JID( peer.getNode(), peer.getDomain(), occupant.getNickname() ), occupant.getUserAddress(), now ) );
            }
        }
        send( FMUCStanzas.endNotice( room.getJID(), peer, false ) );
        state.pending = null;
        outbound.ended( cause, retry && !contributed.isEmpty(), false, now, settings.get() );
        Log.info( "(room: '{}'): Ended the federation with '{}': {}.", room.getJID(), peer, cause );
        removeOccupantsThrough( peer, null );
    }

    // ================================================================================================================
    // The joined side
    // ================================================================================================================

    /**
     * Decides whether a room may join the local room (R2, R3). A room may join only when its bare address is on the
     * list of permitted rooms; an unset or empty list permits no room. A room never federates with itself, and does
     * not accept a join from the room that it is itself configured to join.
     *
     * @param joiningPeer the bare address of the room that asks to join.
     * @return the reason for refusing the room, or null when it may join.
     */
    @Nullable
    private String refusalReason( @Nonnull final JID joiningPeer )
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
    private boolean isPermitted( @Nonnull final JID peer )
    {
        final Set<JID> permitted = room.getPermittedNodes();
        return permitted != null && permitted.contains( peer );
    }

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
            final String reason = refusalReason( parsed.peer() );
            if ( reason != null ) {
                refuse( parsed.peer(), reason );
            } else {
                acceptJoin( (Presence) stanza, parsed );
            }
            return;
        }
        if ( isTraffic( parsed.kind() ) ) {
            // R48: a room that may join this room, or that this room joins, is told that there is no federation, so
            // that it joins again.
            final JID peer = parsed.peer();
            final JID outboundPeer = room.getOutboundPeer() == null ? null : room.getOutboundPeer().asBareJID();
            if ( isPermitted( peer ) || peer.equals( outboundPeer ) ) {
                Log.debug( "(room: '{}'): Answering a stanza from '{}', with which this room is not federated, with an end notice: {}", room.getJID(), peer, stanza.toXML() );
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
     * Accepts a join request from a permitted room (R9): sends it the room's occupants, history and subject, and then
     * admits the request's occupant.
     *
     * @param request the join request.
     * @param parsed the join request as parsed.
     */
    private void acceptJoin( @Nonnull final Presence request, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final JID peer = parsed.peer();
        final FMUCFederation inbound = new FMUCFederation( peer, FMUCFederation.Role.JOINED );
        state.putInbound( inbound );
        inbound.received( clock.instant(), parsed.stamp() );
        inbound.joinCompleted( clock.instant() );
        Log.info( "(room: '{}'): The room '{}' joined this room, for occupant '{}'.", room.getJID(), peer, parsed.nickname() );

        sendAnswer( inbound, parsed.history() );
        announce( peer, request, parsed );
    }

    /**
     * Sends the answer to a join request (R9): one presence for each occupant that is not known through the joining
     * node, the history, then the subject from the room's bare address.
     *
     * @param inbound the federation with the joining node.
     * @param historyRequest the amount of history that the request asked for, or null.
     */
    private void sendAnswer( @Nonnull final FMUCFederation inbound, @Nullable final HistoryRequest historyRequest )
    {
        final JID peer = inbound.getPeer();
        final Instant now = clock.instant();
        for ( final MUCOccupant occupant : contributedTo( peer ) ) {
            final Presence presence = withoutWithheldAddress( FMUCStanzas.enrich( occupant.getPresence(), occupant.getUserAddress(), now, null ) );
            presence.setType( null );
            presence.setFrom( occupant.getOccupantJID() );
            presence.setTo( peer );
            sendVia( inbound, presence );
        }
        for ( final HeldMessage held : historyFor( historyRequest ) ) {
            sendVia( inbound, toSend( held, peer ) );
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
        sendVia( inbound, enriched );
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
            if ( !isPermitted( parsed.peer() ) ) {
                refuse( parsed.peer(), "This room does not permit " + parsed.peer() + " to join it." );
                return;
            }
            processJoinRequestFromFederatedNode( inbound, (Presence) stanza, parsed );
            return;
        }
        // A collision answers one presence of the answer, and a node that applies an answer as it arrives returns it
        // before it has the rest: it does not show that the answer reached the node, as its other traffic does.
        if ( parsed.kind() != FMUCStanzas.Kind.COLLISION ) {
            inbound.peerActive();
        }
        processLiveTraffic( inbound, stanza, parsed );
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
    private void processJoinRequestFromFederatedNode( @Nonnull final FMUCFederation inbound, @Nonnull final Presence request, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final JID node = inbound.getPeer();
        final JID author = parsed.author();
        if ( parsed.initial() ) {
            reset( inbound, request, parsed );
            return;
        }
        if ( inbound.isAwaitingConfirmation( author ) ) {
            inbound.confirmed( author );
            announce( node, request, parsed );
            return;
        }
        final boolean knownByFullAddress = occupantThrough( node, author ) != null;
        final boolean nicknameHeldByAnother = occupantsThrough( node ).stream()
            .anyMatch( occupant -> sameNickname( parsed.nickname(), occupant.getNickname() ) && !author.asBareJID().equals( occupant.getUserAddress().asBareJID() ) );
        if ( knownByFullAddress || nicknameHeldByAnother ) {
            reset( inbound, request, parsed );
            return;
        }
        announce( node, request, parsed );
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
        final String reason = refusalReason( parsed.peer() );
        if ( reason != null ) {
            refuse( parsed.peer(), reason );
            return;
        }
        inbound.received( clock.instant(), parsed.stamp() );
        reset( inbound, request, parsed );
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
    private void reset( @Nonnull final FMUCFederation inbound, @Nonnull final Presence request, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final JID node = inbound.getPeer();
        final JID author = parsed.author();
        final Instant now = clock.instant();
        inbound.resetRequested( addressesThrough( node ), now, settings.get() );
        inbound.rejoined( now, settings.get() );
        Log.info( "(room: '{}'): The room '{}' joined this room again, for occupant '{}'. What the room knows of it is replaced by what it announces.", room.getJID(), node, parsed.nickname() );

        sendAnswer( inbound, parsed.history() );

        inbound.confirmed( author );
        for ( final MUCOccupant stale : occupantsThrough( node ) ) {
            // The node now gives this nickname to another user: the occupant that held it is gone.
            if ( sameNickname( parsed.nickname(), stale.getNickname() ) && !author.asBareJID().equals( stale.getUserAddress().asBareJID() ) && inbound.isAwaitingConfirmation( stale.getUserAddress() ) ) {
                inbound.confirmed( stale.getUserAddress() );
                removeRemote( stale, null );
            }
        }
        announce( node, request, parsed );
    }

    /**
     * Ends a reset (R15): removes the occupants known through the node that it did not announce again.
     *
     * @param inbound the federation with the joining node.
     */
    private void removeUnconfirmed( @Nonnull final FMUCFederation inbound )
    {
        final JID node = inbound.getPeer();
        for ( final JID address : inbound.endConfirmation() ) {
            final MUCOccupant occupant = occupantThrough( node, address );
            if ( occupant != null ) {
                Log.debug( "(room: '{}'): Removing '{}', which '{}' did not announce again after it joined again.", room.getJID(), address, node );
                removeRemote( occupant, null );
            }
        }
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
    private void processLiveTraffic( @Nonnull final FMUCFederation federation, @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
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
                occupantLeft( federation, parsed );
                break;
            case NICK_CHANGE:
                federation.confirmed( parsed.author() );
                nicknameChanged( node, (Presence) stanza, parsed );
                break;
            case PRIVATE_MESSAGE:
                // A node sends its private messages only after its presences, as it does its groupchat messages (R15).
                if ( federation.isConfirming() ) {
                    removeUnconfirmed( federation );
                }
                routePrivateMessage( node, (Message) stanza, parsed );
                break;
            case ERROR:
                returnedPrivateMessage( node, stanza, parsed );
                break;
            case COLLISION:
                collisionReceived( federation, stanza, parsed );
                break;
            case MESSAGE:
                // A node sends its messages only after its presences, so anything it did not announce by now is gone (R15).
                if ( federation.isConfirming() ) {
                    removeUnconfirmed( federation );
                }
                if ( parsed.delayed() ) {
                    // History passed on by the node, or messages that it sends back after a join (R36, R63).
                    acceptHistory( node, List.of( (Message) stanza ) );
                } else {
                    deliverMessage( node, (Message) stanza, parsed );
                }
                break;
            case SUBJECT:
                if ( federation.isConfirming() ) {
                    removeUnconfirmed( federation );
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
    private void announce( @Nonnull final JID node, @Nonnull final Presence presence, @Nonnull final FMUCStanzas.Parsed parsed )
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
        rename( known, newNickname.trim(), known.getPresence() );
    }

    /**
     * Renames an occupant known through a node (R20) and passes the change on to every other federated node as the two
     * presences of XEP-0045 (R22). A new nickname that another occupant holds, or that is not a valid nickname, is not
     * taken: the change is dropped.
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
            if ( other != occupant && sameNickname( newNickname, other.getNickname() ) ) {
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
    private void removeRemote( @Nonnull final MUCOccupant occupant, @Nullable final Integer statusCode )
    {
        final Presence leave = leaveOf( occupant, statusCode );
        room.removeRemoteOccupant( occupant, statusCode );
        sendToFederatedNodes( leave, occupant, null );
    }

    /**
     * Admits an occupant that a node announced. An announcement is dropped when its author is a user of a domain this
     * server hosts (R44), when the node has reached its limit of occupants (R79), or when the same full address is
     * already in the room (R45). An occupant whose nickname is held in the room by a user with another bare address, or
     * is reserved for another member of the room, is not admitted and is returned to the node as a collision (R24).
     *
     * @param node the bare address of the node.
     * @param presence the presence that announced the occupant.
     * @param parsed the presence as parsed.
     */
    private void admit( @Nonnull final JID node, @Nonnull final Presence presence, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final JID author = parsed.author();
        if ( isOfThisServer( author ) ) {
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
            if ( sameNickname( parsed.nickname(), occupant.getNickname() ) && occupant.getUserAddress() != null && !author.asBareJID().equals( occupant.getUserAddress().asBareJID() ) ) {
                refuseForCollision( node, presence, parsed, "another user holds it" );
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
     * is a local occupant under that nickname, the occupant is removed (see {@link #removeForCollision}). When it is an
     * occupant known through a third node, the collision is returned to that node, whose occupant it is. Anything else
     * (an occupant that has left or changed its nickname since, or one known through the very node that returned the
     * collision) is ignored.
     *
     * @param federation the federation with the node that returned the collision.
     * @param stanza the collision.
     * @param parsed the collision as parsed.
     */
    private void collisionReceived( @Nonnull final FMUCFederation federation, @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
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
            && pending != null && isRequestOccupant( occupant, pending );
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
                sendJoinRequest( outbound, remaining.get( 0 ) );
            } else {
                outbound.ended( FMUCCause.JOIN_OCCUPANT_REFUSED_FOR_NICKNAME, false, false, clock.instant(), settings.get() );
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
                || OCCUPANT_ID.equals( child.getQName() )
                || FMUC.equals( child.getQName() );
            if ( !addedByRoom ) {
                result.add( child.asXML() );
            }
        }
        return result;
    }

    /**
     * Handles an unavailable presence from a node: the occupant that the room knows through it leaves; one that the
     * room does not know is ignored (R18). When the last occupant of a joining node leaves, the joined room ends that
     * federation with an end notice (R50).
     *
     * @param federation the federation with the node.
     * @param parsed the presence as parsed.
     */
    private void occupantLeft( @Nonnull final FMUCFederation federation, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final JID node = federation.getPeer();
        final MUCOccupant occupant = occupantThrough( node, parsed.author() );
        if ( occupant == null ) {
            Log.trace( "(room: '{}'): Ignoring the leave of '{}', which the room does not know through '{}'.", room.getJID(), parsed.author(), node );
            return;
        }
        final boolean last = occupantsThrough( node ).stream().allMatch( remaining -> remaining == occupant );
        removeRemote( occupant, null );
        if ( federation.getRole() == FMUCFederation.Role.JOINED && last ) {
            Log.info( "(room: '{}'): The last occupant of '{}' left. The federation with it is over.", room.getJID(), node );
            state.removeInbound( node );
            federation.ended( FMUCCause.LAST_JOINING_OCCUPANT_LEFT, false, false, clock.instant(), settings.get() );
            send( FMUCStanzas.endNotice( room.getJID(), node, true ) );
        }
    }

    /**
     * Delivers a groupchat message that a node sent for one of the occupants that the room knows through it.
     *
     * @param node the bare address of the node.
     * @param message the message.
     * @param parsed the message as parsed.
     */
    private void deliverMessage( @Nonnull final JID node, @Nonnull final Message message, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final MUCOccupant author = occupantThrough( node, parsed.author() );
        if ( author == null ) {
            dropped( message.getFrom(), message, "Dropping a message from '{}' for '{}', which the room does not know through that node.", node, parsed.author() );
            return;
        }
        // R29: in a moderated room, only a remote occupant whose node announced it as a participant or a moderator has
        // voice. The announced role counts for this and for the subject (R32), and for nothing else (R39).
        if ( room.isModerated() && author.getRole() != Role.participant && author.getRole() != Role.moderator ) {
            dropped( message.getFrom(), message, "Dropping a message from '{}' by '{}', whose announced role '{}' has no voice in this moderated room.", node, author.getUserAddress(), author.getRole() );
            return;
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
        if ( remembered( identity, stripped ) != null ) {
            Log.trace( "(room: '{}'): Dropping a message from '{}' that the room already holds: {}", room.getJID(), node, message.toXML() );
            return;
        }
        // The identity is kept with the history and the conversation log as the room's own stanza-id. A message without
        // one is given none: a node never invents an identity for a message that it did not first accept.
        FMUCStanzas.setOwnStanzaId( stripped, room.getJID(), identity );
        remember( identity, stripped, node, author.getUserAddress(), clock.instant() );
        final Message toPassOn = stripped.createCopy();
        room.deliverFederatedMessage( stripped, author );
        // Passed on to every other federated node with its author and identity unchanged (R22).
        sendToFederatedNodes( toPassOn, author, identity );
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
    private static <S extends Packet> S withOccupantId( @Nonnull final S stanza, @Nullable final MUCOccupant author )
    {
        stanza.getElement().elements( OCCUPANT_ID ).forEach( stanza.getElement()::remove );
        if ( author != null && author.getOccupantId() != null ) {
            stanza.getElement().addElement( OCCUPANT_ID ).addAttribute( "id", author.getOccupantId() );
        }
        return stanza;
    }

    // ================================================================================================================
    // Private messages (R30, R31)
    // ================================================================================================================

    /**
     * Returns whether a message that the room hands to the handler is a private message: one that is not a groupchat
     * message or an error, addressed to an occupant's nickname.
     *
     * @param message the message.
     * @return true for a private message.
     */
    private static boolean isPrivateMessage( @Nonnull final Message message )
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
            if ( sameNickname( nickname, occupant.getNickname() ) ) {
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
    private void sendPrivateMessage( @Nonnull final Message message, @Nonnull final MUCOccupant sender )
    {
        final MUCOccupant recipient = occupantWithNickname( message.getTo().getResource() );
        if ( recipient == null || recipient.getFmucNode() == null || sender.getUserAddress() == null || sender.getOccupantJID() == null ) {
            Log.trace( "(room: '{}'): Not sending a private message that is not for an occupant known through another node: {}", room.getJID(), message.toXML() );
            return;
        }
        final FMUCFederation federation = federationWith( recipient.getFmucNode() );
        if ( federation == null ) {
            Log.debug( "(room: '{}'): Not sending a private message to '{}': the room has no federation with '{}'.", room.getJID(), recipient.getNickname(), recipient.getFmucNode() );
            return;
        }
        final Message toSend = FMUCStanzas.enrich( message, sender.getUserAddress(), clock.instant(), null );
        toSend.setFrom( sender.getOccupantJID() );
        toSend.setTo( new JID( recipient.getFmucNode().getNode(), recipient.getFmucNode().getDomain(), recipient.getNickname() ) );
        sendVia( federation, toSend );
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
    private void routePrivateMessage( @Nonnull final JID node, @Nonnull final Message message, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        final MUCOccupant sender = occupantThrough( node, parsed.author() );
        if ( sender == null ) {
            dropped( message.getFrom(), message, "Dropping a private message from '{}' for '{}', which the room does not know through that node.", node, parsed.author() );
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
                dropped( message.getFrom(), message, "Refusing a private message from '{}' by '{}': this room lets '{}' send private messages.", node, sender.getUserAddress(), room.getPrivateMessagePolicy() );
                returnPrivateMessage( node, message, PacketError.Condition.forbidden );
                return;
            }
            final Message stripped = withOccupantId( FMUCStanzas.strip( message ), sender );
            stripped.setFrom( sender.getOccupantJID() );
            stripped.setTo( recipient.getOccupantJID() );
            room.deliverFederatedPrivateMessage( stripped, sender, recipient );
            return;
        }
        if ( recipient.getFmucNode().equals( node ) ) {
            dropped( message.getFrom(), message, "Dropping a private message from '{}' for '{}', an occupant known through that same node.", node, recipient.getNickname() );
            return;
        }
        final FMUCFederation other = federationWith( recipient.getFmucNode() );
        if ( other == null ) {
            Log.debug( "(room: '{}'): Not passing on a private message to '{}': the room has no federation with '{}'.", room.getJID(), recipient.getNickname(), recipient.getFmucNode() );
            return;
        }
        final Message toSend = withOccupantId( FMUCStanzas.enrich( message, sender.getUserAddress(), clock.instant(), null ), sender );
        toSend.setFrom( sender.getOccupantJID() );
        toSend.setTo( new JID( recipient.getFmucNode().getNode(), recipient.getFmucNode().getDomain(), recipient.getNickname() ) );
        sendVia( other, toSend );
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
        final FMUCFederation federation = federationWith( node );
        if ( federation != null ) {
            sendVia( federation, error );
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
    private void returnedPrivateMessage( @Nonnull final JID node, @Nonnull final Packet stanza, @Nonnull final FMUCStanzas.Parsed parsed )
    {
        if ( !( stanza instanceof Message ) || parsed.error() != PacketError.Condition.item_not_found || parsed.author() == null || parsed.nickname() == null ) {
            Log.debug( "(room: '{}'): An error returned by '{}' changes nothing: {}", room.getJID(), node, stanza.toXML() );
            return;
        }
        // A node returns only what was sent to one of its own occupants: the nickname it comes from must be held by an
        // occupant known through that node (R44), or anything could be delivered to any local occupant from any name.
        final MUCOccupant returnedBy = occupantWithNickname( parsed.nickname() );
        if ( returnedBy == null || !node.equals( returnedBy.getFmucNode() ) ) {
            dropped( stanza.getFrom(), stanza, "Dropping an error returned by '{}' from '{}', which is not the nickname of an occupant known through that node.", node, parsed.nickname() );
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
                final FMUCFederation other = federationWith( occupant.getFmucNode() );
                if ( other != null ) {
                    final Message error = (Message) stanza.createCopy();
                    error.setFrom( from );
                    error.setTo( new JID( occupant.getFmucNode().getNode(), occupant.getFmucNode().getDomain(), occupant.getNickname() ) );
                    sendVia( other, error );
                }
                return;
            }
        }
        Log.debug( "(room: '{}'): An error returned by '{}' names no occupant that it can be given to: {}", room.getJID(), node, stanza.toXML() );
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
        if ( madeAt.isAfter( now.plus( MAX_CLOCK_AHEAD ) ) ) {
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
        if ( madeAt.isAfter( now.plus( MAX_CLOCK_AHEAD ) ) ) {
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
    private static String textOf( @Nonnull final Message subject )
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
    // Message identity (R28)
    // ================================================================================================================

    /**
     * Fills the memory of messages from the room's history, once: it is kept in memory only, so after a restart (or
     * when FMUC is first used for the room) the messages that the history holds are remembered by the keys they still
     * carry. A message stored before a restart, or before this profile existed, has no identity of its own and is
     * recognised by its second key. Where such a message came from is not known.
     */
    private void ensureMemory()
    {
        if ( state.isMemoryBuilt() ) {
            return;
        }
        state.memoryBuilt();
        for ( final Message stored : room.getHistory( null ) ) {
            if ( stored.getBody() == null ) {
                continue;
            }
            state.rememberMessage( new FMUCState.Remembered( FMUCStanzas.ownStanzaId( stored, room.getJID() ),
                FMUCStanzas.fallbackKey( stored ).orElse( null ), FMUCState.Source.UNKNOWN, null, null, FMUCStanzas.acceptedStamp( stored ) ) );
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
    private FMUCState.Remembered remembered( @Nullable final String originIdOrNull, @Nonnull final Message message )
    {
        ensureMemory();
        return state.findMessage( originIdOrNull, FMUCStanzas.fallbackKey( message ).orElse( null ) );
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
    private void remember( @Nullable final String originIdOrNull, @Nonnull final Message message, @Nullable final JID node, @Nullable final JID author, @Nonnull final Instant acceptedAt )
    {
        ensureMemory();
        state.rememberMessage( new FMUCState.Remembered( originIdOrNull, FMUCStanzas.fallbackKey( message ).orElse( null ),
            node == null ? FMUCState.Source.LOCAL : FMUCState.Source.NODE, node, author, acceptedAt ) );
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
    private String identifyLocalMessage( @Nonnull final Message message, @Nonnull final MUCOccupant sender )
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
    private record HeldMessage( Message message, FMUCState.Remembered remembered, Instant acceptedAt ) {}

    /**
     * Returns the messages in the history of the room, oldest first, with what the room remembers of each.
     *
     * @return the history.
     */
    @Nonnull
    private List<HeldMessage> heldHistory()
    {
        ensureMemory();
        final List<HeldMessage> result = new ArrayList<>();
        for ( final Message stored : room.getHistory( null ) ) {
            if ( stored.getBody() == null ) {
                continue;
            }
            final FMUCState.Remembered remembered = state.findMessage( FMUCStanzas.ownStanzaId( stored, room.getJID() ), FMUCStanzas.fallbackKey( stored ).orElse( null ) );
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
    private List<HeldMessage> historyFor( @Nullable final HistoryRequest request )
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
    private Message toSend( @Nonnull final HeldMessage held, @Nonnull final JID to )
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
     * that it sends back after a join. Each message that the room does not already hold (R28) and whose author may be
     * named (R46) is merged into the room's history in order of its original time, written to the conversation log,
     * announced to plugins and delivered to every local occupant present as a delayed message, by the room; and is
     * passed on with its delay to every other federated node.
     *
     * @param node the bare address of the node that sent the messages.
     * @param received the messages as received, in order of arrival.
     */
    private void acceptHistory( @Nonnull final JID node, @Nonnull final List<Message> received )
    {
        final Instant now = clock.instant();
        final List<AcceptedHistory> accepted = new ArrayList<>();
        for ( final Message message : received ) {
            final FMUCStanzas.Parsed parsed = FMUCStanzas.parse( message, now );
            if ( parsed.kind() != FMUCStanzas.Kind.MESSAGE || !parsed.delayed() ) {
                continue;
            }
            final String identity = parsed.originId();
            if ( remembered( identity, message ) != null ) {
                Log.trace( "(room: '{}'): Dropping a history message from '{}' that the room already holds: {}", room.getJID(), node, message.toXML() );
                continue;
            }
            final String refusal = historyRefusal( node, parsed );
            if ( refusal != null ) {
                dropped( message.getFrom(), message, "Refusing a history message from '{}': {}.", node, refusal );
                continue;
            }
            Instant original = parsed.delayStamp() == null ? now : parsed.delayStamp();
            if ( original.isAfter( now.plus( MAX_CLOCK_AHEAD ) ) ) {
                // As R49 for a subject: a node cannot make its messages the newest of the room's history for good by
                // dating them in the future. Such a message is kept with the time it arrived.
                Log.debug( "(room: '{}'): A history message from '{}' is dated {}, more than {} ahead of this server's clock; it is kept with the time it arrived.", room.getJID(), node, original, MAX_CLOCK_AHEAD );
                original = now;
            }
            // The author of history may have left, so no occupant identifier of this room can be given to it.
            final Message stripped = withOccupantId( FMUCStanzas.strip( message ), null );
            stripped.setFrom( new JID( room.getJID().getNode(), room.getJID().getDomain(), parsed.nickname() ) );
            stripped.setTo( room.getJID() );
            FMUCStanzas.withDelay( stripped, original, room.getJID() );
            FMUCStanzas.setOwnStanzaId( stripped, room.getJID(), identity );
            remember( identity, message, node, parsed.author(), now );
            accepted.add( new AcceptedHistory( stripped, parsed.author(), identity, original ) );
        }
        if ( accepted.isEmpty() ) {
            return;
        }
        // In order of original time; messages of the same time keep their order of arrival.
        accepted.sort( Comparator.comparing( AcceptedHistory::original ) );
        room.mergeHistory( accepted.stream().map( AcceptedHistory::message ).collect( Collectors.toList() ),
            accepted.stream().map( AcceptedHistory::author ).collect( Collectors.toList() ) );
        passOnHistory( node, accepted, now );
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
     * Decides whether a new history message may be accepted from a node (R46): a peer cannot add to the room's
     * permanent record words attributed to an occupant that the room knows locally or through another node, or to a
     * user of a domain that this server hosts.
     *
     * @param node the bare address of the node that sent the message.
     * @param parsed the message as parsed.
     * @return the reason for refusing it, or null when it may be accepted.
     */
    @Nullable
    private String historyRefusal( @Nonnull final JID node, @Nonnull final FMUCStanzas.Parsed parsed )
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
            if ( sameNickname( parsed.nickname(), occupant.getNickname() ) ) {
                return "its nickname is held by an occupant that the room knows other than through that node";
            }
        }
        return null;
    }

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
                sendVia( other, FMUCStanzas.storedMessage( history.message(), room.getJID(), other.getPeer(), history.author(), acceptedAt, history.identity() ) );
            }
        }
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
    private <S extends Packet> S withoutWithheldAddress( @Nonnull final S stanza )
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
     * Sends a stanza to the peer of a federation, when the federation lets it be sent.
     *
     * @param federation the federation.
     * @param stanza the stanza.
     */
    private void sendVia( @Nonnull final FMUCFederation federation, @Nonnull final Packet stanza )
    {
        for ( final FMUCFederation.Action action : federation.stanzaToSend( stanza, clock.instant(), settings.get() ) ) {
            if ( action instanceof FMUCFederation.Send ) {
                send( stanza );
            }
        }
    }

    /**
     * Sends a stanza to another node: puts it in the queue of the room, in order, and has the executor send what the
     * queue holds. Nothing is sent by the thread that holds the room's lock, so that two federated rooms cannot wait
     * for each other's locks, and no caller has to remember to send what was queued.
     *
     * @param stanza the stanza.
     */
    private void send( @Nonnull final Packet stanza )
    {
        local.queue.add( stanza );
        if ( local.flushScheduled.compareAndSet( false, true ) ) {
            try {
                executor.execute( this::flush );
            } catch ( final RejectedExecutionException e ) {
                // The executor is shutting down. The stanza stays queued and is sent by the next flush, if any.
                local.flushScheduled.set( false );
                Log.warn( "(room: '{}'): Could not schedule the sending of FMUC stanzas: the executor is shutting down.", room.getJID() );
            }
        }
    }

    /**
     * Sends every stanza in the queue of the room, in order. Holds the send lock of the room, never its lock.
     *
     * At most one flush is scheduled for a room at a time: the flag is cleared only once the queue was found empty,
     * and a stanza added after that schedules the next flush. A stanza whose sending fails (an exception, or a linkage
     * error from code that a plugin reload left behind) is logged and the next is sent. Should anything else end the
     * flush abnormally, the flag is cleared all the same, so that the next stanza schedules a flush again.
     */
    private void flush()
    {
        synchronized ( local.sendLock ) {
            boolean ended = false;
            try {
                while ( true ) {
                    Packet stanza;
                    while ( ( stanza = local.queue.poll() ) != null ) {
                        try {
                            Log.trace( "(room: '{}'): Sending: {}", room.getJID(), stanza.toXML() );
                            outbox.send( stanza );
                        } catch ( final RuntimeException | LinkageError e ) {
                            Log.warn( "(room: '{}'): An exception occurred while sending an FMUC stanza to '{}'.", room.getJID(), stanza.getTo(), e );
                        }
                    }
                    local.flushScheduled.set( false );
                    // A stanza that was added between the last poll and clearing the flag did not schedule a flush.
                    if ( local.queue.isEmpty() || !local.flushScheduled.compareAndSet( false, true ) ) {
                        ended = true;
                        return;
                    }
                }
            } finally {
                if ( !ended ) {
                    local.flushScheduled.set( false );
                }
            }
        }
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
    private void endInbound( @Nonnull final FMUCFederation inbound, @Nonnull final String cause )
    {
        final JID peer = inbound.getPeer();
        send( FMUCStanzas.endNotice( room.getJID(), peer, true ) );
        state.removeInbound( peer );
        inbound.ended( cause, false, false, clock.instant(), settings.get() );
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
            federation.ended( FMUCCause.ENDED_BY_JOINING_ROOM, false, false, now, settings.get() );
            Log.info( "(room: '{}'): The room '{}' ended its federation with this room.", room.getJID(), peer );
            removeOccupantsThrough( peer, null );
            return;
        }
        final boolean retry = !contributedTo( peer ).isEmpty();
        federation.ended( FMUCCause.ENDED_BY_JOINED_ROOM, retry, retry, now, settings.get() );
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
    private void endAll( @Nonnull final String cause )
    {
        final Instant now = clock.instant();
        final Set<JID> peers = new HashSet<>();
        for ( final FMUCFederation inbound : new ArrayList<>( state.getInbound() ) ) {
            if ( inbound.getPhase() != FMUCFederation.Phase.NOT_FEDERATED ) {
                send( FMUCStanzas.endNotice( room.getJID(), inbound.getPeer(), true ) );
                Log.info( "(room: '{}'): Ended the federation with '{}': {}.", room.getJID(), inbound.getPeer(), cause );
            }
            inbound.ended( cause, false, false, now, settings.get() );
            state.removeInbound( inbound.getPeer() );
            peers.add( inbound.getPeer() );
        }
        final FMUCFederation outbound = state.getOutbound();
        if ( outbound != null ) {
            final JID peer = outbound.getPeer();
            final FMUCFederation.Phase phase = outbound.getPhase();
            if ( phase == FMUCFederation.Phase.FEDERATED ) {
                for ( final MUCOccupant occupant : contributedTo( peer ) ) {
                    send( FMUCStanzas.leave( occupant.getOccupantJID(), new JID( peer.getNode(), peer.getDomain(), occupant.getNickname() ), occupant.getUserAddress(), now ) );
                }
            }
            if ( phase != FMUCFederation.Phase.NOT_FEDERATED ) {
                send( FMUCStanzas.endNotice( room.getJID(), peer, false ) );
                Log.info( "(room: '{}'): Ended the federation with '{}': {}.", room.getJID(), peer, cause );
            }
            outbound.ended( cause, false, false, now, settings.get() );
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
    private void removeOccupantsThrough( @Nonnull final JID node, @Nullable final Integer statusCode )
    {
        for ( final MUCOccupant occupant : occupantsThrough( node ) ) {
            try {
                removeRemote( occupant, statusCode );
            } catch ( final RuntimeException e ) {
                Log.warn( "(room: '{}'): Could not remove occupant '{}', known through '{}'.", room.getJID(), occupant.getNickname(), node, e );
            }
        }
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
        if ( !room.isFederationEnabled() || !FMUC_ENABLED.getValue() ) {
            local.clusteringWarned = false;
            return false;
        }
        if ( room.isClusteringStarted() ) {
            // R81: FMUC keeps its state on one server, so it stays off while clustering is started.
            if ( !local.clusteringWarned ) {
                local.clusteringWarned = true;
                Log.warn( "(room: '{}'): Federation is switched on for this room, but stays off while clustering is started on this server: federated group chat (FMUC) does not support clustering.", room.getJID() );
            }
            return false;
        }
        local.clusteringWarned = false;
        return true;
    }

    /**
     * Has the coordinator forget the room's state when FMUC is switched off for the server or for the room, once its
     * federations are ended, so that a room that does not federate keeps no state (R1). A room that clustering alone
     * keeps from federating (R81) keeps its state, which is then empty, so that the warning about it is logged once.
     */
    private void forgetWhenSwitchedOff()
    {
        if ( !room.isFederationEnabled() || !FMUC_ENABLED.getValue() ) {
            forget.run();
        }
    }

    /**
     * Returns the reason to give for ending the federations of the room because it may no longer federate.
     *
     * @return the reason: clustering (R81), or federation switched off.
     */
    @Nonnull
    private String switchedOffCause()
    {
        return isStoppedByClustering() ? FMUCCause.CLUSTERING : FMUCCause.SWITCHED_OFF;
    }

    /**
     * Returns whether federation is switched on for the server and the room, and kept off only because clustering is
     * started on this server (R81).
     *
     * @return true when clustering alone stops the room federating.
     */
    private boolean isStoppedByClustering()
    {
        return room.isFederationEnabled() && FMUC_ENABLED.getValue() && room.isClusteringStarted();
    }

    /**
     * Returns whether an address is on a domain that this server hosts: its own XMPP domain, or the domain of one of
     * its components (such as a conference service, whose occupant addresses name the users of its rooms). A node may
     * not announce such an address (R44), nor attribute history to it (R46).
     *
     * @param address an address that a node sent.
     * @return true when the address belongs to this server.
     */
    private static boolean isOfThisServer( @Nonnull final JID address )
    {
        final XMPPServer server = XMPPServer.getInstance();
        return server.isLocal( address ) || server.matchesComponent( address );
    }

    /**
     * Compares two nicknames as the room does: without regard to case (XEP-0045, and MUCRoom when it checks whether a
     * nickname is in use).
     *
     * @param one a nickname, or null.
     * @param other another nickname, or null.
     * @return true when both are given and equal, ignoring case.
     */
    private static boolean sameNickname( @Nullable final String one, @Nullable final String other )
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
     * Registers the room with the ticker of its service while any of its federations has a deadline, and deregisters it
     * when none has.
     */
    private void updateTicker()
    {
        final FMUCTicker t = ticker.get();
        if ( t == null ) {
            return;
        }
        if ( hasDeadlines() ) {
            t.register( room.getJID() );
        } else {
            t.deregister( room.getJID() );
        }
    }

    // ================================================================================================================
    // Static helpers and read-only views, kept for callers outside this class
    // ================================================================================================================

    /**
     * Removes FMUC child elements from the stanza, if such an element exists.
     *
     * @param stanza The stanza from which an FMUC child element is to be removed.
     * @param <S> Type of stanza
     * @return A copy of the stanza, without FMUC child element.
     */
    public static <S extends Packet> S createCopyWithoutFMUC( S stanza )
    {
        return FMUCStanzas.strip( stanza );
    }

    /**
     * Parses the JID from an FMUC stanza.
     *
     * More specifically, this method returns the JID representation of the 'from' attribute value of the 'fmuc' child
     * element in the stanza. A runtime exception is thrown when no such value exists, or when that value is not a
     * valid JID.
     *
     * @param stanza An FMUC stanza
     * @return A JID.
     * @throws RuntimeException when no valid JID value is found in the 'from' attribute of the FMUC child element.
     */
    public static JID getFMUCFromJID( @Nonnull final Packet stanza )
    {
        return FMUCStanzas.getFMUCFromJID( stanza );
    }

    public static boolean isSubject( @Nonnull final Packet stanza )
    {
        return FMUCStanzas.isSubject( stanza );
    }

    public static boolean isFMUCReject( @Nonnull final Packet stanza )
    {
        return FMUCStanzas.isFMUCReject( stanza );
    }

    public static boolean isFMUCJoinRequest( @Nonnull Packet stanza )
    {
        return FMUCStanzas.isFMUCJoinRequest( stanza );
    }

    /**
     * Returns a read-only view of the federation with the room that this room joins, when it is Federated.
     *
     * @return the view, or null when the room is not federated with the room that it joins.
     * @deprecated A read-only view of state that is no longer held in this form, kept for one minor release.
     */
    @Deprecated(forRemoval = true, since = "5.2.0") // Remove in or after Openfire 5.3.0
    public OutboundJoin getOutboundJoin() {
        synchronized ( state ) {
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound == null || outbound.getPhase() != FMUCFederation.Phase.FEDERATED ) {
                return null;
            }
            final FMUCMode mode = room.getOutboundMode() == null ? FMUCMode.MasterMaster : room.getOutboundMode();
            return new OutboundJoin( outbound.getPeer(), mode, addressesThrough( outbound.getPeer() ) );
        }
    }

    /**
     * Returns a read-only view of the join with the room that this room joins, while that join is in progress.
     *
     * @return the view, or null when no join is in progress.
     * @deprecated A read-only view of state that is no longer held in this form, kept for one minor release.
     */
    @Deprecated(forRemoval = true, since = "5.2.0") // Remove in or after Openfire 5.3.0
    public OutboundJoinProgress getOutboundJoinProgress() {
        synchronized ( state ) {
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound == null || outbound.getPhase() != FMUCFederation.Phase.JOINING ) {
                return null;
            }
            return new OutboundJoinProgress( outbound.getPeer(), CompletableFuture.completedFuture( Collections.emptyList() ) );
        }
    }

    /**
     * Returns read-only views of the federations with the rooms that joined this room.
     *
     * @return the views.
     * @deprecated A read-only view of state that is no longer held in this form, kept for one minor release.
     */
    @Deprecated(forRemoval = true, since = "5.2.0") // Remove in or after Openfire 5.3.0
    public Collection<InboundJoin> getInboundJoins() {
        synchronized ( state ) {
            final List<InboundJoin> result = new ArrayList<>();
            for ( final FMUCFederation inbound : state.getInbound() ) {
                if ( inbound.getPhase() == FMUCFederation.Phase.FEDERATED ) {
                    result.add( new InboundJoin( inbound.getPeer(), addressesThrough( inbound.getPeer() ) ) );
                }
            }
            return result;
        }
    }

    private Set<JID> addressesThrough( @Nonnull final JID node )
    {
        return occupantsThrough( node ).stream().map( MUCOccupant::getUserAddress ).collect( Collectors.toSet() );
    }

    /**
     * Ends a join that is in progress with the room that this room joins, as an administrator's stop does: the peer is
     * sent an end notice and the room tries again after the retry interval.
     */
    public void abortOutboundJoinProgress()
    {
        synchronized ( state ) {
            if ( !isEnabled() ) {
                return;
            }
            final FMUCFederation outbound = state.getOutbound();
            if ( outbound != null && outbound.getPhase() == FMUCFederation.Phase.JOINING ) {
                endOutbound( outbound, FMUCCause.STOPPED_BY_ADMINISTRATOR, true );
            }
            updateTicker();
        }
    }

    /**
     * A read-only view of a federation with another room.
     */
    abstract static class RemoteFMUCNode implements Serializable
    {
        private final JID peer;

        /**
         * The real addresses of the occupants of the room that are known through this node.
         */
        protected final Set<JID> occupants;

        RemoteFMUCNode( @Nonnull final JID peer, @Nonnull final Set<JID> occupants ) {
            this.peer = peer.asBareJID();
            this.occupants = Collections.unmodifiableSet( new HashSet<>( occupants ) );
        }

        public JID getPeer() {
            return peer;
        }

        public boolean wantsStanzasSentBy( @Nonnull final MUCOccupant sender ) {
            return !peer.equals( sender.getFmucNode() );
        }

        public Set<JID> getOccupants() {
            return occupants;
        }
    }

    /**
     * A read-only view of a federation with a room that joined this room.
     *
     * @deprecated A read-only view of state that is no longer held in this form, kept for one minor release.
     */
    @Deprecated(forRemoval = true, since = "5.2.0") // Remove in or after Openfire 5.3.0
    public static class InboundJoin extends RemoteFMUCNode
    {
        public InboundJoin( @Nonnull final JID peer )
        {
            this( peer, Collections.emptySet() );
        }

        InboundJoin( @Nonnull final JID peer, @Nonnull final Set<JID> occupants )
        {
            super( peer, occupants );
        }
    }

    /**
     * A read-only view of the configuration of the federation with the room that this room joins.
     *
     * @deprecated A read-only view of state that is no longer held in this form, kept for one minor release.
     */
    @Deprecated(forRemoval = true, since = "5.2.0") // Remove in or after Openfire 5.3.0
    public static class OutboundJoinConfiguration
    {
        private final FMUCMode mode;
        private final JID peer;

        public OutboundJoinConfiguration( @Nonnull final JID peer, @Nonnull final FMUCMode mode ) {
            this.mode = mode;
            this.peer = peer;
        }

        public FMUCMode getMode()
        {
            return mode;
        }

        public JID getPeer()
        {
            return peer;
        }

        @Override
        public boolean equals( final Object o )
        {
            if ( this == o ) { return true; }
            if ( o == null || getClass() != o.getClass() ) { return false; }
            final OutboundJoinConfiguration that = (OutboundJoinConfiguration) o;
            return mode == that.mode &&
                peer.equals(that.peer);
        }

        @Override
        public int hashCode()
        {
            return Objects.hash(mode, peer);
        }

        @Override
        public String toString()
        {
            return "OutboundJoinConfiguration{" +
                "peer=" + peer +
                ", mode=" + mode +
                '}';
        }
    }

    /**
     * A read-only view of the federation with the room that this room joins.
     *
     * @deprecated A read-only view of state that is no longer held in this form, kept for one minor release.
     */
    @Deprecated(forRemoval = true, since = "5.2.0") // Remove in or after Openfire 5.3.0
    public static class OutboundJoin extends RemoteFMUCNode
    {
        private final FMUCMode mode;

        public OutboundJoin( @Nonnull OutboundJoinConfiguration configuration ) {
            this( configuration.getPeer(), configuration.getMode() );
        }

        public OutboundJoin( @Nonnull final JID peer, @Nonnull final FMUCMode mode ) {
            this( peer, mode, Collections.emptySet() );
        }

        OutboundJoin( @Nonnull final JID peer, @Nonnull final FMUCMode mode, @Nonnull final Set<JID> occupants ) {
            super( peer, occupants );
            this.mode = mode;
        }

        public FMUCMode getMode()
        {
            return mode;
        }

        public OutboundJoinConfiguration getConfiguration() {
            return new OutboundJoinConfiguration(getPeer(), getMode() );
        }
    }

    /**
     * A read-only view of a join with the room that this room joins, while that join is in progress.
     *
     * @deprecated A read-only view of state that is no longer held in this form, kept for one minor release.
     */
    @Deprecated(forRemoval = true, since = "5.2.0") // Remove in or after Openfire 5.3.0
    public static class OutboundJoinProgress implements Serializable
    {
        private final JID peer;
        private final transient CompletableFuture<List<Packet>> callback;

        public OutboundJoinProgress( @Nonnull final JID peer, @Nonnull final CompletableFuture<List<Packet>> callback )
        {
            this.peer = peer.asBareJID();
            this.callback = callback;
        }

        public JID getPeer() {
            return peer;
        }

        public CompletableFuture<List<Packet>> getCallback() {
            return callback;
        }

        public List<Packet> getResponses() {
            return Collections.emptyList();
        }

        public boolean isJoinComplete() {
            return false;
        }

        public boolean isRejected() {
            return false;
        }

        public String getRejectionMessage()
        {
            throw new IllegalStateException( "Cannot get rejection message, as rejection did not occur." );
        }

        public boolean isSuccessful() {
            return false;
        }
    }
}
