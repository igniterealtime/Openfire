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
import org.jivesoftware.openfire.ConnectionCloseListener;
import org.jivesoftware.openfire.event.ServerSessionEventDispatcher;
import org.jivesoftware.openfire.event.ServerSessionEventListener;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.session.DomainPair;
import org.jivesoftware.openfire.session.LocalIncomingServerSession;
import org.jivesoftware.openfire.session.LocalOutgoingServerSession;
import org.jivesoftware.openfire.session.LocalServerSession;
import org.jivesoftware.openfire.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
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
 * federation with a room on a domain that the session served probes the link at once (R58), and reports the state of
 * the outgoing session from the service to a peer server, so that the rooms can hold their deadlines while Stream
 * Management can still resume it, for at most the resumption hold (R90).
 *
 * Openfire announces every server session that it authenticates (ServerSessionEventDispatcher): each outgoing session
 * when a domain pair is authenticated on it, and each incoming session when the peer's server authenticated a domain
 * with dialback, or once the stream that it restarts after SASL authentication is established. It reports each
 * announced session as destroyed once, when it ends, whichever way it ends, including a session that Stream
 * Management detached and that ends without being resumed. Detaching a session and resuming it are not announced.
 *
 * A close is therefore seen in two ways. Every announced session is reported as destroyed when it ends. And this class
 * registers a close listener on the connection of every announced session, whether or not FMUC is switched on at that
 * moment, so that the close of a connection is seen also when the session is detached rather than ended: this is how
 * the room probes at once when an outgoing session that Stream Management can resume loses its connection. A
 * connection that Openfire opens to resume an outgoing session is not announced, so its close is not seen this way;
 * the rooms find that session detached when they read its state on their next tick (R90).
 *
 * The state of an outgoing session is read from the outgoing sessions that Openfire announced on this server, which
 * this class keeps from their announcement until they are reported as destroyed: whether the session is detached (or
 * being resumed, which leaves it without a connection), and how much longer Openfire keeps it while detached.
 *
 * With FMUC switched off for the server, a close is ignored before anything is read from the session.
 *
 * The rooms are not acted on by the thread that closes the connection, which is the connection's I/O thread: the work
 * is handed to an executor, and the close listener returns at once. Only rooms that are in memory and have a deadline
 * are looked at: a room with a Federated federation always has one, as its link is probed when idle, so it is
 * registered with the ticker of the service (FMUCTicker). No room is loaded from the database. Each room is handled as
 * the other FMUC entry points of the service handle it: its lock is taken, the room is looked up in memory, its
 * handler is called, and a change is made visible to the cluster before the lock is released. The probe itself is only
 * queued while the lock is held; it is sent by the sender of the service.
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
    private final Supplier<Collection<JID>> roomsWithDeadlines;
    private final Function<String, Lock> lockOfRoom;
    private final Function<String, MUCRoom> roomInMemory;
    private final Function<MUCRoom, FMUCHandler> handlerOfRoom;
    private final Consumer<MUCRoom> sync;
    private final Executor executor;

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
                closed(session);
            }
            return CompletableFuture.completedFuture(null);
        }
    };

    /**
     * Creates a listener for the rooms of one service.
     *
     * @param serviceDomain the domain of the service, for example conference.example.org.
     * @param roomsWithDeadlines the bare addresses of the rooms of the server that have an FMUC deadline.
     * @param lockOfRoom returns the lock of a room of the service, by name.
     * @param roomInMemory returns a room of the service that is in memory, by name, or null; never loads one.
     * @param handlerOfRoom returns an FMUC handler for a room of the service.
     * @param sync makes the changes to a room visible to other cluster nodes.
     * @param executor runs the work on the rooms, away from the thread that reports the close.
     */
    FederationServerSessionListener(@Nonnull final String serviceDomain,
                                    @Nonnull final Supplier<Collection<JID>> roomsWithDeadlines,
                                    @Nonnull final Function<String, Lock> lockOfRoom,
                                    @Nonnull final Function<String, MUCRoom> roomInMemory,
                                    @Nonnull final Function<MUCRoom, FMUCHandler> handlerOfRoom,
                                    @Nonnull final Consumer<MUCRoom> sync,
                                    @Nonnull final Executor executor)
    {
        this.serviceDomain = serviceDomain;
        this.roomsWithDeadlines = roomsWithDeadlines;
        this.lockOfRoom = lockOfRoom;
        this.roomInMemory = roomInMemory;
        this.handlerOfRoom = handlerOfRoom;
        this.sync = sync;
        this.executor = executor;
    }

    /**
     * Starts listening for the server sessions that Openfire announces.
     */
    @Override
    public void start() {
        stopped = false;
        ServerSessionEventDispatcher.addListener(this);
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
        closed(session);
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
     * that the session served and hands the work on the rooms to the executor.
     *
     * @param session the session.
     */
    private void closed(final Session session) {
        if (!FMUCServiceCoordinator.FMUC_ENABLED.getValue() || stopped) {
            return;
        }
        final Set<String> domains = domainsOf(session);
        if (domains.isEmpty()) {
            return;
        }
        final boolean outgoing = session instanceof LocalOutgoingServerSession;
        try {
            executor.execute(() -> serverSessionClosed(domains, outgoing));
        } catch (final RuntimeException e) {
            Log.warn("Could not tell the rooms of service '{}' that a server-to-server session for {} closed.", serviceDomain, domains, e);
        }
    }

    /**
     * Tells every room of the service that has a deadline that a session serving the given domains closed.
     *
     * @param domains the remote domains that the session served.
     * @param outgoing whether the session was an outgoing one, which carries what the rooms send.
     */
    private void serverSessionClosed(@Nonnull final Set<String> domains, final boolean outgoing) {
        final Collection<String> roomNames = new ArrayList<>();
        for (final JID room : roomsWithDeadlines.get()) {
            if (room.getNode() != null && serviceDomain.equals(room.getDomain())) {
                roomNames.add(room.getNode());
            }
        }
        for (final String roomName : roomNames) {
            try {
                serverSessionClosed(roomName, domains, outgoing);
            } catch (final RuntimeException e) {
                Log.warn("An exception occurred while telling room '{}' of service '{}' that a server-to-server session for {} closed.", roomName, serviceDomain, domains, e);
            }
        }
    }

    private void serverSessionClosed(@Nonnull final String roomName, @Nonnull final Set<String> domains, final boolean outgoing) {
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
                changed |= handler.serverSessionClosed(domain, outgoing);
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
