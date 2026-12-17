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

import org.jivesoftware.openfire.Connection;
import org.jivesoftware.openfire.SessionManager;
import org.jivesoftware.openfire.ConnectionCloseListener;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.event.ServerSessionEventDispatcher;
import org.jivesoftware.openfire.event.ServerSessionEventListener;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.session.DomainPair;
import org.jivesoftware.openfire.session.LocalIncomingServerSession;
import org.jivesoftware.openfire.session.LocalOutgoingServerSession;
import org.jivesoftware.openfire.session.LocalServerSession;
import org.jivesoftware.openfire.session.Session;
import org.jivesoftware.openfire.streammanagement.RequestingStreamManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.Lock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Tells the FMUC handlers of the rooms of one service that a server-to-server session closed, so that a Federated
 * federation with a room on a domain that the session served probes the link at once rather than waiting for its probe interval, and reports the state of
 * the outgoing session from the service to a peer server, so that the rooms can hold their deadlines while Stream
 * Management can still resume it, for at most the resumption hold.
 *
 * Openfire announces every server session that it authenticates (ServerSessionEventDispatcher): each outgoing session
 * when a domain pair is authenticated on it, and each incoming session when the peer's server authenticated a domain
 * with dialback, or once the stream that it restarts after SASL authentication is established. It reports each
 * announced session as destroyed once, when it ends, whichever way it ends, including a session that Stream
 * Management detached and that ends without being resumed. Detaching a session and resuming it are not announced.
 *
 * The rooms are told whether a session ended or only lost its connection. What a room sent over an outgoing session
 * that ended, and that the peer has not confirmed, may be lost with it, so the room's federation is interrupted and
 * repaired by a join; a connection that closed may be replaced by Stream Management, which then delivers what it
 * holds. A session that this class closed because a probe went unanswered has ended as soon as it is closed.
 *
 * A close is therefore seen in two ways. Every announced session is reported as destroyed when it ends. And this class
 * registers a close listener on the connection of every announced session, whether or not FMUC is switched on at that
 * moment, so that the close of a connection is seen also when the session is detached rather than ended: this is how
 * the room probes at once when an outgoing session that Stream Management can resume loses its connection. A
 * connection that Openfire opens to resume an outgoing session is not announced, so its close is not seen this way;
 * the rooms find that session detached when they read its state on their next tick.
 *
 * The state of an outgoing session is read from the outgoing sessions that Openfire announced on this server, which
 * this class keeps from their announcement until they are reported as destroyed: whether the session is detached (or
 * being resumed, which leaves it without a connection), and how much longer Openfire keeps it while detached.
 *
 * When a room's probe goes unanswered for the probe timeout, this class closes the outgoing session to the peer's
 * domain that the probe went over, if it has a connection, so that the room starts again on a new connection rather than waiting behind a stalled one.
 * It remembers when it last did so for each domain, so that the probes of several rooms that went over one session
 * close it once, and it tells the rooms of that close as such: a probe that went over the closed connection is sent
 * again at once. The close is dated when the session is seen to have closed, which is when its connection takes
 * nothing more, and not when the close was asked for: the executor closes the session some time later, and what a
 * room hands over in between is still written to the stalled connection. Incoming sessions are left alone: the peer's server closes its own outgoing session when its probe
 * goes unanswered. The session is closed by the executor, some time after it was found to have a connection. Should
 * that connection break in between, Stream Management can have detached the session, which then has no connection to
 * close: it is ended instead, as when its detach timeout passes, so that it does not hold what is sent to the peer's
 * server until then.
 *
 * With FMUC switched off for the server, a close is ignored before anything is read from the session.
 *
 * The rooms are not acted on by the thread that closes the connection, which is the connection's I/O thread: the work
 * is handed to an executor, and the close listener returns at once. Only rooms that are in memory, have a deadline and
 * have a federation with a room on a domain that the session served are looked at: a room with a Federated federation
 * always has a deadline, as its link is probed when idle, so it is registered with the ticker of the service
 * (FMUCTicker), with the domains of its peers. A session that served no domain on which a room of the service has a
 * peer is therefore ignored by the thread that reports its close: nothing is handed to the executor, no lock is taken
 * and no handler is built, however many rooms of the service are federated and however often sessions of other
 * domains open and close. No room is loaded from the database. Each room is handled as the other FMUC entry points of
 * the service handle it: its lock is taken, the room is looked up in memory, its handler is called, and a change is
 * made visible to the cluster before the lock is released. The probe itself is only queued while the lock is held; it
 * is sent by the sender of the service.
 *
 * The FMUC coordinator of the service (FMUCServiceCoordinator) creates this listener, starts it when the service is
 * initialised and stops it when the service shuts down.
 *
 * @author Matthew Vivian
 */
final class FederationServerSessionListener implements ServerSessionEventListener, FMUCLinkCloseSource
{
    private static final Logger Log = LoggerFactory.getLogger(FederationServerSessionListener.class);

    private final String serviceDomain;
    private final Function<Collection<String>, Collection<JID>> roomsWithPeerOn;
    private final Function<String, Lock> lockOfRoom;
    private final Function<String, MUCRoom> roomInMemory;
    private final Function<MUCRoom, FMUCHandler> handlerOfRoom;
    private final Consumer<MUCRoom> sync;
    private final Executor executor;
    private final Clock clock;

    /**
     * Ends an outgoing session that Stream Management detached, as when its detach timeout passes.
     */
    private final Consumer<LocalOutgoingServerSession> endDetached;

    /**
     * Returns the outgoing sessions of this server that carry what the service sends and that exist already.
     */
    private final Supplier<Collection<LocalOutgoingServerSession>> existingSessions;

    /**
     * The connections on which the close listener is registered, so that a session that is announced again does not
     * register it twice. Weakly held: a closed connection is forgotten once nothing else refers to it.
     */
    private final Set<Connection> registered = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    /**
     * The outgoing sessions of this server that Openfire announced and has not reported as destroyed, whose state
     * {@link #outgoingSessionTo(String)} reads. Weakly held, so that a session whose end was not reported is forgotten
     * once nothing else refers to it.
     */
    private final Set<LocalOutgoingServerSession> outgoingSessions = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    /**
     * For each peer server's domain (in lower case), the latest time at which an outgoing session to it was asked to
     * be closed because a probe went unanswered, or was seen to have closed after that. A probe that was handed over
     * no later went over a session that was closed, or was being closed. Its own monitor guards it, and
     * {@link #closedForStall} with it.
     */
    private final Map<String, Instant> stalledCloses = new HashMap<>();

    /**
     * The outgoing sessions that are being closed, or were closed, because a probe went unanswered, so that the rooms
     * are told of their close as such. Weakly held. Guarded by the monitor of {@link #stalledCloses}.
     */
    private final Map<LocalOutgoingServerSession, StallClose> closedForStall = new WeakHashMap<>();

    /**
     * The close of an outgoing session because a probe went unanswered.
     */
    private static final class StallClose
    {
        /**
         * When the session was first seen to have closed, or null while it has not been: what was handed over for
         * sending no later than this may have been written to its connection.
         */
        private Instant closedAt;
    }

    /**
     * True once the service shut down: a connection that closes later is ignored.
     */
    private volatile boolean stopped;

    /**
     * Registered on the connection of each announced server session, with the session as its handback (so that it
     * follows the session when the connection is given to a resumed session).
     */
    private final ConnectionCloseListener closeListener = new ConnectionCloseListener()
    {
        @Override
        public CompletableFuture<Void> onConnectionClosing(@Nullable final Object handback) {
            if (handback instanceof Session session) {
                closed(session, false);
            }
            return CompletableFuture.completedFuture(null);
        }
    };

    /**
     * Creates a listener for the rooms of one service.
     *
     * @param serviceDomain the domain of the service, for example conference.example.org.
     * @param roomsWithPeerOn given the domains that a session served, returns the bare addresses of the rooms that
     *                        have an FMUC deadline and a federation with a room on one of them, without taking a lock.
     * @param lockOfRoom returns the lock of a room of the service, by name.
     * @param roomInMemory returns a room of the service that is in memory, by name, or null; never loads one.
     * @param handlerOfRoom returns an FMUC handler for a room of the service.
     * @param sync makes the changes to a room visible to other cluster nodes.
     * @param executor runs the work on the rooms, away from the thread that reports the close.
     * @param clock the source of the current time, which is the one that the handlers of the rooms read.
     */
    FederationServerSessionListener(@Nonnull final String serviceDomain,
                                    @Nonnull final Function<Collection<String>, Collection<JID>> roomsWithPeerOn,
                                    @Nonnull final Function<String, Lock> lockOfRoom,
                                    @Nonnull final Function<String, MUCRoom> roomInMemory,
                                    @Nonnull final Function<MUCRoom, FMUCHandler> handlerOfRoom,
                                    @Nonnull final Consumer<MUCRoom> sync,
                                    @Nonnull final Executor executor,
                                    @Nonnull final Clock clock)
    {
        this(serviceDomain, roomsWithPeerOn, lockOfRoom, roomInMemory, handlerOfRoom, sync, executor, clock,
            session -> XMPPServer.getInstance().getSessionManager().terminateDetached(session),
            () -> outgoingSessionsOfThisServerFrom(serviceDomain));
    }

    /**
     * Creates a listener for the rooms of one service, as
     * {@link #FederationServerSessionListener(String, Function, Function, Function, Function, Consumer, Executor, Clock)}
     * does, that ends a detached session through the given function, which allows it to be used without a running
     * server.
     *
     * @param serviceDomain the domain of the service, for example conference.example.org.
     * @param roomsWithPeerOn given the domains that a session served, returns the bare addresses of the rooms that
     *                        have an FMUC deadline and a federation with a room on one of them, without taking a lock.
     * @param lockOfRoom returns the lock of a room of the service, by name.
     * @param roomInMemory returns a room of the service that is in memory, by name, or null; never loads one.
     * @param handlerOfRoom returns an FMUC handler for a room of the service.
     * @param sync makes the changes to a room visible to other cluster nodes.
     * @param executor runs the work on the rooms, away from the thread that reports the close.
     * @param clock the source of the current time, which is the one that the handlers of the rooms read.
     * @param endDetached ends an outgoing session that Stream Management detached, as when its detach timeout passes.
     * @param existingSessions returns the outgoing sessions of this server that carry what the service sends and that
     *                         exist when the listener starts.
     */
    FederationServerSessionListener(@Nonnull final String serviceDomain,
                                    @Nonnull final Function<Collection<String>, Collection<JID>> roomsWithPeerOn,
                                    @Nonnull final Function<String, Lock> lockOfRoom,
                                    @Nonnull final Function<String, MUCRoom> roomInMemory,
                                    @Nonnull final Function<MUCRoom, FMUCHandler> handlerOfRoom,
                                    @Nonnull final Consumer<MUCRoom> sync,
                                    @Nonnull final Executor executor,
                                    @Nonnull final Clock clock,
                                    @Nonnull final Consumer<LocalOutgoingServerSession> endDetached,
                                    @Nonnull final Supplier<Collection<LocalOutgoingServerSession>> existingSessions)
    {
        this.endDetached = endDetached;
        this.existingSessions = existingSessions;
        this.clock = clock;
        this.serviceDomain = serviceDomain;
        this.roomsWithPeerOn = roomsWithPeerOn;
        this.lockOfRoom = lockOfRoom;
        this.roomInMemory = roomInMemory;
        this.handlerOfRoom = handlerOfRoom;
        this.sync = sync;
        this.executor = executor;
    }

    /**
     * Starts listening for the server sessions that Openfire announces, and takes note of the outgoing sessions that
     * carry what the service sends and that exist already.
     */
    @Override
    public void start() {
        stopped = false;
        ServerSessionEventDispatcher.addListener(this);
        // Sessions are announced when a domain pair is authenticated on them. One that carries what the service sends
        // can exist already, when the service is created again while the server runs: it is not announced again, and
        // would otherwise be neither reported (R90) nor closed when a probe over it goes unanswered (R91).
        try {
            for (final LocalOutgoingServerSession session : existingSessions.get()) {
                sessionCreated(session);
            }
        } catch (final RuntimeException e) {
            Log.warn("Could not read the outgoing server-to-server sessions of service '{}' that exist already. They are known once they are announced again.", serviceDomain, e);
        }
    }

    /**
     * Returns the outgoing sessions of this server that carry what a service sends, as Openfire's routes give them. A
     * session of another cluster node is left out.
     */
    @Nonnull
    private static Collection<LocalOutgoingServerSession> outgoingSessionsOfThisServerFrom(@Nonnull final String serviceDomain) {
        final List<LocalOutgoingServerSession> result = new ArrayList<>();
        final XMPPServer server = XMPPServer.getInstance();
        final SessionManager sessionManager = server == null ? null : server.getSessionManager();
        if (sessionManager == null) {
            return result;
        }
        final Collection<DomainPair> pairs = sessionManager.getOutgoingDomainPairs();
        if (pairs == null) {
            return result;
        }
        for (final DomainPair pair : pairs) {
            if (serviceDomain.equals(pair.getLocal()) && sessionManager.getOutgoingServerSession(pair) instanceof LocalOutgoingServerSession session && !result.contains(session)) {
                result.add(session);
            }
        }
        return result;
    }

    /**
     * Stops acting on closes: the service shut down. The close listeners already registered on connections stay until
     * those close, and do nothing.
     */
    @Override
    public void stop() {
        ServerSessionEventDispatcher.removeListener(this);
        stopped = true;
    }

    /**
     * Keeps an outgoing session, so that its state can be read, and registers the close listener on the connection of
     * the session, once per connection, whether or not FMUC is switched on. When the connection is already closed, the
     * listener runs at once on this thread, and only hands the work on the rooms to the executor.
     *
     * @param session a server session that was created, or reused for a further domain pair.
     */
    @Override
    public void sessionCreated(final Session session) {
        if (stopped || !(session instanceof LocalServerSession serverSession)) {
            return;
        }
        if (session instanceof LocalOutgoingServerSession outgoing) {
            outgoingSessions.add(outgoing);
        }
        final Connection connection = serverSession.getConnection();
        if (connection == null || !registered.add(connection)) {
            return;
        }
        connection.registerCloseListener(closeListener, session);
    }

    /**
     * Forgets an outgoing session, and acts on the session as on a close.
     *
     * @param session a server session that ended.
     */
    @Override
    public void sessionDestroyed(final Session session) {
        if (session instanceof LocalOutgoingServerSession outgoing) {
            outgoingSessions.remove(outgoing);
        }
        closed(session, true);
        if (session instanceof LocalOutgoingServerSession outgoing) {
            synchronized (stalledCloses) {
                closedForStall.remove(outgoing);
            }
        }
    }

    @Nonnull
    @Override
    public SessionState outgoingSessionTo(@Nonnull final String peerDomain) {
        final List<LocalOutgoingServerSession> sessions;
        synchronized (outgoingSessions) {
            sessions = new ArrayList<>(outgoingSessions);
        }
        SessionState best = SessionState.NONE;
        for (final LocalOutgoingServerSession session : sessions) {
            if (!carries(session, peerDomain)) {
                continue;
            }
            final SessionState state = stateOf(session);
            // Should more than one session carry the pair, the one that holds least wins: the states are declared in that order.
            if (state.ordinal() < best.ordinal()) {
                best = state;
            }
        }
        return best;
    }

    @Override
    public boolean closeStalledOutgoingSession(@Nonnull final String peerDomain, @Nonnull final Instant probeSentAt, @Nonnull final Instant now) {
        if (stopped) {
            return false;
        }
        final Map<LocalOutgoingServerSession, Connection> stalled = new LinkedHashMap<>();
        synchronized (stalledCloses) {
            final String key = peerDomain.toLowerCase(Locale.ROOT);
            final Instant last = stalledCloses.get(key);
            if (last != null && !last.isBefore(probeSentAt)) {
                // The probe went over the session that was closed then, or over one that was being closed.
                return false;
            }
            final List<LocalOutgoingServerSession> sessions;
            synchronized (outgoingSessions) {
                sessions = new ArrayList<>(outgoingSessions);
            }
            for (final LocalOutgoingServerSession session : sessions) {
                // A detached session has no connection to stall, and closing it would discard what it holds for its
                // resumption. A session that is already being closed for a stall is not closed a second time.
                if (carries(session, peerDomain) && stateOf(session) == SessionState.ATTACHED && !closedForStall.containsKey(session)) {
                    // The connection that stalled is remembered: the session can have another by the time it is closed.
                    stalled.put(session, session.getConnection());
                }
            }
            if (stalled.isEmpty()) {
                return false;
            }
            stalledCloses.merge(key, now, FederationServerSessionListener::later);
            for (final LocalOutgoingServerSession session : stalled.keySet()) {
                closedForStall.put(session, new StallClose());
            }
        }
        for (final Map.Entry<LocalOutgoingServerSession, Connection> entry : stalled.entrySet()) {
            final LocalOutgoingServerSession session = entry.getKey();
            final Connection stalledConnection = entry.getValue();
            Log.info("Closing the outgoing server-to-server session from '{}' to '{}' (stream {}): a probe sent over it at {} went unanswered for the probe timeout. What is sent to '{}' next opens a new connection.", serviceDomain, peerDomain, session.getStreamID(), probeSentAt, peerDomain);
            try {
                executor.execute(() -> close(session, stalledConnection));
            } catch (final RuntimeException e) {
                Log.warn("Could not close the outgoing server-to-server session from '{}' to '{}'.", serviceDomain, peerDomain, e);
            }
        }
        return true;
    }

    /**
     * Closes a session, away from the thread of the room that asked for it. With Stream Management, its stream is
     * abandoned first: the close ends the stream rather than detaching the session, and what the peer did not
     * acknowledge is not sent again over a new connection, as the stalled connection can still deliver it, and a peer
     * that does not recognise a repeat (one that follows only the published XEP) would show it twice.
     *
     * The session had a connection when the room asked for the close, under its lock; this runs later. A connection
     * that broke in between can have had its close listener detach the session, before the stream was abandoned. A
     * detached session has no connection to close, and its abandoned stream cannot be resumed, so it would hold what
     * is sent to the peer's server until its detach timeout passes. It is ended now instead, whether it is found
     * detached after the close or is detached by a close listener that was already running (as
     * StreamManager#closeForExceedingMaximum and SessionManager#closeWithoutResumption do). Ending it reports it as
     * destroyed, which tells the rooms.
     *
     * A session that was resumed over another connection in between is left alone: the connection that stalled is
     * gone, and the one that replaced it has not been found to stall. It is no longer taken as being closed, so that a
     * later probe that goes unanswered can have it closed.
     *
     * Nothing is closed once the service shut down: the executor may then run this on the thread that asked for the
     * close, which holds the lock of a room.
     *
     * @param session the session to close.
     * @param stalledConnection the connection that the session had when the room asked for the close, or null when it
     * is not known.
     */
    private void close(@Nonnull final LocalOutgoingServerSession session, @Nullable final Connection stalledConnection) {
        if (stopped) {
            Log.debug("Not closing the outgoing server-to-server session from '{}' (stream {}): the service shut down.", serviceDomain, session.getStreamID());
            return;
        }
        try {
            final Connection current = session.getConnection();
            if (stalledConnection != null && current != null && current != stalledConnection) {
                Log.debug("Not closing the outgoing server-to-server session from '{}' (stream {}): it was resumed over another connection than the one that stalled.", serviceDomain, session.getStreamID());
                synchronized (stalledCloses) {
                    closedForStall.remove(session);
                }
                return;
            }
            final RequestingStreamManager streamManager = session.getStreamManager();
            if (streamManager != null) {
                streamManager.abandon();
            }
            final Connection connection = session.getConnection();
            session.close();
            // The connection takes nothing more from here on, whenever its close is reported: on a connection that
            // has stopped moving, the end of the stream can wait to be written, and the report with it.
            closedForStallAt(session);
            if (session.isDetached()) {
                endDetached(session);
            } else if (connection != null) {
                connection.getCloseFuture().thenRun(() -> {
                    if (session.isDetached()) {
                        try {
                            executor.execute(() -> endDetached(session));
                        } catch (final RuntimeException e) {
                            Log.warn("Could not end the detached outgoing server-to-server session from '{}' (stream {}).", serviceDomain, session.getStreamID(), e);
                        }
                    }
                });
            }
        } catch (final RuntimeException e) {
            Log.warn("An exception occurred while closing the outgoing server-to-server session from '{}' (stream {}).", serviceDomain, session.getStreamID(), e);
        }
    }

    /**
     * Returns when a session that this listener closes because a probe went unanswered was seen to have closed, or
     * null for a session that closes for any other reason. Its close is dated once, for every notice of it, when this
     * listener has closed it or at the first notice of its close, whichever comes first: by then its connection takes
     * nothing more (a connection is marked as closed before its close
     * listeners are told, and a session that ended has lost its routes), so that whatever a room handed over for
     * sending later did not go over it, and whatever it handed over earlier may have. The time at which the close was
     * asked for does not say that: the executor closes the session later, and what the rooms hand over in between is
     * still written to the stalled connection.
     */
    @Nullable
    private Instant closedForStallAt(@Nonnull final LocalOutgoingServerSession session) {
        synchronized (stalledCloses) {
            final StallClose close = closedForStall.get(session);
            if (close == null) {
                return null;
            }
            if (close.closedAt == null) {
                close.closedAt = clock.instant();
                for (final DomainPair pair : session.getOutgoingDomainPairs()) {
                    if (serviceDomain.equals(pair.getLocal())) {
                        // A probe handed over by now went over the session that closed, not over what replaces it.
                        stalledCloses.merge(pair.getRemote().toLowerCase(Locale.ROOT), close.closedAt, FederationServerSessionListener::later);
                    }
                }
            }
            return close.closedAt;
        }
    }

    @Nonnull
    private static Instant later(@Nonnull final Instant one, @Nonnull final Instant other) {
        return one.isAfter(other) ? one : other;
    }

    /**
     * Ends a session that was to be closed because a probe went unanswered, and that Stream Management detached
     * instead. Does nothing once the service shut down.
     */
    private void endDetached(@Nonnull final LocalOutgoingServerSession session) {
        if (stopped) {
            return;
        }
        Log.debug("Ending the outgoing server-to-server session from '{}' (stream {}): it was detached before it could be closed, and its stream is abandoned.", serviceDomain, session.getStreamID());
        try {
            endDetached.accept(session);
        } catch (final RuntimeException e) {
            Log.warn("An exception occurred while ending the detached outgoing server-to-server session from '{}' (stream {}).", serviceDomain, session.getStreamID(), e);
        }
    }

    /**
     * Returns whether an outgoing session carries the stanzas from this service to a peer server's domain.
     */
    private boolean carries(@Nonnull final LocalOutgoingServerSession session, @Nonnull final String peerDomain) {
        for (final DomainPair pair : session.getOutgoingDomainPairs()) {
            if (serviceDomain.equals(pair.getLocal()) && peerDomain.equalsIgnoreCase(pair.getRemote())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the state of an outgoing session. A session without a connection is detached, or is being resumed after
     * it was detached, or was ended: it is resumable while its detach timeout has not passed.
     */
    @Nonnull
    private static SessionState stateOf(@Nonnull final LocalOutgoingServerSession session) {
        if (!session.isDetached() && session.getConnection() != null && !session.getConnection().isClosed()) {
            return SessionState.ATTACHED;
        }
        final Duration left = session.getTimeLeftWhileDetached();
        return left != null && left.compareTo(Duration.ZERO) > 0 ? SessionState.RESUMABLE : SessionState.DETACHED;
    }

    /**
     * Acts on a server session that closed: returns at once with FMUC switched off, and otherwise reads the domains
     * that the session served and, when a room of the service has a peer on one of them, hands the work on those rooms
     * to the executor.
     *
     * @param session the session.
     * @param ended whether the session ended; false when its connection closed, after which Stream Management may
     *              still resume the session on another connection.
     */
    private void closed(final Session session, final boolean ended) {
        if (!FMUCServiceCoordinator.FMUC_ENABLED.getValue() || stopped) {
            return;
        }
        final Set<String> domains = domainsOf(session);
        if (domains.isEmpty() || roomNamesWithPeerOn(domains).isEmpty()) {
            // Most sessions that close serve no domain that a room of this service is federated with.
            return;
        }
        final boolean outgoing = session instanceof LocalOutgoingServerSession;
        final Instant closedForStallAt = session instanceof LocalOutgoingServerSession outgoingSession ? closedForStallAt(outgoingSession) : null;
        // What the rooms of this service sent went over the session only for the domain pairs of the service: the end
        // of a session that carried other pairs to the same domain loses nothing of theirs.
        final Set<String> endedFor = new HashSet<>();
        if (ended && session instanceof LocalOutgoingServerSession outgoingSession) {
            for (final DomainPair pair : outgoingSession.getOutgoingDomainPairs()) {
                if (serviceDomain.equals(pair.getLocal())) {
                    endedFor.add(pair.getRemote());
                }
            }
        }
        try {
            executor.execute(() -> serverSessionClosed(domains, outgoing, closedForStallAt, endedFor));
        } catch (final RuntimeException e) {
            Log.warn("Could not tell the rooms of service '{}' that a server-to-server session for {} closed.", serviceDomain, domains, e);
        }
    }

    /**
     * Tells every room of the service that has a deadline and a peer on one of the given domains that a session serving
     * those domains closed.
     *
     * @param domains the remote domains that the session served.
     * @param outgoing whether the session was an outgoing one, which carries what the rooms send.
     * @param closedForStallAt when the session that this listener closed because a probe went unanswered was seen to
     *                         have closed, or null.
     * @param endedFor the remote domains for which an outgoing session that carried what this service sends ended,
     *                 rather than only lost its connection; empty for an incoming session.
     */
    private void serverSessionClosed(@Nonnull final Set<String> domains, final boolean outgoing, @Nullable final Instant closedForStallAt, @Nonnull final Set<String> endedFor) {
        for (final String roomName : roomNamesWithPeerOn(domains)) {
            try {
                serverSessionClosed(roomName, domains, outgoing, closedForStallAt, endedFor);
            } catch (final RuntimeException e) {
                Log.warn("An exception occurred while telling room '{}' of service '{}' that a server-to-server session for {} closed.", roomName, serviceDomain, domains, e);
            }
        }
    }

    /**
     * Returns the names of the rooms of the service that have a deadline and a federation with a room on one of the
     * given domains. Takes no lock.
     */
    @Nonnull
    private Collection<String> roomNamesWithPeerOn(@Nonnull final Set<String> domains) {
        final Collection<String> roomNames = new ArrayList<>();
        for (final JID room : roomsWithPeerOn.apply(domains)) {
            if (room.getNode() != null && serviceDomain.equals(room.getDomain())) {
                roomNames.add(room.getNode());
            }
        }
        return roomNames;
    }

    private void serverSessionClosed(@Nonnull final String roomName, @Nonnull final Set<String> domains, final boolean outgoing, @Nullable final Instant closedForStallAt, @Nonnull final Set<String> endedFor) {
        final Lock lock = lockOfRoom.apply(roomName);
        lock.lock();
        try {
            if (stopped) {
                // The listener stopped while this work waited for the room's lock.
                return;
            }
            final MUCRoom room = roomInMemory.apply(roomName);
            if (room == null) {
                return;
            }
            final FMUCHandler handler = handlerOfRoom.apply(room);
            boolean changed = false;
            for (final String domain : domains) {
                changed |= handler.serverSessionClosed(domain, outgoing, closedForStallAt, endedFor.contains(domain) || closedForStallAt != null);
            }
            if (changed) {
                // Ensure that other cluster nodes see the changes applied by the method above.
                sync.accept(room);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the remote domains that a server-to-server session served: for an incoming session, every domain that
     * it was validated for (a server can authenticate several, such as its own domain and that of its conference
     * service, on one session); for an outgoing session, the remote domain of every domain pair it carried. A session
     * of another cluster node is not read, as that would ask the other node synchronously; its closing is seen on the
     * node that held the connection.
     *
     * @param session a session that closed.
     * @return the remote domains, possibly none.
     */
    @Nonnull
    static Set<String> domainsOf(final Session session) {
        final Set<String> domains = new HashSet<>();
        if (session instanceof LocalIncomingServerSession incoming) {
            domains.addAll(incoming.getValidatedDomains());
        } else if (session instanceof LocalOutgoingServerSession outgoing) {
            for (final DomainPair pair : outgoing.getOutgoingDomainPairs()) {
                domains.add(pair.getRemote());
            }
        }
        return domains;
    }
}
