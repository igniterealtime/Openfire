/*
 * Copyright (C) 2021-2026 Ignite Realtime Foundation. All rights reserved.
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

import org.dom4j.Element;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.group.ConcurrentGroupList;
import org.jivesoftware.openfire.group.ConcurrentGroupMap;
import org.jivesoftware.openfire.muc.spi.FMUCMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Presence;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests that verify the implementation of {@link MUCRoom}.
 *
 * @author Guus der Kinderen, guus.der.kinderen@gmail.com
 */
@ExtendWith(MockitoExtension.class)
public class MUCRoomTest {

    @Mock
    private XMPPServer xmppServer;

    @Mock
    private MultiUserChatManager mockMUCManager;

    @Mock
    private MultiUserChatService mockService;

    @BeforeEach
    public void setup() throws Exception {
        lenient().doReturn("conference").when(mockService).getServiceName();
        lenient().doReturn("conference.example.org").when(mockService).getServiceDomain();

        lenient().when(mockMUCManager.getMultiUserChatService(anyString())).thenReturn(mockService);
        //when(mockMUCManager.getMultiUserChatService((JID)any())).thenReturn(mockService);
        lenient().when(xmppServer.getMultiUserChatManager()).thenReturn(mockMUCManager);

        //noinspection deprecation
        XMPPServer.setInstance(xmppServer);
    }

    /**
     * Asserts that when a populated instance of MUCRoom is serialized and the resulting data deserialized again, an
     * instance results that is equal to the original input.
     */
    @Test
    public void testExternalizedEquals() throws Exception
    {
        // Setup test fixture.

        final MUCOccupant roomSelfOccupant = new MUCOccupant();
        populateField(roomSelfOccupant, "roomJid", new JID("room-test-role-jid@example.org"));
        populateField(roomSelfOccupant, "role", Role.visitor);
        populateField(roomSelfOccupant, "affiliation", Affiliation.member);
        populateField(roomSelfOccupant, "occupantJID", new JID("room-test-jid@conference.example.org"));

        final List<MUCOccupant> occupants = new CopyOnWriteArrayList<>();
        final MUCOccupant occupantA = new MUCOccupant();
        populateField(occupantA, "roomJid", new JID("occupantA@example.org/Ψ+"));
        populateField(occupantA, "role", Role.participant);
        populateField(occupantA, "affiliation", Affiliation.member);
        populateField(occupantA, "occupantJID", new JID("room-test-jid@conference.example.org/occupantA"));
        occupants.add(occupantA);

        final MUCOccupant occupantB = new MUCOccupant();
        populateField(occupantB, "roomJid", new JID("occupantBA@example.org"));
        populateField(occupantB, "role", Role.none);
        populateField(occupantB, "affiliation", Affiliation.member);
        populateField(occupantB, "occupantJID", new JID("room-test-jid@conference.example.org/occupantB"));
        occupants.add(occupantB);

        final ConcurrentGroupList<JID> owners = new ConcurrentGroupList<>();
        owners.add(new JID("unit-test-owner-1@example.com"));
        owners.add(new JID("unit-test-owner-2@example.org"));

        final ConcurrentGroupList<JID> admins = new ConcurrentGroupList<>();
        admins.add(new JID("unit-test-admin-1@example.com"));
        admins.add(new JID("unit-test-admin-2@example.org"));

        final ConcurrentGroupMap<JID, String> members = new ConcurrentGroupMap<>();
        members.put(new JID("unit-test-member-1@example.com"), "test nick");
        members.put(new JID("unit-test-member-2@example.org"), "nick unit test");

        final ConcurrentGroupList<JID> outcasts = new ConcurrentGroupList<>();
        outcasts.add(new JID("unit-test-outcast-1@example.com"));
        outcasts.add(new JID("unit-test-outcast-2@example.org"));

        final List<Role> rolesToBroadcastPresence = new ArrayList<>();
        rolesToBroadcastPresence.add(Role.visitor);
        rolesToBroadcastPresence.add(Role.none);
        rolesToBroadcastPresence.add(Role.moderator);

        final MUCRoom input = new MUCRoom(); // Set all fields to a non-default value, for a more specific test!
        populateField(input, "mucService", mockService);
        populateField(input, "name", "test-room-name");
        populateField(input, "occupants", occupants);
        populateField(input, "selfOccupantData", roomSelfOccupant);
        populateField(input, "startTime", Instant.now().minus(Duration.ofDays(4)).toEpochMilli());
        populateField(input, "endTime", Instant.now().minus(Duration.ofHours(23)).toEpochMilli());
        populateField(input, "isDestroyed", true);
        populateField(input, "roomHistory", new MUCRoomHistory(input, new HistoryStrategy(new JID("test-room-name", mockService.getServiceDomain(),null), null)));
        populateField(input, "lockedTime", Instant.now().minus(Duration.ofMinutes(141)).toEpochMilli());
        populateField(input, "owners", owners);
        populateField(input, "admins", admins);
        populateField(input, "members", members);
        populateField(input, "outcasts", outcasts);
        populateField(input, "naturalLanguageName", "Test natural language value");
        populateField(input, "description", "test description");
        populateField(input, "canOccupantsChangeSubject", true);
        populateField(input, "maxUsers", 25);
        populateField(input, "rolesToBroadcastPresence", rolesToBroadcastPresence);
        populateField(input, "publicRoom", true);
        populateField(input, "persistent", true);
        populateField(input, "moderated", true);
        populateField(input, "membersOnly", true);
        populateField(input, "canOccupantsInvite", true);
        populateField(input, "password", "a unit test password");
        populateField(input, "canAnyoneDiscoverJID", true);
        populateField(input, "canSendPrivateMessage", "a test minimal role");
        populateField(input, "logEnabled", true);
        populateField(input, "loginRestrictedToNickname", true);
        populateField(input, "canChangeNickname", true);
        populateField(input, "registrationEnabled", true);
        populateField(input, "fmucEnabled", true);
        populateField(input, "fmucOutboundNode", new JID("fmuc-unit-test-node@example.com"));
        populateField(input, "fmucOutboundMode", FMUCMode.MasterMaster);
        populateField(input, "fmucInboundNodes", new HashSet<>(Arrays.asList(new JID("fmuc-inbound-z@example.org"), new JID("fmuc-inbound-y@example.org"))));
        final Message subject = new Message();
        subject.setSubject("test subject");
        subject.setFrom(new JID("test-room-name", mockService.getServiceDomain(), "Juan"));
        populateField(input, "subject", subject);
        populateField(input, "roomID", 325);
        populateField(input, "creationDate", Date.from(Instant.now().minus(Duration.ofHours(3252))));
        populateField(input, "modificationDate", Date.from(Instant.now().minus(Duration.ofSeconds(91))));
        populateField(input, "emptyDate", Date.from(Instant.now().minus(Duration.ofMinutes(825))));
        populateField(input, "savedToDB", true);

        // Return our newly created room when it's being requested from the service (used by serialization).
        //when(mockService.getChatRoom(input.getJID().getNode())).thenReturn(input);

        // Execute system under test.
        final byte[] serialized;
        try (final ByteArrayOutputStream baos = new ByteArrayOutputStream();
             final ObjectOutputStream oos = new ObjectOutputStream(baos) ) {
            oos.writeObject(input);
            serialized = baos.toByteArray();
        }

        final Object result;
        try (final ByteArrayInputStream bais = new ByteArrayInputStream(serialized);
             final ObjectInputStream ois = new ObjectInputStream(bais)) {
            result = ois.readObject();
        }

        // Verify results.
        assertNotNull(result);
        assertTrue(result instanceof MUCRoom);
        assertEquals(input, result);
        assertEquals(2, ((MUCRoom) result).getOccupantsCount());
        assertEquals(new ArrayList<>(input.getOccupants()), new ArrayList<>(((MUCRoom) result).getOccupants()));
        assertEquals(input.getName(), ((MUCRoom) result).getName());
        assertEquals(input.getID(), ((MUCRoom) result).getID());
        assertEquals(input.getCreationDate(), ((MUCRoom) result).getCreationDate());
        assertEquals(input.getModificationDate(), ((MUCRoom) result).getModificationDate());
        assertEquals(input.getEmptyDate(), ((MUCRoom) result).getEmptyDate());
        assertEquals(input.getSelfRepresentation(), ((MUCRoom) result).getSelfRepresentation());
        assertEquals(input.getChatLength(), ((MUCRoom) result).getChatLength());
        assertEquals(input.isLocked(), ((MUCRoom) result).isLocked());
        assertEquals(input.isManuallyLocked(), ((MUCRoom) result).isManuallyLocked());
        assertEquals(input.getSubject(), ((MUCRoom) result).getSubject());
        assertEquals(input.getRoomHistory(), ((MUCRoom) result).getRoomHistory());
        assertEquals(input.getOwners(), ((MUCRoom) result).getOwners());
        assertEquals(input.getAdmins(), ((MUCRoom) result).getAdmins());
        assertEquals(input.getMembers(), ((MUCRoom) result).getMembers());
        assertEquals(input.getOutcasts(), ((MUCRoom) result).getOutcasts());
        assertEquals(input.getModerators(), ((MUCRoom) result).getModerators());
        assertEquals(input.getParticipants(), ((MUCRoom) result).getParticipants());
        assertEquals(input.canAnyoneDiscoverJID(), ((MUCRoom) result).canAnyoneDiscoverJID());
        assertEquals(input.canSendPrivateMessage(), ((MUCRoom) result).canSendPrivateMessage());

        //assertEquals(input.getCachedSize(), ((MUCOccupant) result).getCachedSize());
    }

    /**
     * Verifies that a broadcast presence update is sent as 'self-presence' (with status code 110) to the occupant that
     * is the subject of the update (as identified by the 'from' address), and not to the occupant that is addressed in
     * the 'to' address of the stanza (which is chosen by the client that sent it).
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3454">OF-3454</a>
     */
    @Test
    public void testSelfPresenceSentToSubjectNotToAddressee() throws Exception
    {
        // Setup test fixture.
        final JID subjectOccupantJID = new JID("room", "conference.example.org", "alice");
        final JID addresseeOccupantJID = new JID("room", "conference.example.org", "bob");

        final MUCOccupant subject = mock(MUCOccupant.class);
        when(subject.getOccupantJID()).thenReturn(subjectOccupantJID);
        final MUCOccupant addressee = mock(MUCOccupant.class);
        when(addressee.getOccupantJID()).thenReturn(addresseeOccupantJID);

        // Give each occupant a stored presence from its own room address, so that an implementation that identifies the
        // subject through the stored presence is tested on routing, not stopped by a null presence (OF-3454).
        final Presence subjectStoredPresence = new Presence();
        subjectStoredPresence.setFrom(subjectOccupantJID);
        lenient().when(subject.getPresence()).thenReturn(subjectStoredPresence);
        final Presence addresseeStoredPresence = new Presence();
        addresseeStoredPresence.setFrom(addresseeOccupantJID);
        lenient().when(addressee.getPresence()).thenReturn(addresseeStoredPresence);

        final MUCRoom room = new MUCRoom();
        populateField(room, "mucService", mockService);
        populateField(room, "name", "room");
        populateField(room, "occupants", new CopyOnWriteArrayList<>(List.of(subject, addressee)));
        populateField(room, "canAnyoneDiscoverJID", true);

        final Presence presence = new Presence(Presence.Type.unavailable);
        presence.setFrom(subjectOccupantJID);
        presence.setTo(addresseeOccupantJID); // Client-chosen address that does not identify the subject.
        presence.addChildElement("x", "http://jabber.org/protocol/muc#user").addElement("item").addAttribute("role", "none");

        // Execute system under test.
        room.broadcast(presence, false);

        // Verify result.
        final ArgumentCaptor<Presence> toSubject = ArgumentCaptor.forClass(Presence.class);
        verify(subject).send(toSubject.capture());
        final ArgumentCaptor<Presence> toAddressee = ArgumentCaptor.forClass(Presence.class);
        verify(addressee).send(toAddressee.capture());
        assertTrue(hasStatusCode(toSubject.getValue(), "110"), "The occupant that is the subject of the presence update should receive it as self-presence (status code 110).");
        assertFalse(hasStatusCode(toAddressee.getValue(), "110"), "An occupant that is addressed in the 'to' of the presence, but is not its subject, should not receive it as self-presence (status code 110).");
    }

    /**
     * Builds an occupant of a room for the tests of how an occupant is identified: one that joined the room directly,
     * or one that is known through another node of a federated room (XEP-0289).
     */
    private static MUCOccupant occupant(final String nickname, final String realAddress, final boolean knownThroughAnotherNode) {
        final JID occupantJID = new JID("room", "conference.example.org", nickname);
        final MUCOccupant occupant = mock(MUCOccupant.class);
        lenient().when(occupant.getNickname()).thenReturn(nickname);
        lenient().when(occupant.getOccupantJID()).thenReturn(occupantJID);
        lenient().when(occupant.getUserAddress()).thenReturn(new JID(realAddress));
        lenient().when(occupant.isRemoteFmuc()).thenReturn(knownThroughAnotherNode);
        lenient().when(occupant.getRole()).thenReturn(Role.participant);
        lenient().when(occupant.getAffiliation()).thenReturn(Affiliation.none);
        lenient().when(occupant.getPresence()).thenAnswer(invocation -> {
            final Presence presence = new Presence();
            presence.setFrom(occupantJID);
            presence.addChildElement("x", "http://jabber.org/protocol/muc#user").addElement("item").addAttribute("role", "none");
            return presence;
        });
        return occupant;
    }

    private MUCRoom roomWith(final MUCOccupant... occupants) throws Exception {
        final MUCRoom room = new MUCRoom();
        populateField(room, "mucService", mockService);
        populateField(room, "name", "room");
        populateField(room, "occupants", new CopyOnWriteArrayList<>(List.of(occupants)));
        return room;
    }

    /**
     * Asserts that a full address names the occupant that joined the room with it directly, when another node of a
     * federated room (XEP-0289) announced the same address first.
     */
    @Test
    public void testFullAddressNamesTheOccupantThatJoinedDirectly() throws Exception
    {
        // Setup test fixture.
        final MUCOccupant knownThroughNode = occupant("DeeW", "dee@third.example/tab", true);
        final MUCOccupant joinedDirectly = occupant("Dee", "dee@third.example/tab", false);
        final MUCRoom room = roomWith(knownThroughNode, joinedDirectly);

        // Execute system under test.
        final MUCOccupant result = room.getOccupantByFullJID(new JID("dee@third.example/tab"));

        // Verify result.
        assertSame(joinedDirectly, result, "A full address should name the occupant that joined directly, not the one that another node announced under the same address.");
        assertEquals("Dee", room.findNickname(new JID("dee@third.example/tab")), "The nickname of a full address should be that of the occupant that joined directly.");
    }

    /**
     * Asserts that a full address that only another node of a federated room announced still finds that occupant.
     */
    @Test
    public void testFullAddressFindsAnOccupantKnownOnlyThroughAnotherNode() throws Exception
    {
        // Setup test fixture.
        final MUCOccupant knownThroughNode = occupant("DeeW", "dee@third.example/tab", true);
        final MUCRoom room = roomWith(knownThroughNode);

        // Execute system under test.
        final MUCOccupant result = room.getOccupantByFullJID(new JID("dee@third.example/tab"));

        // Verify result.
        assertSame(knownThroughNode, result);
    }

    /**
     * Asserts that a user cannot join under a nickname that an occupant known through another node of a federated room
     * holds, also when that node announced the occupant with the user's own bare address: a nickname is never shared
     * between an occupant that joined directly and one known through a node.
     */
    @Test
    public void testJoinUnderANicknameHeldThroughAnotherNodeIsRefusedForTheSameBareAddress() throws Exception
    {
        // Setup test fixture.
        final MUCOccupant knownThroughNode = occupant("Dee", "dee@third.example/phone", true);
        final MUCRoom room = roomWith(knownThroughNode);
        final Presence join = new Presence();
        join.setFrom(new JID("dee@third.example/tab"));
        join.setTo(new JID("room", "conference.example.org", "Dee"));

        // Execute system under test & verify result.
        assertThrows(org.jivesoftware.openfire.user.UserAlreadyExistsException.class,
            () -> room.joinRoom("Dee", null, null, new JID("dee@third.example/tab"), join),
            "A join under a nickname that an occupant known through another node holds should be refused as a nickname in use.");
        assertEquals(1, room.getOccupantsCount(), "The room should not have gained an occupant.");
    }

    /**
     * Asserts that removing a user from the room does not remove an occupant known through another node of a federated
     * room that has the same nickname, and sends that occupant nothing: such an occupant leaves only when its node
     * reports it gone.
     */
    @Test
    public void testKickDoesNotRemoveAnOccupantKnownThroughAnotherNodeUnderTheSameNickname() throws Exception
    {
        // Setup test fixture.
        final MUCOccupant joinedDirectly = occupant("Dee", "dee@third.example/tab", false);
        final MUCOccupant knownThroughNode = occupant("Dee", "dee@third.example/phone", true);
        final MUCOccupant moderator = occupant("Ada", "ada@example.org/laptop", false);
        final MUCRoom room = roomWith(moderator, joinedDirectly, knownThroughNode);

        // Execute system under test.
        room.kickOccupant(new JID("dee@third.example/tab"), Affiliation.owner, Role.moderator, new JID("ada@example.org/laptop"), null, null);

        // Verify result.
        assertFalse(room.getOccupants().contains(joinedDirectly), "The occupant that joined directly should have been removed.");
        assertTrue(room.getOccupants().contains(knownThroughNode), "The occupant known through another node should stay until that node reports it gone.");
        verify(knownThroughNode, org.mockito.Mockito.never()).send(org.mockito.ArgumentMatchers.any(org.xmpp.packet.Packet.class));
    }

    /**
     * Checks if a MUC presence stanza contains a particular status code.
     */
    private static boolean hasStatusCode(final Presence presence, final String code) {
        final Element x = presence.getChildElement("x", "http://jabber.org/protocol/muc#user");
        return x != null && x.elements("status").stream().anyMatch(status -> code.equals(status.attributeValue("code")));
    }

    public static <E> void populateField(final E object, final String fieldName, final Object value) throws NoSuchFieldException, IllegalAccessException {
        final Field field = object.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        try {
            field.set(object, value);
        } finally {
            field.setAccessible(false);
        }
    }
}
