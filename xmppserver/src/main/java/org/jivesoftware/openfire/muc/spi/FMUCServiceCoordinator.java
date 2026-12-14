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
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.jivesoftware.util.TaskEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.Lock;

/**
 * Owns the parts of FMUC (XEP-0289) that serve every room of one group chat service: the routing of the stanzas that
 * other FMUC nodes send to the rooms, the probes from other rooms and the answers to this service's probes, the errors
 * that peers return, the ticker that tells the rooms the time, the thread that sends what the rooms queue, and the
 * source that tells the rooms when a server-to-server session closes.
 *
 * Each service has one coordinator, which it creates with itself and reaches through one call at each point where FMUC
 * is involved. The coordinator is started when the service is initialised and stopped when it shuts down; stopping it
 * affects that service only.
 *
 * Every room is acted on as the other entry points of the service act on a room: its lock is taken, the room is looked
 * up, its FMUC handler is called, and a change is made visible to the cluster before the lock is released. While
 * clustering is started, every room behaves as with FMUC switched off (R81); the coordinator tells the rooms of this
 * node when clustering starts or stops.
 *
 * @author Matthew Vivian
 */
final class FMUCServiceCoordinator
{
    private static final Logger Log = LoggerFactory.getLogger(FMUCServiceCoordinator.class);

    private final MultiUserChatServiceImpl service;
    private final LocalMUCRoomManager rooms;
    private final FMUCTicker ticker;
    private final FMUCSendExecutor sendExecutor;

    /**
     * Tells the rooms that a server-to-server session closed (R58). Null until the coordinator is started.
     */
    private FMUCLinkCloseSource linkCloseSource;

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
        this.ticker = new FMUCTicker(service);
        this.sendExecutor = new FMUCSendExecutor(service.getServiceName());
    }

    /**
     * Returns the coordinator of the service of a room, or null when the service is not one that has a coordinator.
     *
     * @param service the service of a room.
     * @return the coordinator, or null.
     */
    @Nullable
    static FMUCServiceCoordinator of(@Nullable final MultiUserChatService service) {
        return service instanceof MultiUserChatServiceImpl impl ? impl.getFmucCoordinator() : null;
    }

    // ================================================================================================================
    // Life cycle
    // ================================================================================================================

    /**
     * Starts the parts that run on their own: the source of server-to-server closes, and the ticker when a room of the
     * service has a deadline (otherwise it schedules its task once one has). The send thread starts when a room first
     * queues a stanza.
     */
    synchronized void start() {
        // R58: a closed server-to-server session makes a Federated room of this service probe its peer. The source
        // registers a close listener on the connection of each server session that is announced as created; that close
        // listener returns at once while FMUC is switched off for the server. Rooms are acted on by the task engine,
        // not by the thread that closes the connection, and only rooms in memory are looked at.
        if (linkCloseSource == null) {
            linkCloseSource = new FederationServerSessionListener(service.getServiceDomain(), ticker::getRooms,
                service::getChatRoomLock, rooms::get, service::syncChatRoom, TaskEngine.getInstance()::submit);
            linkCloseSource.start();
        }
        ticker.start();
    }

    /**
     * Stops the parts of this service: the source of server-to-server closes, the ticker, and the send thread, once
     * what the rooms queued is sent. The parts of other services are not affected.
     */
    void stop() {
        synchronized (this) {
            if (linkCloseSource != null) {
                linkCloseSource.stop();
                linkCloseSource = null;
            }
        }
        ticker.stop();
        sendExecutor.shutdown();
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
     * Returns the executor that sends what the rooms of the service queue.
     *
     * @return the executor.
     */
    @Nonnull
    FMUCSendExecutor getSendExecutor() {
        return sendExecutor;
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
     * @param packet the stanza that the service received.
     * @return true when the FMUC handler of a room processed the stanza.
     */
    boolean routeAnswerOrError(@Nonnull final Packet packet) {
        if (!FMUCHandler.FMUC_ENABLED.getValue()) {
            return false;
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
            final FMUCHandler handler = room.getFmucHandler();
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
        if (!FMUCHandler.FMUC_ENABLED.getValue()) {
            return false;
        }
        final JID to = iq.getTo();
        final JID from = iq.getFrom();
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
            } else if (!room.getFmucHandler().isProbeFromPeer(from)) {
                // Not for FMUC: answered by the caller as any ping.
                return false;
            } else {
                room.getFmucHandler().probeReceived(from);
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
     * traffic); with it off, nothing is sent, as before.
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
            Log.warn("Unable to process FMUC stanza, as it does not address a room: {}", packet.toXML());
            return true;
        }
        Packet answerForMissingRoom = null;
        final Lock lock = service.getChatRoomLock(roomName);
        lock.lock();
        try {
            final MUCRoom chatRoom = service.getChatRoom(roomName);
            if (chatRoom != null) {
                chatRoom.getFmucHandler().process(packet);
                // Ensure that other cluster nodes see the changes applied by the method above.
                service.syncChatRoom(chatRoom);
            } else {
                // R78: with FMUC switched on, the room that does not exist tells the sender so (a refusal for a join
                // request, an end notice for other traffic). With it off, nothing is sent, as before.
                if (FMUCHandler.FMUC_ENABLED.getValue()) {
                    // Any sender can address a room that does not exist, as often as it likes: this is answered, not
                    // warned about for each stanza (R72 limits the warnings).
                    Log.debug("Unable to process FMUC stanza, as room it's addressed to does not exist: {}", roomName);
                    answerForMissingRoom = FMUCHandler.answerForMissingRoom(packet, recipient, Instant.now());
                } else {
                    Log.warn("Unable to process FMUC stanza, as room it's addressed to does not exist: {}", roomName);
                }
            }
        } finally {
            lock.unlock();
        }
        if (answerForMissingRoom != null) {
            XMPPServer.getInstance().getPacketRouter().route(answerForMissingRoom);
        }
        return true;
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
        room.getFmucHandler().applyConfigurationChanges();
    }

    /**
     * Tells the FMUC handler of every room of the service to apply its settings again, because FMUC was switched on or
     * off for the server. Each room is looked up as for any stanza addressed to it.
     */
    void fmucSwitched() {
        service.getAllRoomNames().forEach(name -> {
            final Lock lock = service.getChatRoomLock(name);
            lock.lock();
            try {
                final MUCRoom room = service.getChatRoom(name);
                room.getFmucHandler().applyConfigurationChanges();

                // Ensure that other cluster nodes see the changes applied above.
                service.syncChatRoom(room);
            } finally {
                lock.unlock();
            }
        });
    }

    /**
     * Tells the FMUC handler of each room of this node that has federation switched on to apply its settings again,
     * because clustering started or stopped (R81). While clustering is started a room does not federate, so its
     * federations are ended; once it stops, a room joins its outbound peer again. The rooms of this node are the ones
     * whose handlers hold federation state: a copy of a room read from a clustered cache has a handler of its own.
     *
     * Returns at once when FMUC is switched off for the server: no room then holds federation state.
     */
    void clusteringChanged() {
        if (!FMUCHandler.FMUC_ENABLED.getValue()) {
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
                room.getFmucHandler().applyConfigurationChanges();
                // Ensure that other cluster nodes see the changes applied by the method above.
                service.syncChatRoom(room);
            } catch (final RuntimeException e) {
                Log.warn("Unable to apply the federation settings of room '{}' after clustering started or stopped.", roomName, e);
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
        if (!FMUCHandler.FMUC_ENABLED.getValue()) {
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
