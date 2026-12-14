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

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.RoutingTable;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.disco.IQDiscoInfoHandler;
import org.jivesoftware.openfire.disco.IQDiscoItemsHandler;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.withSettings;

/**
 * Verifies that the server-wide parts of FMUC belong to one group chat service each: shutting down one service leaves
 * the sending of another service's rooms running, and the ticker of each service acts only on that service's rooms.
 *
 * @author Matthew Vivian
 */
public class FMUCServiceCoordinatorTest
{
    private static final JID NORTH = new JID("orchard@rooms.north.example");
    private static final JID WEST = new JID("quay@chat.west.example");
    private static final JID EAST = new JID("mill@chat.east.example");
    private static final JID SOUTH = new JID("pier@chat.south.example");
    private static final JID ADA = new JID("ada@" + Fixtures.XMPP_DOMAIN + "/laptop");

    private static final List<Packet> routed = Collections.synchronizedList(new ArrayList<>());

    /**
     * Released by a test to let a send to WEST, which blocks until then, complete.
     */
    private static volatile CountDownLatch releaseWest = new CountDownLatch(0);

    /**
     * Counted down once a send to WEST is blocked.
     */
    private static volatile CountDownLatch westBlocked = new CountDownLatch(1);

    /**
     * Set when a blocked send to WEST was interrupted.
     */
    private static final AtomicBoolean westInterrupted = new AtomicBoolean(false);

    private MultiUserChatServiceImpl serviceA;
    private MultiUserChatServiceImpl serviceB;

    @BeforeAll
    public static void startServer() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        org.jivesoftware.util.cache.CacheFactory.initialize();
        final XMPPServer server = Fixtures.mockXMPPServer();
        doReturn(mock(MultiUserChatManager.class, withSettings().lenient())).when(server).getMultiUserChatManager();
        final PacketRouter router = mock(PacketRouter.class, invocation -> {
            for (final Object argument : invocation.getArguments()) {
                if (argument instanceof Packet packet) {
                    if (WEST.equals(packet.getTo())) {
                        westBlocked.countDown();
                        try {
                            releaseWest.await();
                        } catch (final InterruptedException e) {
                            westInterrupted.set(true);
                            Thread.currentThread().interrupt();
                        }
                    }
                    routed.add(packet.createCopy());
                }
            }
            return null;
        });
        doReturn(router).when(server).getPacketRouter();
        doReturn(mock(RoutingTable.class, withSettings().lenient())).when(server).getRoutingTable();
        doReturn(mock(IQDiscoItemsHandler.class, withSettings().lenient())).when(server).getIQDiscoItemsHandler();
        doReturn(mock(IQDiscoInfoHandler.class, withSettings().lenient())).when(server).getIQDiscoInfoHandler();
        doReturn(org.jivesoftware.openfire.cluster.NodeID.getInstance(new byte[] {1})).when(server).getNodeID();
        //noinspection deprecation
        XMPPServer.setInstance(server);
        MultiUserChatManager.MASTER_KEY.setValue("a-site-key-for-occupant-ids");
    }

    @AfterAll
    public static void stopServer() {
        FMUCHandler.FMUC_ENABLED.setValue(FMUCHandler.FMUC_ENABLED.getDefaultValue());
        Fixtures.clearExistingProperties();
    }

    @BeforeEach
    public void createTwoServices() {
        FMUCHandler.FMUC_ENABLED.setValue(true);
        routed.clear();
        releaseWest = new CountDownLatch(0);
        westBlocked = new CountDownLatch(1);
        westInterrupted.set(false);
        serviceA = new MultiUserChatServiceImpl(1L, "talk", null, false);
        serviceB = new MultiUserChatServiceImpl(2L, "chat", null, false);
        serviceA.initialize(XMPPServer.getInstance());
        serviceB.initialize(XMPPServer.getInstance());
    }

    @AfterEach
    public void tearDown() {
        releaseWest.countDown();
        serviceA.shutdown();
        serviceB.shutdown();
        FMUCHandler.FMUC_ENABLED.setValue(FMUCHandler.FMUC_ENABLED.getDefaultValue());
        routed.clear();
    }

    /**
     * Creates a room on a service, with FMUC switched on, that permits the given rooms to join it, and puts it in the
     * service's memory.
     */
    private static MUCRoom federatedRoom(final MultiUserChatServiceImpl service, final JID... permitted) throws Exception {
        final MUCRoom room = new MUCRoom(service, "harbour-" + UUID.randomUUID());
        room.addFirstOwner(ADA.asBareJID());
        room.unlock(Affiliation.owner);
        room.setFmucEnabled(true);
        room.setFmucInboundNodes(Set.of(permitted));
        final Field manager = MultiUserChatServiceImpl.class.getDeclaredField("localMUCRoomManager");
        manager.setAccessible(true);
        final Object localRooms = manager.get(service);
        final Method add = localRooms.getClass().getDeclaredMethod("add", MUCRoom.class);
        add.setAccessible(true);
        add.invoke(localRooms, room);
        return room;
    }

    /**
     * Tells a room, holding its lock as the service does, that a room on its permitted list pinged it. As the two have
     * no federation, the room queues an end notice to it (R60).
     */
    private static void pingedBy(final MUCRoom room, final JID from) {
        final Lock lock = room.getMUCService().getChatRoomLock(room.getName());
        lock.lock();
        try {
            room.getFmucHandler().probeReceived(from);
        } finally {
            lock.unlock();
        }
    }

    private static List<JID> endNoticesSentTo(final JID... addresses) throws InterruptedException {
        final Set<JID> wanted = Set.of(addresses);
        final long until = System.currentTimeMillis() + 5_000;
        List<JID> found;
        do {
            synchronized (routed) {
                found = routed.stream().filter(FMUCTestHarness::isEndNotice).map(Packet::getTo).filter(wanted::contains).distinct().collect(Collectors.toList());
            }
            if (found.size() == wanted.size()) {
                return found;
            }
            Thread.sleep(20);
        } while (System.currentTimeMillis() < until);
        return found;
    }

    @Test
    public void shuttingDownOneServiceLeavesAnotherServicesSendingRunning() throws Exception {
        // Arrange: a room of service B is in the middle of sending (its send to WEST blocks), with more queued behind it.
        final MUCRoom roomB = federatedRoom(serviceB, WEST, EAST, SOUTH);
        releaseWest = new CountDownLatch(1);
        pingedBy(roomB, WEST);
        assertTrue(westBlocked.await(5, TimeUnit.SECONDS), "scenario: the room of service B must be sending to WEST");
        pingedBy(roomB, EAST);

        // Act: service A shuts down while service B's room is sending; then the send completes, and B's room sends again.
        final Thread shutdown = new Thread(serviceA::shutdown);
        shutdown.start();
        shutdown.join(TimeUnit.SECONDS.toMillis(15));
        releaseWest.countDown();
        pingedBy(roomB, SOUTH);

        // Assert
        final List<JID> sent = endNoticesSentTo(WEST, EAST, SOUTH);
        assertAll(
            () -> assertFalse(shutdown.isAlive(), "the shutdown of service A must end"),
            () -> assertFalse(westInterrupted.get(), "shutting down service A must not interrupt a send of a room of service B"),
            () -> assertEquals(Set.of(WEST, EAST, SOUTH), Set.copyOf(sent), "the room of service B must send what it queued before, during and after service A shut down: " + routed));
    }

    @Test
    public void eachServiceTicksOnlyItsOwnRooms() throws Exception {
        // Arrange: a room of each service is Federated with its outbound peer, so that each has a deadline.
        final MUCRoom roomA = federatedRoom(serviceA);
        final MUCRoom roomB = federatedRoom(serviceB);
        final List<Thread> ticksOfA = watchTicks(roomA);
        final List<Thread> ticksOfB = watchTicks(roomB);
        federateWithOutboundPeer(roomA);
        federateWithOutboundPeer(roomB);

        // Act: the ticker of service A runs once, on this thread.
        serviceA.getFmucCoordinator().getTicker().tickAll();

        // Assert
        final Thread self = Thread.currentThread();
        assertAll(
            () -> assertEquals(Set.of(roomA.getJID()), Set.copyOf(serviceA.getFmucCoordinator().getTicker().getRooms()), "the ticker of service A must hold only the room of service A"),
            () -> assertEquals(Set.of(roomB.getJID()), Set.copyOf(serviceB.getFmucCoordinator().getTicker().getRooms()), "the ticker of service B must hold only the room of service B"),
            () -> assertEquals(1, ticksOfA.stream().filter(self::equals).count(), "a run of the ticker of service A must tell the room of service A the time, once"),
            () -> assertEquals(0, ticksOfB.stream().filter(self::equals).count(), "a run of the ticker of service A must not tell the room of service B the time"));
    }

    /**
     * Replaces the FMUC handler of a room with one that records the thread on which it is told the time.
     */
    private static List<Thread> watchTicks(final MUCRoom room) throws Exception {
        final List<Thread> threads = Collections.synchronizedList(new ArrayList<>());
        final FMUCHandler handler = spy(room.getFmucHandler());
        doAnswer(invocation -> {
            threads.add(Thread.currentThread());
            return invocation.callRealMethod();
        }).when(handler).tick(any(Instant.class));
        final Field handlerField = MUCRoom.class.getDeclaredField("fmucHandler");
        handlerField.setAccessible(true);
        handlerField.set(room, handler);
        return threads;
    }

    /**
     * Gives a room an outbound peer with which it is Federated, and has it apply its settings, holding its lock as the
     * service does. A Federated room has a deadline, as its link is probed when idle (R58).
     */
    private static void federateWithOutboundPeer(final MUCRoom room) throws Exception {
        room.setFmucOutboundNode(NORTH);
        final Field stateField = FMUCHandler.class.getDeclaredField("state");
        stateField.setAccessible(true);
        final FMUCState state = (FMUCState) stateField.get(room.getFmucHandler());
        final FMUCFederation outbound = new FMUCFederation(NORTH, FMUCFederation.Role.JOINING);
        outbound.joinRequested(Instant.now().minusSeconds(60), FMUCSettings.defaults());
        outbound.joinCompleted(Instant.now().minusSeconds(60));
        state.setOutbound(outbound);
        final Lock lock = room.getMUCService().getChatRoomLock(room.getName());
        lock.lock();
        try {
            room.getFmucHandler().applyConfigurationChanges();
        } finally {
            lock.unlock();
        }
    }
}
