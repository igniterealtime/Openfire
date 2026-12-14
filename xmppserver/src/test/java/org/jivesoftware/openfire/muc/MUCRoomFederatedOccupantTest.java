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

import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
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
        setField(room, "fmucHandler", mock(org.jivesoftware.openfire.muc.spi.FMUCHandler.class));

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
