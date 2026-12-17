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

import org.dom4j.DocumentHelper;
import org.dom4j.QName;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.Connection;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.RoutingTable;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.disco.IQDiscoInfoHandler;
import org.jivesoftware.openfire.disco.IQDiscoItemsHandler;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.openfire.event.ServerSessionEventDispatcher;
import org.jivesoftware.openfire.session.LocalIncomingServerSession;
import org.jivesoftware.openfire.session.LocalOutgoingServerSession;
import org.jivesoftware.openfire.streammanagement.RequestingStreamManager;
import org.jivesoftware.openfire.streammanagement.StreamManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Answers.CALLS_REAL_METHODS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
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
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
        Fixtures.clearExistingProperties();
    }

    @BeforeEach
    public void createTwoServices() {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(true);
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
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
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
            new FMUCHandler(room, FMUCServiceCoordinator.of(room.getMUCService())).probeReceived(from);
        } finally {
            lock.unlock();
        }
    }

    private static List<JID> endNoticesSentTo(final JID... addresses) {
        final Set<JID> wanted = Set.of(addresses);
        return FMUCTestHarness.awaitFromAnotherThread(() -> {
            synchronized (routed) {
                return routed.stream().filter(FMUCTestHarness::isEndNotice).map(Packet::getTo).filter(wanted::contains).distinct().collect(Collectors.toList());
            }
        }, found -> found.size() == wanted.size());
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

    @Test
    public void roomThatGetsADeadlineAfterItsServiceShutDownIsToldTheTimeOnlyOnceTheServiceStartsAgain() throws Exception {
        // Arrange: service A shut down.
        final MUCRoom roomA = federatedRoom(serviceA);
        final List<Thread> ticks = watchTicks(roomA);
        serviceA.shutdown();

        // Act: a room of the service gets a deadline, time passes, and the parts of the service are started again.
        federateWithOutboundPeer(roomA);
        Thread.sleep(2_500);
        final int ticksWhileShutDown = ticks.size();
        serviceA.getFmucCoordinator().start();
        final long until = System.currentTimeMillis() + 5_000;
        while (ticks.isEmpty() && System.currentTimeMillis() < until) {
            Thread.sleep(20);
        }

        // Assert
        assertAll(
            () -> assertEquals(Set.of(roomA.getJID()), Set.copyOf(serviceA.getFmucCoordinator().getTicker().getRooms()), "scenario: the room is registered with the ticker"),
            () -> assertEquals(0, ticksWhileShutDown, "a room that registers after its service shut down must not start the ticker again"),
            () -> assertFalse(ticks.isEmpty(), "the room must be told the time once the service is started again"));
    }

    @Test
    public void tickerKnowsWhichRoomsHaveAPeerOnADomain() throws Exception {
        // Arrange: a room of service A is Federated with a room on the conference service of North.
        final MUCRoom roomA = federatedRoom(serviceA);
        federateWithOutboundPeer(roomA);
        final FMUCTicker ticker = serviceA.getFmucCoordinator().getTicker();

        // Act
        final Set<JID> onThePeersDomain = Set.copyOf(ticker.roomsWithPeerOn(Set.of("elsewhere.example", NORTH.getDomain().toUpperCase())));
        final Set<JID> onTheParentDomain = Set.copyOf(ticker.roomsWithPeerOn(Set.of("north.example")));
        final Set<JID> ofAnotherService = Set.copyOf(serviceB.getFmucCoordinator().getTicker().roomsWithPeerOn(Set.of(NORTH.getDomain())));

        // Assert
        assertAll(
            () -> assertEquals(Set.of(roomA.getJID()), onThePeersDomain, "a room with a deadline is found by the domain of its peer room's address, in any case"),
            () -> assertEquals(Set.of(), onTheParentDomain, "a domain on which the room has no peer room finds nothing"),
            () -> assertEquals(Set.of(), ofAnotherService, "the ticker of another service does not know the room"));
    }

    @Test
    public void closedSessionOfADomainWithoutAPeerRoomBuildsNoHandler() throws Exception {
        // Arrange: a room of service A is Federated with North; every handler that the coordinator builds is counted.
        final MUCRoom roomA = federatedRoom(serviceA);
        federateWithOutboundPeer(roomA);
        final List<JID> built = Collections.synchronizedList(new ArrayList<>());
        serviceA.getFmucCoordinator().decorateHandlers((address, handler) -> {
            built.add(address);
            return handler;
        });
        final LocalIncomingServerSession unrelated = mock(LocalIncomingServerSession.class, withSettings().lenient());
        doReturn(List.of("unrelated.example")).when(unrelated).getValidatedDomains();
        final LocalIncomingServerSession fromNorth = mock(LocalIncomingServerSession.class, withSettings().lenient());
        doReturn(List.of(NORTH.getDomain())).when(fromNorth).getValidatedDomains();

        // Act: a session of a domain that no room is federated with ends, and then one of the peer's domain.
        ServerSessionEventDispatcher.dispatchLifecycleEvent(unrelated, ServerSessionEventDispatcher.EventType.session_destroyed);
        Thread.sleep(300);
        final List<JID> builtForTheUnrelatedSession = new ArrayList<>(built);
        ServerSessionEventDispatcher.dispatchLifecycleEvent(fromNorth, ServerSessionEventDispatcher.EventType.session_destroyed);
        final long until = System.currentTimeMillis() + 5_000;
        while (built.isEmpty() && System.currentTimeMillis() < until) {
            Thread.sleep(20);
        }

        // Assert
        assertAll(
            () -> assertEquals(List.of(), builtForTheUnrelatedSession, "a session that served no domain on which a room has a peer must not have a handler built for any room"),
            () -> assertEquals(List.of(roomA.getJID()), new ArrayList<>(built), "scenario: a session of the peer's domain reaches the room's handler"));
    }

    private static FMUCFederation.Phase outboundPhaseOf(final MUCRoom room) {
        return new FMUCHandler(room, FMUCServiceCoordinator.of(room.getMUCService())).getOutboundFederation().getPhase();
    }

    private static Presence presenceFrom(final MUCRoom room, final JID peer) {
        final Presence presence = new Presence();
        presence.setID("p-" + UUID.randomUUID());
        presence.setFrom(new JID(room.getJID().getNode(), room.getJID().getDomain(), "Ada"));
        presence.setTo(new JID(peer.getNode(), peer.getDomain(), "Ada"));
        return presence;
    }

    @Test
    public void presenceThatStreamManagementDropsInterruptsTheFederationOfTheRoomThatSentIt() throws Exception {
        // Arrange: a room of each service is Federated with North; Stream Management tracks a presence of the room of service A.
        final MUCRoom roomA = federatedRoom(serviceA);
        final MUCRoom roomB = federatedRoom(serviceB);
        federateWithOutboundPeer(roomA);
        federateWithOutboundPeer(roomB);
        final LocalOutgoingServerSession session = mock(LocalOutgoingServerSession.class, withSettings().lenient());
        doReturn(mock(Connection.class, withSettings().lenient())).when(session).getConnection();
        doReturn(true).when(session).isAuthenticated();
        final java.lang.reflect.Constructor<RequestingStreamManager> constructor = RequestingStreamManager.class.getDeclaredConstructor(org.jivesoftware.openfire.session.LocalSession.class);
        constructor.setAccessible(true);
        final RequestingStreamManager streamManager = constructor.newInstance(session);
        streamManager.requestEnable(StreamManager.NAMESPACE_V3);
        streamManager.process(DocumentHelper.createElement(QName.get("enabled", StreamManager.NAMESPACE_V3)));
        assertTrue(streamManager.isEnabled(), "scenario: Stream Management must be enabled on the session");
        streamManager.sentStanza(presenceFrom(roomA, NORTH));

        // Act: the session is closed with the presence unacknowledged, and nothing is sent again: the presence is dropped.
        streamManager.abandon();
        streamManager.onClose(XMPPServer.getInstance().getPacketRouter(), new JID(Fixtures.XMPP_DOMAIN));

        // Assert: the room is told away from the thread that closed the session.
        FMUCTestHarness.awaitFromAnotherThread(() -> outboundPhaseOf(roomA), phase -> phase != FMUCFederation.Phase.FEDERATED);
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.WAITING, outboundPhaseOf(roomA), "a presence of a room that Stream Management dropped unacknowledged must interrupt that room's federation with the room it was sent to, so that a join repairs it"),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, outboundPhaseOf(roomB), "the federation of a room of another service, which sent nothing that was dropped, must stand"));
    }

    @Test
    public void droppedStanzaThatIsNotAPresenceOfARoomOfTheServiceIsNotTaken() throws Exception {
        // Arrange
        final MUCRoom roomA = federatedRoom(serviceA);
        final MUCRoom roomB = federatedRoom(serviceB);
        federateWithOutboundPeer(roomA);
        federateWithOutboundPeer(roomB);
        final Message message = groupchatMessageOf(roomA, "a message, for which Stream Management returns an error");
        message.setTo(NORTH);
        final Presence toAnotherRoom = presenceFrom(roomA, WEST);
        final Presence error = presenceFrom(roomA, NORTH);
        error.setType(Presence.Type.error);

        // Act
        final FMUCServiceCoordinator coordinator = serviceA.getFmucCoordinator();
        final boolean ofAnotherService = coordinator.stanzaDropped(presenceFrom(roomB, NORTH));
        final boolean notAPresence = coordinator.stanzaDropped(message);
        final boolean anErrorPresence = coordinator.stanzaDropped(error);
        final boolean toARoomWithoutAFederation = coordinator.stanzaDropped(toAnotherRoom);

        // Assert
        assertAll(
            () -> assertFalse(ofAnotherService, "a presence of a room of another service is not for this service"),
            () -> assertFalse(notAPresence, "a message is not taken: an error is returned for it"),
            () -> assertFalse(anErrorPresence, "an error presence is not taken"),
            () -> assertFalse(toARoomWithoutAFederation, "a presence to a room with which the room has no federation is not taken"),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, outboundPhaseOf(roomA), "none of them changes the federation of the room"),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, outboundPhaseOf(roomB), "nor that of the room of the other service"));
    }

    @Test
    public void fmucSwitchedSkipsARoomThatIsGone() throws Exception {
        // Arrange: a room of service A is Federated with its outbound peer; the database lists another room, which is
        // deleted before the switch reaches it, so that it can no longer be loaded.
        final MUCRoom room = federatedRoom(serviceA);
        federateWithOutboundPeer(room);
        final String gone = "gone-" + UUID.randomUUID();
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(false);

        // Act
        final Throwable thrown;
        try (final MockedStatic<MUCPersistenceManager> database = mockStatic(MUCPersistenceManager.class, CALLS_REAL_METHODS)) {
            database.when(() -> MUCPersistenceManager.loadRoomNamesFromDB(serviceA)).thenReturn(List.of(gone, room.getName()));
            database.when(() -> MUCPersistenceManager.loadFromDB(any(MUCRoom.class))).thenThrow(new IllegalArgumentException("The room was not found in the database."));
            thrown = catchThrowable(() -> serviceA.getFmucCoordinator().fmucSwitched());
        }

        // Assert
        assertAll(
            () -> assertNull(thrown, "a room that is gone when the switch reaches it must be skipped: " + thrown),
            () -> assertTrue(new FMUCHandler(room, FMUCServiceCoordinator.of(room.getMUCService())).getFederationStatus().isEmpty(), "the switch must still reach the room that exists, which ends its federation"));
    }

    @Test
    public void roomWithFmucOffAllocatesNoFederationState() throws Exception {
        // Arrange: a room of service A with federation switched off, while FMUC is switched on for the server.
        final MUCRoom room = federatedRoom(serviceA);
        room.setFmucEnabled(false);

        // Act: the room sends a message with FMUC off for the room, then with FMUC off for the server.
        final int created;
        try (final MockedConstruction<FMUCState> states = mockConstruction(FMUCState.class)) {
            room.send(groupchatMessageOf(room, "said with federation off for the room"), room.getSelfRepresentation());
            room.setFmucEnabled(true);
            FMUCServiceCoordinator.FMUC_ENABLED.setValue(false);
            room.send(groupchatMessageOf(room, "said with FMUC off for the server"), room.getSelfRepresentation());
            created = states.constructed().size();
        }

        // Assert
        assertAll(
            () -> assertEquals(0, created, "a message in a room whose FMUC is off must not build federation state for the room"),
            () -> assertNull(serviceA.getFmucCoordinator().getStateStore().get(room.getJID()), "a room whose FMUC is off must have no state in the store"));
    }

    private static Message groupchatMessageOf(final MUCRoom room, final String body) {
        final Message message = new Message();
        message.setType(Message.Type.groupchat);
        message.setFrom(new JID(room.getJID().getNode(), room.getJID().getDomain(), "Ada"));
        message.setTo(room.getJID());
        message.setBody(body);
        return message;
    }

    private static Throwable catchThrowable(final Runnable action) {
        try {
            action.run();
            return null;
        } catch (final Throwable t) {
            return t;
        }
    }

    /**
     * Has the coordinator of the room's service use, for the room, an FMUC handler that records the thread on which it
     * is told the time. The handler is built over the same room and state as the coordinator's own.
     */
    private static List<Thread> watchTicks(final MUCRoom room) {
        final List<Thread> threads = Collections.synchronizedList(new ArrayList<>());
        final FMUCServiceCoordinator coordinator = ((MultiUserChatServiceImpl) room.getMUCService()).getFmucCoordinator();
        final FMUCHandler handler = spy(coordinator.handlerFor(room));
        doAnswer(invocation -> {
            threads.add(Thread.currentThread());
            return invocation.callRealMethod();
        }).when(handler).tick(any(Instant.class));
        final JID watched = room.getJID();
        coordinator.decorateHandlers((address, built) -> watched.equals(address) ? handler : built);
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
        final FMUCState state = (FMUCState) stateField.get(new FMUCHandler(room, FMUCServiceCoordinator.of(room.getMUCService())));
        final FMUCFederation outbound = new FMUCFederation(NORTH, FMUCFederation.Role.JOINING);
        outbound.joinRequested(Instant.now().minusSeconds(60), FMUCSettings.defaults());
        outbound.joinCompleted(Instant.now().minusSeconds(60));
        state.setOutbound(outbound);
        final Lock lock = room.getMUCService().getChatRoomLock(room.getName());
        lock.lock();
        try {
            new FMUCHandler(room, FMUCServiceCoordinator.of(room.getMUCService())).applyConfigurationChanges();
        } finally {
            lock.unlock();
        }
    }

    @Test
    public void idleChecksTellTheOccupantThatJoinedDirectlyFromOneKnownThroughANodeUnderTheSameAddress() throws Exception {
        // Arrange: WEST announced a user of a third domain as DeeW; the same client then joined the room directly as Dee.
        final MUCRoom room = federatedRoom(serviceA, WEST);
        final JID dee = new JID("dee@third.example/tab");
        final Presence announced = new Presence();
        announced.setFrom(new JID(WEST.getNode(), WEST.getDomain(), "DeeW"));
        announced.addChildElement("x", FMUCTestHarness.MUC_USER_NS).addElement("item").addAttribute("role", "participant").addAttribute("affiliation", "none");
        org.jivesoftware.openfire.muc.MUCRoomFMUCAdapter.of(room, FMUCRoom.Access.GRANTED)
            .admitRemoteOccupant(WEST, dee, "DeeW", org.jivesoftware.openfire.muc.Role.participant, Affiliation.none, announced);
        final Presence join = new Presence();
        join.setFrom(dee);
        join.setTo(new JID(room.getJID().getNode(), room.getJID().getDomain(), "Dee"));
        join.addChildElement("x", FMUCTestHarness.MUC_NS);
        room.joinRoom("Dee", null, null, dee, join);
        final FMUCServiceCoordinator coordinator = serviceA.getFmucCoordinator();

        // Act
        final boolean direct = coordinator.isKnownThroughFmucNode(new OccupantManager.Occupant(room.getName(), "Dee", dee));
        final boolean throughNode = coordinator.isKnownThroughFmucNode(new OccupantManager.Occupant(room.getName(), "DeeW", dee));

        // Assert
        assertAll(
            () -> assertFalse(direct, "the occupant that joined directly is checked for idleness here"),
            () -> assertTrue(throughNode, "the occupant known through a node is left to that node, and is never pinged at its real address"));
    }

    private static final JID MISSING_ROOM = new JID("nowhere", "talk." + Fixtures.XMPP_DOMAIN, null);

    private static IQ fmucIqRequestToMissingRoom() {
        return FMUCTestHarness.iq("<iq type='get' id='iq-missing' from='" + WEST + "/Cy' to='" + MISSING_ROOM + "/Ada'><vCard xmlns='vcard-temp'/>"
            + "<fmuc xmlns='" + FMUCTestHarness.FMUC_NS + "' from='cy@west.example/phone'/></iq>");
    }

    private static List<Packet> routedTo(final JID address) {
        synchronized (routed) {
            return routed.stream().filter(packet -> address.equals(packet.getTo())).collect(Collectors.toList());
        }
    }

    @Test
    public void iqRequestWithAnFmucElementToAMissingRoomIsAnsweredWithItemNotFound() {
        final Packet answer = FMUCServiceCoordinator.answerForMissingRoom(fmucIqRequestToMissingRoom(), MISSING_ROOM, Instant.now(), true);

        assertAll(
            () -> assertTrue(answer instanceof IQ && ((IQ) answer).getType() == IQ.Type.error, "an IQ request to a room that does not exist is answered with an error (RFC 6120 section 8.2.3): " + answer),
            () -> assertEquals(PacketError.Condition.item_not_found, answer.getError().getCondition(), "with FMUC on, the room is not found"),
            () -> assertEquals("iq-missing", answer.getID(), "the answer carries the id of the request"),
            () -> assertEquals(new JID(WEST + "/Cy"), answer.getTo(), "the answer goes to the address the request came from"));
    }

    @Test
    public void iqRequestWithAnFmucElementToAMissingRoomIsAnsweredWithServiceUnavailableWhenFmucIsOff() {
        final Packet answer = FMUCServiceCoordinator.answerForMissingRoom(fmucIqRequestToMissingRoom(), MISSING_ROOM, Instant.now(), false);

        assertAll(
            () -> assertTrue(answer instanceof IQ && ((IQ) answer).getType() == IQ.Type.error, "with FMUC off an IQ request to a room that does not exist is still answered with an error: " + answer),
            () -> assertEquals(PacketError.Condition.service_unavailable, answer.getError().getCondition(), "with FMUC off, the service does not offer FMUC"));
    }

    @Test
    public void presenceWithAnFmucElementToAMissingRoomIsNotAnsweredWhenFmucIsOff() {
        final Presence join = FMUCTestHarness.presence("<presence from='" + WEST + "/Cy' to='" + MISSING_ROOM + "/Cy'>"
            + "<fmuc xmlns='" + FMUCTestHarness.FMUC_NS + "' from='cy@west.example/phone' initial='true'/><x xmlns='http://jabber.org/protocol/muc'/></presence>");

        assertNull(FMUCServiceCoordinator.answerForMissingRoom(join, MISSING_ROOM, Instant.now(), false), "with FMUC off nothing but an IQ request is answered, as before");
    }

    @Test
    public void stanzasWithAnFmucElementToTheServiceItselfAreWarnedAboutAtMostOnceAMinuteWithoutTheStanza() {
        // Arrange: any sender can address the service itself, as often as it likes.
        final JID service = new JID(null, "talk." + Fixtures.XMPP_DOMAIN, null);
        final String sender = "flood-" + System.nanoTime() + ".example";
        final List<Presence> stanzas = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            stanzas.add(FMUCTestHarness.presence("<presence from='" + sender + "/x' to='" + service + "'>"
                + "<fmuc xmlns='" + FMUCTestHarness.FMUC_NS + "' from='cy@" + sender + "/phone'/><status>chosen by the sender " + i + "</status></presence>"));
        }

        // Act
        final List<Boolean> claimed = new ArrayList<>();
        final List<String> warnings = FMUCTestHarness.warningsLoggedDuring(() -> stanzas.forEach(stanza -> claimed.add(serviceA.getFmucCoordinator().processFmucStanza(stanza))));

        // Assert
        assertAll(
            () -> assertTrue(claimed.stream().allMatch(Boolean::booleanValue), "each stanza is claimed as an FMUC stanza"),
            () -> assertTrue(warnings.size() <= 1, "a sender must not be able to fill the log: " + warnings),
            () -> assertTrue(warnings.stream().noneMatch(line -> line.contains("chosen by the sender")), "what the sender wrote is not logged at WARN: " + warnings));
    }

    @Test
    public void joinRequestToAServerWithFmucOffIsClaimedAndNotAnsweredAsAnOrdinaryJoin() throws Exception {
        // Arrange: an Openfire peer with FMUC off for the server, whose room exists.
        final MUCRoom room = federatedRoom(serviceA, WEST);
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(false);
        final Presence join = FMUCTestHarness.presence("<presence from='" + WEST + "/Cy' to='" + room.getJID() + "/Cy'>"
            + "<fmuc xmlns='" + FMUCTestHarness.FMUC_NS + "' from='cy@west.example/phone' initial='true'/><x xmlns='http://jabber.org/protocol/muc'/></presence>");

        // Act
        final boolean claimed = serviceA.getFmucCoordinator().processFmucStanza(join);

        // Assert: nothing without an 'fmuc' element goes back, which the joining room would take as a server without FMUC.
        assertAll(
            () -> assertTrue(claimed, "a join request is claimed as an FMUC stanza, so that the room does not take it as an ordinary join"),
            () -> assertTrue(routedTo(new JID(WEST + "/Cy")).isEmpty() && routedTo(WEST).isEmpty(), "nothing is sent back: " + routed));
    }

    @Test
    public void joinRequestToAMissingRoomIsRefusedWithAnFmucElement() {
        // Arrange: an Openfire peer with FMUC on, where the room does not exist.
        final Presence join = FMUCTestHarness.presence("<presence from='" + WEST + "/Cy' to='" + MISSING_ROOM + "/Cy'>"
            + "<fmuc xmlns='" + FMUCTestHarness.FMUC_NS + "' from='cy@west.example/phone' initial='true'/><x xmlns='http://jabber.org/protocol/muc'/></presence>");

        // Act
        final Packet answer = FMUCServiceCoordinator.answerForMissingRoom(join, MISSING_ROOM, Instant.now(), true);

        // Assert
        assertAll(
            () -> assertTrue(answer != null && FMUCTestHarness.isRefusal(answer), "the join request is refused (R78): " + answer),
            () -> assertEquals(1, FMUCTestHarness.fmucs(answer).size(), "the refusal carries an 'fmuc' element, so the joining room does not take it as a server without FMUC"));
    }
}
