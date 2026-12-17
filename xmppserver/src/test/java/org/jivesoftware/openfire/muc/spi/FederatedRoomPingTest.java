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
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Answers.CALLS_REAL_METHODS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

/**
 * Verifies, through the service, which pings from the bare address of a room are handled for FMUC: a ping from a room
 * that the room has a federation with, or that is its outbound peer or on its permitted list, is claimed and handed to
 * the room's handler (R54, R60); a ping to a room that does not exist is answered with item-not-found (R78); any other
 * ping is answered as before FMUC, and the room's handler is not told of it.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomPingTest
{
    private static final JID NORTH = new JID("orchard@rooms.north.example");
    private static final JID WEST = new JID("quay@chat.west.example");
    private static final JID EAST = new JID("mill@chat.east.example");
    private static final JID ADA = new JID("ada@" + Fixtures.XMPP_DOMAIN + "/laptop");

    private static final List<Packet> routed = Collections.synchronizedList(new ArrayList<>());

    private MultiUserChatServiceImpl service;
    private MUCRoom room;
    private FMUCHandler handler;

    @BeforeAll
    public static void startServer() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        org.jivesoftware.util.cache.CacheFactory.initialize();
        final XMPPServer server = Fixtures.mockXMPPServer();
        doReturn(mock(MultiUserChatManager.class, withSettings().lenient())).when(server).getMultiUserChatManager();
        final PacketRouter router = mock(PacketRouter.class, invocation -> {
            for (final Object argument : invocation.getArguments()) {
                if (argument instanceof Packet) {
                    routed.add(((Packet) argument).createCopy());
                }
            }
            return null;
        });
        doReturn(router).when(server).getPacketRouter();
        doReturn(mock(org.jivesoftware.openfire.RoutingTable.class, withSettings().lenient())).when(server).getRoutingTable();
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
    public void createFederatedRoom() throws Exception {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(true);
        service = new MultiUserChatServiceImpl(1L, "talk", null, false);
        room = new MUCRoom(service, "harbour-" + UUID.randomUUID());
        room.addFirstOwner(ADA.asBareJID());
        room.unlock(Affiliation.owner);
        room.setFmucEnabled(true);
        room.setFmucOutboundNode(NORTH);
        room.setFmucInboundNodes(Set.of(WEST));

        // The handler is watched, so that a test can tell whether it was told of a ping. A handler is built for each
        // call, over the state that the coordinator keeps for the room; this one, built over the same room and state,
        // is used for every call that the coordinator makes for the room.
        handler = spy(service.getFmucCoordinator().handlerFor(room));
        final JID watched = room.getJID();
        service.getFmucCoordinator().decorateHandlers((address, built) -> watched.equals(address) ? handler : built);

        final Field manager = MultiUserChatServiceImpl.class.getDeclaredField("localMUCRoomManager");
        manager.setAccessible(true);
        final Object localRooms = manager.get(service);
        final Method add = localRooms.getClass().getDeclaredMethod("add", MUCRoom.class);
        add.setAccessible(true);
        add.invoke(localRooms, room);
        routed.clear();
    }

    @AfterEach
    public void tearDown() {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
        service.getFmucCoordinator().stop();
        routed.clear();
    }

    private IQ ping(final JID from, final JID to) {
        final IQ ping = new IQ(IQ.Type.get, "ping-" + UUID.randomUUID());
        ping.setFrom(from);
        ping.setTo(to);
        ping.setChildElement("ping", "urn:xmpp:ping");
        return ping;
    }

    private List<Packet> routedTo(final JID address) {
        synchronized (routed) {
            return routed.stream().filter(packet -> address.equals(packet.getTo())).collect(Collectors.toList());
        }
    }

    private IQ answerTo(final IQ ping) {
        synchronized (routed) {
            return (IQ) routed.stream().filter(packet -> packet instanceof IQ && ping.getID().equals(packet.getID())).findFirst().orElse(null);
        }
    }

    /** Waits for what the FMUC send thread sends, as it sends after the service returns. */
    private List<Packet> sentByFmucTo(final JID address) throws InterruptedException {
        final long until = System.currentTimeMillis() + 5_000;
        List<Packet> found = routedTo(address).stream().filter(FMUCTestHarness::isEndNotice).collect(Collectors.toList());
        while (found.isEmpty() && System.currentTimeMillis() < until) {
            Thread.sleep(20);
            found = routedTo(address).stream().filter(FMUCTestHarness::isEndNotice).collect(Collectors.toList());
        }
        return found;
    }

    @Test
    @Tag("fmuc-R58")
    public void testPingFromAFederatedPeerIsClaimedAndCountsAsReceived() throws Exception {
        // Arrange: the room is Federated with its outbound peer.
        final Field stateField = FMUCHandler.class.getDeclaredField("state");
        stateField.setAccessible(true);
        final FMUCState state = (FMUCState) stateField.get(handler);
        final FMUCFederation outbound = new FMUCFederation(NORTH, FMUCFederation.Role.JOINING);
        outbound.joinRequested(Instant.now().minusSeconds(60), FMUCSettings.defaults());
        outbound.joinCompleted(Instant.now().minusSeconds(60));
        state.setOutbound(outbound);
        final IQ ping = ping(NORTH, room.getJID());

        // Act
        service.processPacket(ping);

        // Assert
        final IQ answer = answerTo(ping);
        assertNotNull(answer, "the ping is answered: " + routed);
        assertAll(
            () -> assertEquals(IQ.Type.result, answer.getType(), "the answer is a result"),
            () -> assertNotNull(outbound.getLastReceived(), "the ping counts as something received from the federated peer (R58)"),
            () -> assertTrue(routedTo(NORTH).stream().noneMatch(FMUCTestHarness::isEndNotice), "no end notice is sent to a federated peer: " + routedTo(NORTH)));
        verify(handler, times(1).description("the room's handler is told of a ping from its federated peer")).probeReceived(any(JID.class));
    }

    @Test
    @Tag("fmuc-R60")
    public void testPingFromAPermittedRoomWithoutAFederationIsAnsweredAndFollowedByAnEndNotice() throws Exception {
        // Arrange
        final IQ ping = ping(WEST, room.getJID());

        // Act
        service.processPacket(ping);

        // Assert
        final IQ answer = answerTo(ping);
        assertNotNull(answer, "the ping is answered: " + routed);
        final List<Packet> endNotices = sentByFmucTo(WEST);
        assertAll(
            () -> assertEquals(IQ.Type.result, answer.getType(), "the ping is answered with a result (R60)"),
            () -> assertEquals(1, endNotices.size(), "a permitted room with which there is no federation is also sent an end notice (R60): " + routedTo(WEST)));
        verify(handler, times(1).description("the room's handler is told of a ping from a permitted room")).probeReceived(any(JID.class));
    }

    @Test
    @Tag("fmuc-R60")
    public void testPingFromAnUnrelatedRoomIsAnsweredAsBeforeAndTheHandlerIsNotTold() {
        // Arrange
        final IQ ping = ping(EAST, room.getJID());

        // Act
        service.processPacket(ping);

        // Assert
        final IQ answer = answerTo(ping);
        assertNotNull(answer, "the ping is answered: " + routed);
        assertAll(
            () -> assertEquals(IQ.Type.result, answer.getType(), "a ping from a room that is neither federated, nor the outbound peer, nor permitted is answered with a result, as before FMUC"),
            () -> assertNull(answer.getError(), "the answer carries no error"),
            () -> assertEquals(List.of(answer), routedTo(EAST), "nothing but the answer is sent to that room"));
        verify(handler, never().description("the room's handler is not told of a ping from an unrelated room")).probeReceived(any(JID.class));
    }

    @Test
    @Tag("fmuc-R78")
    public void testPingToARoomThatDoesNotExistIsAnsweredWithItemNotFound() {
        // Arrange: the room is neither in memory nor in the database, which reports it as not found, as it does for a
        // room that was destroyed.
        final IQ ping = ping(NORTH, new JID("no-such-room-" + UUID.randomUUID(), room.getJID().getDomain(), null));

        // Act
        try (final MockedStatic<MUCPersistenceManager> database = mockStatic(MUCPersistenceManager.class, CALLS_REAL_METHODS)) {
            database.when(() -> MUCPersistenceManager.loadFromDB(any(MUCRoom.class))).thenThrow(new IllegalArgumentException("The room was not found in the database."));
            service.processPacket(ping);
        }

        // Assert
        final IQ answer = answerTo(ping);
        assertNotNull(answer, "the ping is answered: " + routed);
        assertAll(
            () -> assertEquals(IQ.Type.error, answer.getType(), "a ping to a room that does not exist is answered with an error (R78)"),
            () -> assertEquals(PacketError.Condition.item_not_found, answer.getError().getCondition(), "the condition is item-not-found (R78)"));
    }
}
