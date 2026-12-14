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
package org.jivesoftware.openfire.muc;

import org.dom4j.DocumentHelper;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.spi.FederationStatus;
import org.jivesoftware.openfire.muc.spi.FMUCServiceCoordinator;
import org.jivesoftware.openfire.muc.spi.MultiUserChatServiceImpl;
import org.jivesoftware.util.XMPPDateTimeFormat;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Presence;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.withSettings;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

/**
 * Verifies how a room treats an occupant that is known through another node of a federated room (XEP-0289) when its
 * owner changes a setting that removes occupants: the setting applies to the users who joined the room directly, and
 * the remote occupant, which that node governs (rule R40 of Openfire's FMUC profile), neither stops the change nor is
 * removed by it.
 *
 * @author Matthew Vivian
 */
public class MUCRoomFederatedOccupantTest
{
    @Test
    public void testRoomWithARemoteOccupantCanBeMadeMembersOnly() throws Exception {
        // Arrange
        final MUCRoom room = new MUCRoom();
        final MultiUserChatService service = mock(MultiUserChatService.class);
        lenient().when(service.getServiceDomain()).thenReturn("conference.example.org");
        setField(room, "mucService", service);
        setField(room, "name", "harbour");
        final MUCOccupant remote = mock(MUCOccupant.class);
        lenient().when(remote.isRemoteFmuc()).thenReturn(true);
        lenient().when(remote.getAffiliation()).thenReturn(Affiliation.none);
        lenient().when(remote.getUserAddress()).thenReturn(new JID("cy@west.example/phone"));
        room.occupants.add(remote);

        // Act
        final List<?> presences = room.setMembersOnly(true, Affiliation.owner, null);

        // Assert
        assertAll(
            () -> assertTrue(room.isMembersOnly(), "an owner can make a room with a remote occupant members-only"),
            () -> assertTrue(presences.isEmpty(), "the remote occupant is not kicked by the change"),
            () -> verify(remote, never().description("the remote occupant's role is not changed")).setRole(Role.none));
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        final Field field = MUCRoom.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    public void testHistoryOfANonAnonymousRoomDoesNotRecordAWithheldAddress() throws Exception {
        // Arrange
        final JID roomAddress = new JID("harbour@conference.example.org");
        final MUCRoom room = mock(MUCRoom.class);
        lenient().when(room.getJID()).thenReturn(roomAddress);
        lenient().when(room.canAnyoneDiscoverJID()).thenReturn(true);
        final MUCOccupant self = mock(MUCOccupant.class);
        lenient().when(self.getOccupantJID()).thenReturn(roomAddress);
        lenient().when(room.getSelfRepresentation()).thenReturn(self);
        final MUCOccupant cy = mock(MUCOccupant.class);
        lenient().when(cy.isFmucAddressWithheld()).thenReturn(true);
        lenient().when(cy.getUserAddress()).thenReturn(new JID("cy@west.example/phone"));
        lenient().when(room.getOccupantsByNickname("Cy")).thenReturn(List.of(cy));
        final HistoryStrategy strategy = mock(HistoryStrategy.class);
        lenient().when(strategy.isHistoryEnabled()).thenReturn(true);
        final MUCRoomHistory history = new MUCRoomHistory(room, strategy);
        final org.xmpp.packet.Message message = new org.xmpp.packet.Message();
        message.setType(org.xmpp.packet.Message.Type.groupchat);
        message.setFrom(new JID("harbour@conference.example.org/Cy"));
        message.setBody("Hello");

        // Act
        history.addMessage(message);

        // Assert
        final org.mockito.ArgumentCaptor<org.xmpp.packet.Message> stored = org.mockito.ArgumentCaptor.forClass(org.xmpp.packet.Message.class);
        verify(strategy).addMessage(stored.capture());
        final String recorded = stored.getValue().getChildElement("delay", "urn:xmpp:delay").attributeValue("from");
        assertAll(
            () -> assertTrue(!recorded.contains("cy@west.example"), "the history does not record an address that the occupant's node withheld: " + recorded),
            () -> assertTrue(recorded.equals("harbour@conference.example.org/Cy"), "it records the occupant's address in the room instead: " + recorded));
    }

    @Test
    public void testLocalOccupantRefusedByAnotherNodeIsToldWithAConflictAndRemoved() throws Exception {
        // Arrange
        final MUCRoom room = new MUCRoom();
        final MultiUserChatService service = mock(MultiUserChatService.class);
        lenient().when(service.getServiceDomain()).thenReturn("conference.example.org");
        setField(room, "mucService", service);
        setField(room, "name", "harbour");
        final JID occupantAddress = new JID("harbour@conference.example.org/Bea");
        final org.xmpp.packet.Presence presence = new org.xmpp.packet.Presence();
        presence.setFrom(occupantAddress);
        final MUCOccupant bea = mock(MUCOccupant.class);
        lenient().when(bea.isRemoteFmuc()).thenReturn(false);
        lenient().when(bea.getNickname()).thenReturn("Bea");
        lenient().when(bea.getOccupantJID()).thenReturn(occupantAddress);
        lenient().when(bea.getUserAddress()).thenReturn(new JID("bea@example.org/laptop"));
        lenient().when(bea.getRole()).thenReturn(Role.participant);
        lenient().when(bea.getPresence()).thenAnswer(invocation -> presence.createCopy());
        room.occupants.add(bea);

        // Act
        room.removeLocalOccupantForConflict(bea);

        // Assert
        final org.mockito.ArgumentCaptor<org.xmpp.packet.Packet> sent = org.mockito.ArgumentCaptor.forClass(org.xmpp.packet.Packet.class);
        verify(bea, atLeastOnce().description("the user is sent what tells it that it left the room, and why")).send(sent.capture());
        final List<org.xmpp.packet.Packet> toUser = sent.getAllValues();
        assertAll(
            () -> assertFalse(room.occupants.contains(bea), "the occupant is removed from the room"),
            () -> assertTrue(toUser.stream().anyMatch(stanza -> stanza instanceof org.xmpp.packet.Presence && ((org.xmpp.packet.Presence) stanza).getType() == org.xmpp.packet.Presence.Type.unavailable),
                "the user is sent its leave: " + toUser),
            () -> assertEquals(1, toUser.stream().filter(stanza -> stanza.getError() != null && stanza.getError().getCondition() == org.xmpp.packet.PacketError.Condition.conflict).count(),
                "the user is sent the 'conflict' error that XEP-0045 uses for a nickname that is taken: " + toUser));
    }

    @Test
    public void testAPersistentRoomThatFederationEmptiesRecordsWhenItBecameEmpty() throws Exception {
        // Arrange
        final MultiUserChatService service = mock(MultiUserChatService.class);
        final MUCRoom room = roomWithOneLocalOccupant(service, "Bea");
        setField(room, "persistent", true);

        // Act
        room.removeLocalOccupantForConflict(room.occupants.get(0));

        // Assert
        assertAll(
            () -> assertTrue(room.occupants.isEmpty(), "the occupant is removed"),
            () -> assertTrue(room.getEmptyDate() != null, "the room records when it became empty, as when its last user leaves"),
            () -> verify(service, never().description("a persistent room is not removed")).removeChatRoom("harbour"));
    }

    @Test
    public void testARoomThatIsNotPersistentIsRemovedWhenFederationEmptiesIt() throws Exception {
        // Arrange
        final MultiUserChatService service = mock(MultiUserChatService.class);
        lenient().when(service.getChatRoomLock("harbour")).thenReturn(new java.util.concurrent.locks.ReentrantLock());
        final MUCRoom room = roomWithOneLocalOccupant(service, "Bea");

        // Act
        room.removeLocalOccupantForConflict(room.occupants.get(0));

        // Assert
        verify(service, org.mockito.Mockito.timeout(10_000).description("a room that is not persistent is removed once it is empty, as when its last user leaves")).removeChatRoom("harbour");
        assertTrue(room.getEmptyDate() != null, "the room records when it became empty");
    }

    private static MUCRoom roomWithOneLocalOccupant(final MultiUserChatService service, final String nickname) throws Exception {
        final MUCRoom room = new MUCRoom();
        lenient().when(service.getServiceDomain()).thenReturn("conference.example.org");
        setField(room, "mucService", service);
        setField(room, "name", "harbour");
        final JID occupantAddress = new JID("harbour@conference.example.org/" + nickname);
        final org.xmpp.packet.Presence presence = new org.xmpp.packet.Presence();
        presence.setFrom(occupantAddress);
        final MUCOccupant occupant = mock(MUCOccupant.class);
        lenient().when(occupant.isRemoteFmuc()).thenReturn(false);
        lenient().when(occupant.getNickname()).thenReturn(nickname);
        lenient().when(occupant.getOccupantJID()).thenReturn(occupantAddress);
        lenient().when(occupant.getUserAddress()).thenReturn(new JID("bea@example.org/laptop"));
        lenient().when(occupant.getRole()).thenReturn(Role.participant);
        lenient().when(occupant.getPresence()).thenAnswer(invocation -> presence.createCopy());
        room.occupants.add(occupant);
        return room;
    }

    /**
     * A clustered room cache hands out a copy of a room built by {@link MUCRoom#readExternal}; the federation state of
     * the room must be found from such a copy, because it is kept by the room's service, by room address, not on the
     * room object.
     */
    @Test
    public void federationStateSurvivesACopyOfTheRoom() throws Exception {
        // Arrange: a room of a real service, with FMUC switched on, that a permitted room has joined.
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        org.jivesoftware.util.cache.CacheFactory.initialize();
        final XMPPServer server = Fixtures.mockXMPPServer();
        final MultiUserChatManager manager = mock(MultiUserChatManager.class, withSettings().lenient());
        doReturn(manager).when(server).getMultiUserChatManager();
        doReturn(mock(PacketRouter.class, withSettings().lenient())).when(server).getPacketRouter();
        doReturn(mock(org.jivesoftware.openfire.RoutingTable.class, withSettings().lenient())).when(server).getRoutingTable();
        doReturn(org.jivesoftware.openfire.cluster.NodeID.getInstance(new byte[] {1})).when(server).getNodeID();
        //noinspection deprecation
        XMPPServer.setInstance(server);
        MultiUserChatManager.MASTER_KEY.setValue("a-site-key-for-occupant-ids");
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(true);
        final MultiUserChatServiceImpl service = new MultiUserChatServiceImpl(1L, "talk", null, false);
        lenient().when(manager.getMultiUserChatService(anyString())).thenReturn(service);
        try {
            final JID west = new JID("quay@chat.west.example");
            final MUCRoom room = new MUCRoom(service, "harbour-" + UUID.randomUUID());
            room.addFirstOwner(new JID("ada@" + Fixtures.XMPP_DOMAIN));
            room.unlock(Affiliation.owner);
            room.setFmucEnabled(true);
            room.setFmucInboundNodes(Set.of(west));
            final Field localRoomsField = MultiUserChatServiceImpl.class.getDeclaredField("localMUCRoomManager");
            localRoomsField.setAccessible(true);
            final Object localRooms = localRoomsField.get(service);
            final Method add = localRooms.getClass().getDeclaredMethod("add", MUCRoom.class);
            add.setAccessible(true);
            add.invoke(localRooms, room);
            final String joinRequest = "<presence xmlns='jabber:client' from='" + west + "/Cy' to='" + room.getJID() + "/Cy'>"
                + "<fmuc xmlns='http://isode.com/protocol/fmuc' from='cy@west.example/phone' initial='true' sync_stamp='"
                + XMPPDateTimeFormat.format(new Date()) + "'/>"
                + "<x xmlns='http://jabber.org/protocol/muc'/>"
                + "<x xmlns='http://jabber.org/protocol/muc#user'><item affiliation='none' role='participant'/></x></presence>";
            service.processPacket(new Presence(DocumentHelper.parseText(joinRequest).getRootElement(), true));
            assertEquals(List.of(west), peersOf(room), "scenario: the permitted room must have joined the room");

            // Act: copy the room as a clustered cache does.
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (final ObjectOutputStream out = new ObjectOutputStream(bytes)) {
                room.writeExternal(out);
            }
            final MUCRoom copy = new MUCRoom();
            try (final ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                copy.readExternal(in);
            }

            // Assert
            assertEquals(List.of(west), peersOf(copy), "a copy of the room must find the federation of the room it was copied from");
        } finally {
            // The coordinator cannot be stopped from this package: stop it, and the threads it started, by reflection.
            final Method coordinatorOf = MultiUserChatServiceImpl.class.getDeclaredMethod("getFmucCoordinator");
            coordinatorOf.setAccessible(true);
            final Object coordinator = coordinatorOf.invoke(service);
            final Method stop = coordinator.getClass().getDeclaredMethod("stop");
            stop.setAccessible(true);
            stop.invoke(coordinator);
            FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
            Fixtures.clearExistingProperties();
        }
    }

    private static List<JID> peersOf(final MUCRoom room) {
        return FMUCServiceCoordinator.of(room.getMUCService()).getFederationStatus(room).stream().map(FederationStatus::getPeer).toList();
    }

    @Test
    public void testRemovalForAConflictRefusesAnOccupantOfAnotherNode() {
        // Arrange
        final MUCRoom room = new MUCRoom();
        final MUCOccupant remote = mock(MUCOccupant.class);
        lenient().when(remote.isRemoteFmuc()).thenReturn(true);
        room.occupants.add(remote);

        // Act and Assert
        assertThrows(IllegalArgumentException.class, () -> room.removeLocalOccupantForConflict(remote), "an occupant known through another node is governed by that node and is not removed for a conflict");
        assertTrue(room.occupants.contains(remote), "the occupant of another node stays");
    }
}
