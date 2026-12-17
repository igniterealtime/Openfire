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
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.Lock;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

/**
 * Verifies the store in which the coordinator of a group chat service keeps the federation state of its rooms, by room
 * address: the state, including an answer to a join request that is in progress, can be serialised (so that the store
 * can later be shared between cluster nodes), and a room that is destroyed or for which FMUC is switched off leaves no
 * state behind (R1).
 *
 * @author Matthew Vivian
 */
public class FMUCStateStoreTest
{
    private static final JID NORTH = new JID("orchard@rooms.north.example");
    private static final JID ADA = new JID("ada@" + Fixtures.XMPP_DOMAIN + "/laptop");

    private MultiUserChatServiceImpl service;

    @BeforeAll
    public static void startServer() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        org.jivesoftware.util.cache.CacheFactory.initialize();
        final XMPPServer server = Fixtures.mockXMPPServer();
        doReturn(mock(MultiUserChatManager.class, withSettings().lenient())).when(server).getMultiUserChatManager();
        doReturn(mock(PacketRouter.class, withSettings().lenient())).when(server).getPacketRouter();
        doReturn(mock(RoutingTable.class, withSettings().lenient())).when(server).getRoutingTable();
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
    public void createService() {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(true);
        service = new MultiUserChatServiceImpl(1L, "talk", null, false);
    }

    @AfterEach
    public void tearDown() {
        service.getFmucCoordinator().stop();
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
    }

    @Test
    public void pendingAnswerIsSerialisable() throws Exception {
        // Arrange: a room awaits the complete answer to its join request, of which a presence, a history message and
        // live traffic have arrived.
        final JID author = new JID("ada@north.example/laptop");
        final Presence presence = new Presence();
        presence.setFrom(new JID("orchard@rooms.north.example/Bea"));
        presence.setStatus("Present");
        final Message history = new Message();
        history.setType(Message.Type.groupchat);
        history.setBody("Earlier");
        history.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "2026-12-01T10:00:00Z");
        final Message live = new Message();
        live.setType(Message.Type.groupchat);
        live.setBody("Now");
        final FMUCState state = new FMUCState();
        state.pending = new FMUCState.PendingAnswer(author, "Ada", "fmuc-join-1");
        state.pending.presences.put(new JID("bea@north.example/phone"), presence);
        state.pending.history.add(history);
        state.pending.held.add(live);
        state.pending.sawTimestamp = true;

        // Act
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (final ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(state);
        }
        final FMUCState copy;
        try (final ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            copy = (FMUCState) in.readObject();
        }

        // Assert
        final FMUCState.PendingAnswer pending = copy.pending;
        assertNotNull(pending, "the answer that is in progress must be part of the serialised state");
        final List<Presence> presences = List.copyOf(pending.presences.values());
        final List<Message> messages = pending.history;
        final List<Packet> held = pending.held;
        assertAll(
            () -> assertEquals(author, pending.requestAuthor, "the author of the join request is kept"),
            () -> assertEquals("Ada", pending.requestNickname, "the nickname of the join request is kept"),
            () -> assertEquals("fmuc-join-1", pending.requestId, "the id of the join request is kept"),
            () -> assertTrue(pending.sawTimestamp, "whether the peer sent a timestamp is kept"),
            () -> assertEquals(1, presences.size(), "the presence of the answer is kept"),
            () -> assertEquals(presence.toXML(), presences.get(0).toXML(), "the presence is kept as it arrived"),
            () -> assertEquals(1, messages.size(), "the history message of the answer is kept"),
            () -> assertEquals("Earlier", messages.get(0).getBody(), "the body of the history message is kept"),
            () -> assertEquals("2026-12-01T10:00:00Z", messages.get(0).getChildElement("delay", "urn:xmpp:delay").attributeValue("stamp"), "the delay of the history message is kept"),
            () -> assertEquals(1, held.size(), "the live traffic that arrived during the join is kept"),
            () -> assertTrue(held.get(0) instanceof Message, "held live traffic keeps its kind of stanza"),
            () -> assertEquals(live.toXML(), held.get(0).toXML(), "held live traffic is kept as it arrived"));
    }

    @Test
    public void stateOfARoomIsFoundByItsAddress() {
        // Arrange
        final FMUCStateStore store = new InMemoryFMUCStateStore();
        final JID room = new JID("harbour@talk.example.org");

        // Act
        final FMUCState created = store.getOrCreate(room);

        // Assert
        assertAll(
            () -> assertSame(created, store.get(new JID("harbour@talk.example.org")), "the state is found by the room's address"),
            () -> assertSame(created, store.getOrCreate(room), "a room has one state"),
            () -> assertEquals(Set.of(room), store.rooms(), "the store lists the rooms that have state"));
    }

    @Test
    public void destroyedRoomLeavesNoState() throws Exception {
        // Arrange: a room that is Federated with its outbound peer.
        final MUCRoom room = federatedRoom();
        assertNotNull(service.getFmucCoordinator().getStateStore().get(room.getJID()), "scenario: the room must have federation state");

        // Act
        withLock(room, () -> room.destroyRoom(null, "Closing"));

        // Assert
        assertAll(
            () -> assertNull(service.getFmucCoordinator().getStateStore().get(room.getJID()), "a destroyed room must leave no federation state (R1)"),
            () -> assertTrue(service.getFmucCoordinator().getTicker().getRooms().isEmpty(), "a destroyed room must not be told the time"));
    }

    @Test
    public void roomSwitchedOffLeavesNoState() throws Exception {
        // Arrange: a room that is Federated with its outbound peer.
        final MUCRoom room = federatedRoom();
        assertNotNull(service.getFmucCoordinator().getStateStore().get(room.getJID()), "scenario: the room must have federation state");

        // Act
        room.setFmucEnabled(false);
        withLock(room, () -> new FMUCHandler(room, FMUCServiceCoordinator.of(room.getMUCService())).applyConfigurationChanges());

        // Assert
        assertNull(service.getFmucCoordinator().getStateStore().get(room.getJID()), "a room for which FMUC is switched off must leave no federation state (R1)");
    }

    /**
     * Creates a room of the service, with FMUC switched on, that is Federated with its outbound peer, and puts it in the
     * service's memory.
     */
    private MUCRoom federatedRoom() throws Exception {
        final MUCRoom room = new MUCRoom(service, "harbour-" + UUID.randomUUID());
        room.setID(1L);
        room.addFirstOwner(ADA.asBareJID());
        room.unlock(Affiliation.owner);
        room.setFmucEnabled(true);
        room.setFmucOutboundNode(NORTH);
        final Field manager = MultiUserChatServiceImpl.class.getDeclaredField("localMUCRoomManager");
        manager.setAccessible(true);
        final Object localRooms = manager.get(service);
        final Method add = localRooms.getClass().getDeclaredMethod("add", MUCRoom.class);
        add.setAccessible(true);
        add.invoke(localRooms, room);

        final FMUCState state = service.getFmucCoordinator().getStateStore().getOrCreate(room.getJID());
        final FMUCFederation outbound = new FMUCFederation(NORTH, FMUCFederation.Role.JOINING);
        outbound.joinRequested(Instant.now().minusSeconds(60), FMUCSettings.defaults());
        outbound.joinCompleted(Instant.now().minusSeconds(60));
        state.setOutbound(outbound);
        withLock(room, () -> new FMUCHandler(room, FMUCServiceCoordinator.of(room.getMUCService())).applyConfigurationChanges());
        return room;
    }

    private void withLock(final MUCRoom room, final Runnable action) {
        final Lock lock = service.getChatRoomLock(room.getName());
        lock.lock();
        try {
            action.run();
        } finally {
            lock.unlock();
        }
    }
}
