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
import org.jivesoftware.openfire.cluster.ClusterManager;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.jivesoftware.openfire.streammanagement.RequestingStreamManager;
import org.jivesoftware.util.PropertyEventDispatcher;
import org.jivesoftware.util.PropertyEventListener;
import org.jivesoftware.util.SystemProperty;
import org.jivesoftware.util.TaskEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.Lock;
import java.util.function.BiFunction;

/**
 * Owns the parts of FMUC (XEP-0289) that serve every room of one group chat service: the federation state of the rooms,
 * kept in a store by room address, the routing of the stanzas that other FMUC nodes send to the rooms, the probes from
 * other rooms and the answers to this service's probes, the errors that peers return, the ticker that tells the rooms
 * the time, the sender that schedules what the rooms send to each peer server, and the source that tells the rooms when a server-to-server
 * session closes.
 *
 * A room holds no FMUC object: for each call, the coordinator builds an FMUC handler over the room and the state that
 * it keeps for the room, so that a copy of the room (as a clustered room cache hands out for each read) finds the same
 * state. A room has state while FMUC is switched on for the server and for the room; the state is forgotten when the
 * room is destroyed or removed from memory, or FMUC is switched off for it (R1).
 *
 * Each service has one coordinator, which it creates with itself and reaches through one call at each point where FMUC
 * is involved. The coordinator is started when the service is initialised and stopped when it shuts down; stopping it
 * affects that service only.
 *
 * Every room is acted on as the other entry points of the service act on a room: its lock is taken, the room is looked
 * up, an FMUC handler for it is called, and a change is made visible to the cluster before the lock is released. While
 * clustering is enabled in the configuration or started, every room behaves as with FMUC switched off (R81); the
 * coordinator tells the rooms of this node when this node joins or leaves a cluster.
 *
 * The public methods are what a room, and the admin console, ask of FMUC: the room tells the coordinator when a user
 * joins, when it sends a stanza and when it is destroyed, and the admin console reads and stops a room's federations
 * and has a change to a room's settings applied. A room reaches the coordinator of its service through
 * {@link #of(MultiUserChatService)}. Each public method is to be invoked while holding the lock of the room.
 *
 * @author Matthew Vivian
 */
public final class FMUCServiceCoordinator
{
    private static final Logger Log = LoggerFactory.getLogger(FMUCServiceCoordinator.class);

    /**
     * Whether FMUC is switched on for the server (R1). Off by default. A change is applied at once to the rooms of
     * every group chat service.
     */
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
     * Returns whether clustering is enabled in the configuration of this server ({@code clustering.enabled}) or
     * started on it. While it is, no room federates (R81). Reading the configuration as well as the cluster's state
     * keeps FMUC off at start-up, before the clustering plugin starts clustering, and on a node that has left a
     * cluster while clustering stays enabled; a server with clustering enabled and no clustering plugin installed does
     * not federate either.
     *
     * @return true while clustering is enabled or started.
     */
    public static boolean isClusteringConfiguredOrStarted() {
        return ClusterManager.isClusteringEnabled() || ClusterManager.isClusteringStarted();
    }

    private final MultiUserChatServiceImpl service;
    private final LocalMUCRoomManager rooms;
    private final FMUCTicker ticker;
    private final FMUCTransmitter transmitter;

    /**
     * The federation state of the rooms of the service, by room address.
     */
    private final FMUCStateStore store = new InMemoryFMUCStateStore();

    /**
     * Where the high-water mark of each room of the service is kept across a restart (R64).
     */
    private final FMUCHighWaterMarkStore highWaterMarks;

    /**
     * The FMUC settings of the service: its timing defaults, its overrides for each peer server (R86), and the presence
     * extensions it leaves out of what it relays (R85).
     */
    private final FMUCServiceSettings serviceSettings;

    /**
     * What is kept for each room that has state on this server only (the times of stray end notices,
     * two warnings), by room address. An entry is added and removed with the room's state.
     */
    private final ConcurrentMap<JID, FMUCRoomLocalState> localStates = new ConcurrentHashMap<>();

    /**
     * Applied to each handler that the coordinator builds for its own calls, so that a test can watch the handlers.
     * Returns the handler unchanged otherwise.
     */
    private volatile BiFunction<JID, FMUCHandler, FMUCHandler> handlerDecorator = (room, handler) -> handler;

    /**
     * Tells the rooms that a server-to-server session closed (R58), and reports the state of the outgoing session to a
     * peer server (R90). Null until the coordinator is started. Written while holding the monitor of this coordinator;
     * read without it, by rooms that hold their own lock.
     */
    private volatile FMUCLinkCloseSource linkCloseSource;

    /**
     * Told by Stream Management of each stanza that it gives up on without returning an error to its sender. A
     * presence that a room of this service sent to a peer room is handed to that room's handler, away from the thread
     * that closes or resumes the session (R55, R66).
     */
    private final RequestingStreamManager.DroppedStanzaListener droppedStanzaListener = stanza -> {
        if (FMUC_ENABLED.getValue() && isPresenceOfARoomOfThisService(stanza)) {
            TaskEngine.getInstance().submit(() -> stanzaDropped(stanza));
        }
    };

    /**
     * Told when clustering is switched on or off in the configuration ({@code clustering.enabled}). Switching it does
     * not always make this node join or leave a cluster: clustering may fail to start, or may not have been started
     * when it is switched off. The rooms are told in any case, since whether a room may federate depends on the
     * configuration as well (R81).
     * Registered while the coordinator is started.
     */
    private final PropertyEventListener clusteringPropertyListener = new PropertyEventListener() {
        @Override
        public void propertySet(final String property, final Map<String, Object> params) {}

        @Override
        public void propertyDeleted(final String property, final Map<String, Object> params) {}

        @Override
        public void xmlPropertySet(final String property, final Map<String, Object> params) {
            clusteringPropertyChanged(property);
        }

        @Override
        public void xmlPropertyDeleted(final String property, final Map<String, Object> params) {
            clusteringPropertyChanged(property);
        }
    };

    /**
     * Whether {@link #clusteringPropertyListener} is registered. Written while holding the monitor of this coordinator.
     */
    private boolean listeningForClusteringProperty;

    /**
     * Creates the coordinator of a service. Nothing runs until it is started, except that the send thread is started
     * by the first stanza that a room queues.
     *
     * @param service the service.
     * @param rooms the rooms of the service that are in memory.
     */
    FMUCServiceCoordinator(@Nonnull final MultiUserChatServiceImpl service, @Nonnull final LocalMUCRoomManager rooms) {
        this.service = service;
        this.rooms = rooms;
        this.ticker = new FMUCTicker(service, this);
        this.serviceSettings = FMUCServiceSettings.of(service.getServiceName());
        this.transmitter = new FMUCTransmitter(service.getServiceName(), stanza -> XMPPServer.getInstance().getPacketRouter().route(stanza), Clock.systemUTC(), getSettings());
        this.highWaterMarks = new FMUCHighWaterMarkStore.InServiceProperties(service.getServiceName());
        // R83: only what a peer server sends is progress on a link. The ticker knows the domains of the peers of every
        // room that has a deadline, without taking a lock.
        this.transmitter.recordLinkProgressOnlyFor(domain -> !ticker.roomsWithPeerOn(List.of(domain)).isEmpty());
    }

    /**
     * Returns the coordinator of the service of a room, or null when the service is not one that has a coordinator.
     *
     * @param service the service of a room.
     * @return the coordinator, or null.
     */
    @Nullable
    public static FMUCServiceCoordinator of(@Nullable final MultiUserChatService service) {
        return service instanceof MultiUserChatServiceImpl impl ? impl.getFmucCoordinator() : null;
    }

    // ================================================================================================================
    // Life cycle
    // ================================================================================================================

    /**
     * Starts the parts that run on their own: the source of server-to-server closes, and the ticker when a room of the
     * service has a deadline (otherwise it schedules its task once one has). The send thread starts when a room first
     * queues a stanza. After {@link #stop()}, the ticker and the sender do nothing until this is invoked again: a room
     * that gets a deadline or queues a stanza while the service is shut down starts neither.
     */
    synchronized void start() {
        // R58: a closed server-to-server session makes a Federated room of this service probe its peer. The source
        // registers a close listener on the connection of each server session that is announced as created, and acts
        // on each that is reported as destroyed; both return at once while FMUC is switched off for the server. Rooms
        // are acted on by the task engine, not by the thread that closes the connection, and only rooms in memory are
        // looked at. R90: the source also reports the state of the outgoing session to each peer server.
        if (linkCloseSource == null) {
            linkCloseSource = new FederationServerSessionListener(service.getServiceDomain(), ticker::roomsWithPeerOn,
                service::getChatRoomLock, rooms::get, this::handlerFor, service::syncChatRoom, TaskEngine.getInstance()::submit, Clock.systemUTC());
            linkCloseSource.start();
            // R66: Stream Management returns no error for a presence that it gives up on. It tells this listener instead.
            RequestingStreamManager.addDroppedStanzaListener(droppedStanzaListener);
        }
        if (!listeningForClusteringProperty) {
            PropertyEventDispatcher.addListener(clusteringPropertyListener);
            listeningForClusteringProperty = true;
        }
        ticker.start();
        transmitter.start();
    }

    /**
     * Stops the parts of this service: the source of server-to-server closes, the ticker, and the sender, once the
     * live stanzas that the rooms queued are sent (repair stanzas that still wait for the peer are dropped). The parts
     * of other services are not affected. First, each room writes its high-water mark (R64). What a room queues
     * afterwards waits, and is sent only if the service is started again.
     */
    void stop() {
        storeHighWaterMarks();
        synchronized (this) {
            if (linkCloseSource != null) {
                linkCloseSource.stop();
                linkCloseSource = null;
                RequestingStreamManager.removeDroppedStanzaListener(droppedStanzaListener);
            }
            if (listeningForClusteringProperty) {
                PropertyEventDispatcher.removeListener(clusteringPropertyListener);
                listeningForClusteringProperty = false;
            }
        }
        ticker.stop();
        transmitter.shutdown();
    }

    /**
     * Has each room of the service that has federation state and is in memory write its high-water mark, when it
     * differs from the one last written, so that the room asks after a restart only for the history it missed (R64).
     * A room that fails to write it asks for all history after the restart.
     */
    private void storeHighWaterMarks() {
        for (final JID address : store.rooms()) {
            final Lock lock = service.getChatRoomLock(address.getNode());
            lock.lock();
            try {
                final MUCRoom room = rooms.get(address.getNode());
                if (room != null) {
                    handlerFor(room).storeHighWaterMark();
                }
            } catch (final RuntimeException e) {
                Log.warn("(room: '{}'): Unable to store the high-water mark at shutdown.", address, e);
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Returns the ticker that tells the rooms of the service the time.
     *
     * @return the ticker.
     */
    @Nonnull
    FMUCTicker getTicker() {
        return ticker;
    }

    /**
     * Returns the value of the service's setting that lists the presence extensions removed from the presence its
     * rooms relay to a peer (R85). It is read each time, so that a change takes effect at once.
     *
     * @return the setting, or null when the service has none.
     */
    @Nullable
    String getStrippedPresenceExtensions() {
        return MUCPersistenceManager.getProperty(service.getServiceName(), FMUCStanzas.STRIPPED_PRESENCE_EXTENSIONS_PROPERTY);
    }

    /**
     * Returns where the rooms of the service find the settings that govern their federations with each peer server:
     * the service's override for that peer, else the service's default, else the server-wide value (R86); and whether
     * a room carries out a kick that a federated room announced (R87). They are read each time, so that a change takes
     * effect at once.
     *
     * @return the source of the settings.
     */
    @Nonnull
    FMUCSettings.Source getSettings() {
        return new FMUCSettings.Source() {
            @Nonnull
            @Override
            public FMUCSettings forPeer(@Nonnull final String peerDomain) {
                return serviceSettings.forPeer(peerDomain);
            }

            @Override
            public boolean carriesOutRemoteKicks(@Nonnull final String roomName, @Nonnull final String peerDomain) {
                return serviceSettings.carriesOutRemoteKicks(roomName, peerDomain);
            }
        };
    }

    /**
     * Returns where the high-water mark of each room of the service is kept across a restart (R64).
     *
     * @return the store of marks.
     */
    @Nonnull
    FMUCHighWaterMarkStore getHighWaterMarks() {
        return highWaterMarks;
    }

    /**
     * Returns the sender that schedules and writes what the rooms of the service send to each peer server.
     *
     * @return the sender.
     */
    @Nonnull
    FMUCTransmitter getTransmitter() {
        return transmitter;
    }

    /**
     * Returns the state of the outgoing server-to-server session from the service to a peer server's domain, as seen on
     * this server (R90). Takes no lock of this coordinator or of Openfire's session handling, so that a room can read it
     * while holding its own lock.
     *
     * @param peerDomain the domain of the peer room's address.
     * @return the state, which is {@link FMUCLinkCloseSource.SessionState#NONE} while the coordinator is not started.
     */
    @Nonnull
    FMUCLinkCloseSource.SessionState outgoingSessionTo(@Nonnull final String peerDomain) {
        final FMUCLinkCloseSource source = linkCloseSource;
        return source == null ? FMUCLinkCloseSource.SessionState.NONE : source.outgoingSessionTo(peerDomain);
    }

    /**
     * Closes the outgoing server-to-server session from the service to a peer server's domain over which a probe went
     * unanswered (R91), unless it was closed since the probe was sent; see
     * {@link FMUCLinkCloseSource#closeStalledOutgoingSession(String, Instant, Instant)}. Takes no lock of this
     * coordinator or of Openfire's session handling, so that a room can ask for it while holding its own lock.
     *
     * @param peerDomain the domain of the peer room's address.
     * @param probeSentAt when the probe that went unanswered was handed over for sending.
     * @param now the current time, as the room's handler reads it.
     * @return true when a session is closed; false also while the coordinator is not started.
     */
    boolean closeStalledOutgoingSession(@Nonnull final String peerDomain, @Nonnull final Instant probeSentAt, @Nonnull final Instant now) {
        final FMUCLinkCloseSource source = linkCloseSource;
        return source != null && source.closeStalledOutgoingSession(peerDomain, probeSentAt, now);
    }

    // ================================================================================================================
    // State
    // ================================================================================================================

    /**
     * Returns the store that holds the federation state of the rooms of the service.
     *
     * @return the store.
     */
    @Nonnull
    FMUCStateStore getStateStore() {
        return store;
    }

    /**
     * Builds an FMUC handler for a room of the service, over the state that the coordinator keeps for it. A handler is
     * built for each call: it holds nothing that the next call needs.
     *
     * @param room the room.
     * @return the handler.
     */
    @Nonnull
    FMUCHandler handlerFor(@Nonnull final MUCRoom room) {
        return handlerDecorator.apply(room.getJID(), new FMUCHandler(room, this));
    }

    /**
     * Has each handler that the coordinator builds for its own calls passed through a function first, so that a test
     * can watch them.
     *
     * @param decorator given the address of the room and the handler, returns the handler to use.
     */
    void decorateHandlers(@Nonnull final BiFunction<JID, FMUCHandler, FMUCHandler> decorator) {
        this.handlerDecorator = decorator;
    }

    /**
     * Returns the federation state of a room, for a handler that is built for it. A room that has none gets state that
     * is kept in the store when FMUC is switched on for the server and the room, and that nothing keeps otherwise (a
     * room that does not federate, or one that is destroyed, leaves no state behind (R1)).
     *
     * @param room the room.
     * @return the state.
     */
    @Nonnull
    FMUCState stateFor(@Nonnull final MUCRoom room) {
        final FMUCState state = store.get(room.getJID());
        if (state != null) {
            return state;
        }
        if (room.isDestroyed || !room.isFmucEnabled() || !FMUCServiceCoordinator.FMUC_ENABLED.getValue()) {
            return new FMUCState();
        }
        return store.getOrCreate(room.getJID());
    }

    /**
     * Returns what is kept for a room on this server only, for a handler that is built for it. It is kept while the
     * room has state in the store; otherwise nothing keeps it after the call.
     *
     * @param room the address of the room.
     * @return what is kept for the room on this server.
     */
    @Nonnull
    FMUCRoomLocalState localStateFor(@Nonnull final JID room) {
        final JID address = room.asBareJID();
        if (store.get(address) == null) {
            return new FMUCRoomLocalState();
        }
        return localStates.computeIfAbsent(address, key -> new FMUCRoomLocalState());
    }

    /**
     * Forgets the state of a room: FMUC was switched off for it, or it was destroyed or removed from memory (R1). The
     * room is no longer told the time. Stanzas that it queued before are still sent.
     *
     * @param room the address of the room.
     */
    void forget(@Nonnull final JID room) {
        final JID address = room.asBareJID();
        store.remove(address);
        final FMUCRoomLocalState local = localStates.remove(address);
        if (local != null) {
            // The relayed kicks can no longer be confirmed: their moderators' requests are answered now.
            local.abandonKicks();
        }
        ticker.deregister(address);
    }

    // ================================================================================================================
    // Stanzas
    // ================================================================================================================

    /**
     * Hands a stanza to the FMUC handler of the room it is addressed to, when it is an answer to a probe that the room
     * sent (an IQ result or error whose id has the prefix of a probe) or an error stanza without an 'fmuc' element
     * that a room the room is federated with returned, or that the server returned on its behalf (R54, R55).
     *
     * Returns false at once when FMUC is switched off for the server, before any room is looked up or locked. Only a
     * room that is in memory is considered: a room with a federation always is. A stanza that the handler does not
     * claim is processed as it was before FMUC existed.
     *
     * An answer to a probe that the sender of the service sent after a window of repair stanzas, which is addressed to
     * the service itself, is handed to the sender: it releases the next window.
     *
     * @param packet the stanza that the service received.
     * @return true when the FMUC handler of a room, or the sender of the service, processed the stanza.
     */
    boolean routeAnswerOrError(@Nonnull final Packet packet) {
        if (!FMUCServiceCoordinator.FMUC_ENABLED.getValue()) {
            return false;
        }
        if (transmitter.confirm(packet)) {
            return true;
        }
        final JID to = packet.getTo();
        if (to == null || to.getNode() == null || packet.getFrom() == null) {
            return false;
        }
        final boolean probeAnswer = packet instanceof IQ && ((IQ) packet).isResponse()
            && packet.getID() != null && packet.getID().startsWith(FMUCStanzas.PROBE_ID_PREFIX);
        final boolean peerError = !(packet instanceof IQ) && packet.getElement().element("error") != null
            && "error".equals(packet.getElement().attributeValue("type"))
            && packet.getElement().element(FMUCHandler.FMUC) == null;
        if (!probeAnswer && !peerError) {
            return false;
        }
        final Lock lock = service.getChatRoomLock(to.getNode());
        lock.lock();
        try {
            final MUCRoom room = rooms.get(to.getNode());
            if (room == null) {
                return false;
            }
            final FMUCHandler handler = handlerFor(room);
            final boolean claimed = probeAnswer ? handler.processProbeAnswer((IQ) packet) : handler.processPeerError(packet);
            if (claimed) {
                // Ensure that other cluster nodes see the changes applied by the method above.
                service.syncChatRoom(room);
            }
            return claimed;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns whether a stanza is a presence, other than an error, that a room of this service sent to a room.
     *
     * @param stanza a stanza that this server sent.
     * @return true when a room of this service may have sent it to a peer room.
     */
    private boolean isPresenceOfARoomOfThisService(@Nonnull final Packet stanza) {
        final JID from = stanza.getFrom();
        final JID to = stanza.getTo();
        return stanza instanceof Presence presence && presence.getType() != Presence.Type.error
            && from != null && from.getNode() != null && to != null && to.getNode() != null
            && service.getServiceDomain().equals(from.getDomain());
    }

    /**
     * Tells the room that sent a presence to a peer room that this server dropped it without knowing whether the
     * peer's server received it, and without returning an error for it: Stream Management gave up on it (R55, R66).
     * The room's handler takes it as a failure of the link, which a join repairs. Only a room that is in memory is
     * considered: a room with a federation always is. Any other stanza is ignored.
     *
     * @param stanza the stanza that was dropped, as it was sent.
     * @return true when the handler of a room took the stanza as one that it sent to a room it has a federation with.
     */
    boolean stanzaDropped(@Nonnull final Packet stanza) {
        if (!FMUC_ENABLED.getValue() || !isPresenceOfARoomOfThisService(stanza)) {
            return false;
        }
        final String roomName = stanza.getFrom().getNode();
        final Lock lock = service.getChatRoomLock(roomName);
        lock.lock();
        try {
            final MUCRoom room = rooms.get(roomName);
            if (room == null) {
                return false;
            }
            final boolean claimed = handlerFor(room).stanzaDropped(stanza);
            if (claimed) {
                // Ensure that other cluster nodes see the changes applied by the method above.
                service.syncChatRoom(room);
            }
            return claimed;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Answers a ping from the bare address of another room (no resource, which is how a room pings) to a room of this
     * service, and tells the room's FMUC handler about it (R60). A ping of that form to a room that does not exist is
     * answered with 'item-not-found' (R78), so that a room federated with a room that was destroyed, or was not
     * persistent when this server restarted, learns that it is gone. A ping to a room that exists is claimed only when
     * it comes from a room that the room has a federation with, or that is its outbound peer or on its permitted list;
     * any other ping is left to be answered as before FMUC, and the room's handler is not told of it. Returns false at
     * once when FMUC is switched off for the server, or the ping is not of that form, so that it is answered as before.
     *
     * The room is looked up as for any stanza addressed to it, which loads a persistent room that is not in memory.
     *
     * @param iq a ping request addressed to the bare address of a room.
     * @return true when the ping was answered here.
     */
    boolean answerPingFromRoom(@Nonnull final IQ iq) {
        if (!FMUCServiceCoordinator.FMUC_ENABLED.getValue()) {
            return false;
        }
        final JID to = iq.getTo();
        final JID from = iq.getFrom();
        if (to != null && to.getNode() == null) {
            // A ping to the service itself. When it is the one that another server sends after a window of repair
            // stanzas, the sender notes that the link from that server carries a repair. It is answered as any ping.
            transmitter.windowPingReceived(iq);
            return false;
        }
        if (to == null || to.getNode() == null || from == null || from.getNode() == null || from.getResource() != null) {
            return false;
        }
        final IQ answer = IQ.createResultIQ(iq);
        final Lock lock = service.getChatRoomLock(to.getNode());
        lock.lock();
        try {
            final MUCRoom room = service.getChatRoom(to.getNode());
            if (room == null) {
                answer.setChildElement(iq.getChildElement().createCopy());
                answer.setError(PacketError.Condition.item_not_found);
            } else {
                final FMUCHandler handler = handlerFor(room);
                if (!handler.isProbeFromPeer(from)) {
                    // Not for FMUC: answered by the caller as any ping.
                    return false;
                }
                handler.probeReceived(from);
                // Ensure that other cluster nodes see the changes applied by the method above.
                service.syncChatRoom(room);
            }
        } finally {
            lock.unlock();
        }
        // Sent after the lock of the room is released.
        XMPPServer.getInstance().getPacketRouter().route(answer);
        return true;
    }

    /**
     * Processes a stanza that carries an 'fmuc' element and is addressed to a room of this service, by handing it to
     * the room's FMUC handler. A stanza without an 'fmuc' element is left to the caller.
     *
     * A stanza addressed to the service itself is not processed. A stanza for a room that does not exist is answered,
     * with FMUC switched on for the server, as R78 describes (a refusal for a join request, an end notice for other
     * traffic, 'item-not-found' for an IQ request); with it off, only an IQ request is answered, with
     * 'service-unavailable'.
     *
     * @param packet a stanza addressed to a room of this service.
     * @return true when the stanza carries an 'fmuc' element, and was processed here.
     */
    boolean processFmucStanza(@Nonnull final Packet packet) {
        if (packet.getElement().elements(FMUCHandler.FMUC).isEmpty()) {
            return false;
        }
        Log.trace("Stanza is a FMUC stanza.");
        final JID recipient = packet.getTo();
        final String roomName = recipient != null ? recipient.getNode() : null;
        if (roomName == null) {
            // Any sender can address the service itself, as often as it likes: the stanza is logged in full at DEBUG
            // only, and at WARN at most once a minute for each sending domain (R72).
            if (Log.isDebugEnabled()) {
                Log.debug("Unable to process FMUC stanza, as it does not address a room: {}", packet.toXML());
            }
            final String domain = packet.getFrom() == null ? "" : packet.getFrom().getDomain();
            if (FMUCDropLog.SHARED.shouldWarn(domain, Instant.now())) {
                Log.warn("Unable to process FMUC stanza from '{}', as it does not address a room. Any more like it from that domain in the next minute are logged at DEBUG only.", domain);
            }
            return true;
        }
        Packet answerForMissingRoom = null;
        final Lock lock = service.getChatRoomLock(roomName);
        lock.lock();
        try {
            final MUCRoom chatRoom = service.getChatRoom(roomName);
            if (chatRoom != null) {
                handlerFor(chatRoom).process(packet);
                // Ensure that other cluster nodes see the changes applied by the method above.
                service.syncChatRoom(chatRoom);
            } else {
                final boolean fmucOn = FMUCServiceCoordinator.FMUC_ENABLED.getValue();
                if (fmucOn) {
                    // Any sender can address a room that does not exist, as often as it likes: this is answered, not
                    // warned about for each stanza (R72 limits the warnings).
                    Log.debug("Unable to process FMUC stanza, as room it's addressed to does not exist: {}", roomName);
                } else {
                    Log.warn("Unable to process FMUC stanza, as room it's addressed to does not exist: {}", roomName);
                }
                answerForMissingRoom = answerForMissingRoom(packet, recipient, Instant.now(), fmucOn);
            }
        } finally {
            lock.unlock();
        }
        if (answerForMissingRoom != null) {
            XMPPServer.getInstance().getPacketRouter().route(answerForMissingRoom);
        }
        return true;
    }

    /**
     * Hands a presence or message without an 'fmuc' element to the FMUC handler of the room it is addressed to, when
     * it comes from that room's outbound peer, so that the room can tell that the peer's server does not implement FMUC
     * (R14). Returns false at once when FMUC is switched off for the server or clustering is enabled or started, for an
     * IQ or an error, for a stanza from
     * this service's own domain, and for a room that is not in memory or whose outbound peer is another room; only then
     * is the room locked.
     *
     * @param packet a stanza without an 'fmuc' element, addressed to a room of this service.
     * @return true when the room's FMUC handler processed the stanza, which is then not to be processed further.
     */
    boolean processStanzaWithoutFmuc(@Nonnull final Packet packet) {
        if (!FMUC_ENABLED.getValue() || packet instanceof IQ || "error".equals(packet.getElement().attributeValue("type"))
            || isClusteringConfiguredOrStarted()) {
            // While clustering is enabled or started no room federates (R81), and a look-up in the room cache may not
            // be local.
            return false;
        }
        final JID to = packet.getTo();
        final JID from = packet.getFrom();
        if (to == null || to.getNode() == null || from == null || from.getNode() == null || service.getServiceDomain().equals(from.getDomain())) {
            return false;
        }
        final MUCRoom candidate = rooms.get(to.getNode());
        if (candidate == null || candidate.getFmucOutboundNode() == null || !from.asBareJID().equals(candidate.getFmucOutboundNode().asBareJID())) {
            return false;
        }
        final Lock lock = service.getChatRoomLock(to.getNode());
        lock.lock();
        try {
            final MUCRoom room = rooms.get(to.getNode());
            if (room == null) {
                return false;
            }
            final boolean claimed = handlerFor(room).processStanzaWithoutFmuc(packet);
            if (claimed) {
                // Ensure that other cluster nodes see the changes applied by the method above.
                service.syncChatRoom(room);
            }
            return claimed;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns what the service answers to an FMUC stanza addressed to a room that does not exist. With FMUC switched on
     * for the server, the room tells the sender so, as R78 describes (a refusal for a join request, an end notice for
     * other traffic, 'item-not-found' for an IQ request). With it off, only an IQ request is answered, with
     * 'service-unavailable', as RFC 6120 requires an answer to every IQ request; nothing else is sent, as before.
     *
     * @param stanza the FMUC stanza.
     * @param roomAddress the address of the room that the stanza is addressed to.
     * @param now the current time.
     * @param fmucOn whether FMUC is switched on for the server.
     * @return the answer to send, or null when nothing is to be sent.
     */
    @Nullable
    static Packet answerForMissingRoom(@Nonnull final Packet stanza, @Nonnull final JID roomAddress, @Nonnull final Instant now, final boolean fmucOn) {
        if (fmucOn) {
            return FMUCHandler.answerForMissingRoom(stanza, roomAddress, now);
        }
        return stanza instanceof IQ && ((IQ) stanza).isRequest() ? FMUCStanzas.serviceUnavailable((IQ) stanza) : null;
    }

    // ================================================================================================================
    // What a room and the admin console ask of FMUC
    // ================================================================================================================

    /**
     * Returns whether FMUC is switched off for the server or for a room. A room for which it is off federates with no
     * room, so a call from it returns at once, before any federation state is looked up or built: FMUC then costs
     * nothing for each message of the room.
     *
     * @param room the room.
     * @return true when FMUC is switched off for the server or the room.
     */
    private static boolean isOffFor(@Nonnull final MUCRoom room) {
        return !FMUCServiceCoordinator.FMUC_ENABLED.getValue() || !room.isFmucEnabled();
    }

    /**
     * Tells FMUC that a user joins a room. When the room is configured to join another room and is not federated with
     * it, the user's presence is sent to that room as a join request (R6, R7). The user is admitted at once, whatever
     * the state of the federation (R8). Returns at once when FMUC is switched off for the server or the room.
     *
     * @param room the room.
     * @param occupant the occupant data with which the user joins the room.
     */
    public void join(@Nonnull final MUCRoom room, @Nonnull final MUCOccupant occupant) {
        if (isOffFor(room)) {
            return;
        }
        handlerFor(room).join(occupant);
    }

    /**
     * Passes a stanza that a room sends on to the rooms that it is federated with. Nothing waits for the other nodes:
     * the returned future is always complete. Returns at once when FMUC is switched off for the server or the room.
     *
     * @param room the room.
     * @param stanza the stanza.
     * @param sender the occupant that is the original author of the stanza.
     * @return a completed future.
     */
    @Nonnull
    public CompletableFuture<?> propagate(@Nonnull final MUCRoom room, @Nonnull final Packet stanza, @Nonnull final MUCOccupant sender) {
        if (isOffFor(room)) {
            return CompletableFuture.completedFuture(null);
        }
        return handlerFor(room).propagate(stanza, sender);
    }

    /**
     * Ends every federation of a room that is being destroyed. Returns at once when the room has no federation state.
     *
     * @param room the room.
     */
    public void roomDestroyed(@Nonnull final MUCRoom room) {
        // The room's own setting for kicks announced by federated rooms goes with it (R87).
        final String roomName = room.getName();
        if (roomName != null && !roomName.isEmpty() && roomName.length() <= FMUCServiceSettings.MAX_ROOM_NAME_LENGTH) {
            serviceSettings.setRoomRemoteKicks(roomName, null);
        }
        if (store.get(room.getJID().asBareJID()) == null) {
            return;
        }
        handlerFor(room).stop();
    }

    /**
     * Sends a local moderator's kick of an occupant known through another node to that node (R88). The node decides,
     * by its own settings, whether its user leaves it; the occupant leaves this room when the node reports it gone, and
     * the moderator is told when the node refuses the kick or does not report the occupant gone within the link
     * timeout. The answer to the moderator's request, when given, waits on the kick: it is sent with success once the
     * occupant has left, and with 'not-allowed' otherwise.
     *
     * @param room the room.
     * @param occupant the occupant, known through another node.
     * @param moderator the local occupant who kicked it.
     * @param reason the reason that the moderator gave, or null.
     * @param answer the answer to the moderator's request, or null.
     * @return false when the kick cannot be sent: FMUC is switched off, the occupant is local, or the room is not
     * federated with the node through which the occupant is known.
     */
    public boolean kickRemoteOccupant(@Nonnull final MUCRoom room, @Nonnull final MUCOccupant occupant, @Nonnull final MUCOccupant moderator, @Nullable final String reason, @Nullable final FMUCKickAnswer answer) {
        if (isOffFor(room)) {
            return false;
        }
        return handlerFor(room).kickRemoteOccupant(occupant, moderator, reason, answer);
    }

    /**
     * Returns whether a kick of an occupant known through another node can be relayed to that node now: FMUC is on for
     * the room, and the room is federated with the node. A kick of several occupants is relayed only when each can be,
     * so that the moderator is never told of success while one of them stays.
     *
     * @param room the room.
     * @param occupant the occupant.
     * @return true when the kick can be sent.
     */
    public boolean canRelayKick(@Nonnull final MUCRoom room, @Nonnull final MUCOccupant occupant) {
        return !isOffFor(room) && handlerFor(room).canRelayKick(occupant);
    }

    /**
     * Has FMUC apply the federation settings of a room again, after they changed.
     *
     * @param room the room.
     */
    public void applyConfigurationChanges(@Nonnull final MUCRoom room) {
        handlerFor(room).applyConfigurationChanges();
    }

    /**
     * Has FMUC send the presences of a room's local occupants to its federated nodes again, after the room changed
     * whether its occupants' real addresses are shown.
     *
     * @param room the room.
     */
    public void disclosureChanged(@Nonnull final MUCRoom room) {
        if (!isOffFor(room)) {
            handlerFor(room).disclosureChanged();
        }
    }

    /**
     * Returns what the admin console shows of each federation of a room that is under way (R71): the federation with
     * the room that this room joins first, then those with the rooms that joined it, in order of their address. An
     * empty list means that the room has no ongoing federation.
     *
     * @param room the room.
     * @return a snapshot of the state of each ongoing federation.
     */
    @Nonnull
    public List<FederationStatus> getFederationStatus(@Nonnull final MUCRoom room) {
        return handlerFor(room).getFederationStatus();
    }

    /**
     * Returns why a room does not federate although federation is switched on for the server and the room, for the
     * admin console to show in place of the state of its federations (R81).
     *
     * @param room the room.
     * @return the reason, in the language of the server, or null when nothing stops the room federating.
     */
    @Nullable
    public String getUnavailableReason(@Nonnull final MUCRoom room) {
        return handlerFor(room).getUnavailableReason();
    }

    /**
     * Ends the federation of a room with one peer, as an administrator's stop (R71): the federation ends now; the room
     * joins its outbound peer again after the retry interval while it has occupants, and a joining room may establish
     * its federation again (R14).
     *
     * @param room the room.
     * @param peer the bare address of the room at the other end of the federation.
     * @return true when the room had a federation with the peer, which was stopped.
     */
    public boolean stopFederation(@Nonnull final MUCRoom room, @Nonnull final JID peer) {
        final FMUCHandler handler = handlerFor(room);
        boolean stopped = false;
        for (final FederationStatus status : handler.getFederationStatus()) {
            if (status.getPeer().equals(peer)) {
                if (status.isOutbound()) {
                    handler.stopOutbound();
                } else {
                    handler.stopInbound(peer);
                }
                stopped = true;
            }
        }
        return stopped;
    }

    // ================================================================================================================
    // Rooms
    // ================================================================================================================

    /**
     * Tells the FMUC handler of a room that was just created or loaded into memory to apply its settings, so that a
     * room with federation switched on starts to federate. To be invoked with the room in memory.
     *
     * @param room the room.
     */
    void roomLoaded(@Nonnull final MUCRoom room) {
        handlerFor(room).applyConfigurationChanges();
    }

    /**
     * Tells the FMUC handler of every room of the service to apply its settings again, because FMUC was switched on or
     * off for the server. Each room is looked up as for any stanza addressed to it; a room that cannot be found (it was
     * deleted after the names were read) is skipped.
     */
    void fmucSwitched() {
        service.getAllRoomNames().forEach(name -> {
            final Lock lock = service.getChatRoomLock(name);
            lock.lock();
            try {
                final MUCRoom room = service.getChatRoom(name);
                if (room == null) {
                    Log.debug("Room '{}' no longer exists: FMUC being switched on or off does not apply to it.", name);
                    return;
                }
                handlerFor(room).applyConfigurationChanges();

                // Ensure that other cluster nodes see the changes applied above.
                service.syncChatRoom(room);
            } finally {
                lock.unlock();
            }
        });
    }

    /**
     * Tells the FMUC handler of each room of this node that has federation switched on to apply its settings again,
     * because this node is joining a cluster (R81): its federations end, since a room does not federate while
     * clustering is enabled or started.
     *
     * This is called after the caches were swapped for their clustered equivalents and before this node's rooms and
     * occupants are merged into the cluster's copies, so that nothing that the federations brought (occupants of peer
     * rooms) is merged into a room that other nodes read, or announced to them. Each room of this node's memory is
     * changed where it is, and is not put into the clustered cache: the cluster may already hold a copy of the room
     * with the occupants of other nodes, which this node's copy would replace.
     *
     * Returns at once when FMUC is switched off for the server: no room then holds federation state.
     */
    void joiningCluster() {
        applyToRoomsOfThisNode(false);
    }

    /**
     * Tells the FMUC handler of each room of this node that has federation switched on to apply its settings again,
     * because this node left a cluster or clustering was switched on or off without this node joining or leaving one
     * (R81). A node that leaves a cluster while clustering stays enabled keeps its rooms from federating; once
     * clustering is switched off, a room joins its outbound peer again. Only the rooms in the memory of this node are
     * told: the coordinator of this node holds state only for those. Each room is put into the room cache afterwards,
     * which after leaving a cluster is a cache of this node only.
     *
     * Returns at once when FMUC is switched off for the server: no room then holds federation state.
     */
    void clusteringChanged() {
        applyToRoomsOfThisNode(true);
    }

    /**
     * Tells each room of this node to apply its settings again when {@code clustering.enabled} was set or removed, on a
     * task engine thread, away from the thread that changed the configuration. A room is put into the room cache
     * afterwards only while clustering is not started: once it is, the cache is the cluster's, and the cluster's copy
     * of a room, with the occupants of other nodes, must not be replaced by this node's copy. Joining or leaving a
     * cluster that follows the change tells the rooms again.
     *
     * @param property the name of the XML property that changed.
     */
    private void clusteringPropertyChanged(@Nonnull final String property) {
        if (!ClusterManager.CLUSTER_PROPERTY_NAME.equals(property)) {
            return;
        }
        TaskEngine.getInstance().submit(() -> applyToRoomsOfThisNode(!ClusterManager.isClusteringStarted()));
    }

    private void applyToRoomsOfThisNode(final boolean syncToCache) {
        if (!FMUCServiceCoordinator.FMUC_ENABLED.getValue()) {
            return;
        }
        for (final String roomName : new ArrayList<>(rooms.getLocalRooms().keySet())) {
            final Lock lock = service.getChatRoomLock(roomName);
            lock.lock();
            try {
                final MUCRoom room = rooms.getLocalRooms().get(roomName);
                if (room == null || !room.isFmucEnabled()) {
                    continue;
                }
                handlerFor(room).applyConfigurationChanges();
                if (syncToCache) {
                    // Ensure that other cluster nodes see the changes applied by the method above.
                    service.syncChatRoom(room);
                }
            } catch (final RuntimeException e) {
                Log.warn("Unable to apply the federation settings of room '{}' after clustering changed on this node.", roomName, e);
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Checks whether an occupant is known through another node of a federated room (XEP-0289), rather than having
     * joined a room of this service directly. With FMUC switched off for the server, no room has such occupants and no
     * room is looked up.
     *
     * The room is read without taking its lock: its occupant list can be read while it changes.
     *
     * @param occupant The occupant.
     * @return true when the occupant is known through another FMUC node.
     */
    boolean isKnownThroughFmucNode(@Nonnull final OccupantManager.Occupant occupant) {
        if (!FMUCServiceCoordinator.FMUC_ENABLED.getValue()) {
            return false;
        }
        final MUCRoom room = rooms.getLocalRooms().get(occupant.getRoomName());
        if (room == null) {
            return false;
        }
        // An occupant is one session on one route into the room. Its address alone does not say which: the same full
        // address can have joined directly and be known through a node, under two nicknames (R24, R45).
        final String nickname = occupant.getNickname();
        final List<MUCOccupant> named = room.getOccupants().stream()
            .filter(candidate -> occupant.getRealJID().equals(candidate.getUserAddress()))
            .filter(candidate -> nickname == null || nickname.equalsIgnoreCase(candidate.getNickname()))
            .toList();
        return !named.isEmpty() && named.stream().allMatch(MUCOccupant::isRemoteFmuc);
    }
}
