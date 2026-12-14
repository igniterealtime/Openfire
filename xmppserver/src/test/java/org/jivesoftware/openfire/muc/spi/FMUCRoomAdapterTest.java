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
import org.jivesoftware.openfire.muc.MUCEventDispatcher;
import org.jivesoftware.openfire.muc.MUCEventListener;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.jivesoftware.openfire.muc.Role;
import org.jivesoftware.openfire.muc.ServiceUnavailableException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Presence;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

/**
 * Unit tests of the room's side of the FMUC contract: {@link MUCRoomFMUCAdapter} on a real {@link MUCRoom}, driven as
 * {@link FMUCHandler} drives it, for the rules of the FMUC profile (doc/plans/2026-11-28-fmuc-federated-muc-rework.md)
 * that the room itself implements and that the fake room of the handler's tests cannot show.
 *
 * The room under test is a room on this server's MUC service; 'quay' (WEST) is a node through which the room
 * knows remote occupants.
 *
 * @author Matthew Vivian
 */
public class FMUCRoomAdapterTest
{
    private static final String SERVICE_DOMAIN = "talk." + Fixtures.XMPP_DOMAIN;
    private static final JID WEST = new JID("quay@chat.west.example");
    private static final String MUC_USER_NS = "http://jabber.org/protocol/muc#user";

    private static XMPPServer server;

    private MultiUserChatService service;
    private MUCRoom room;
    private MUCRoomFMUCAdapter adapter;
    private final List<String> events = new ArrayList<>();
    private final MUCEventListener listener = new RecordingListener(events);

    @BeforeAll
    public static void startServer() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        server = Fixtures.mockXMPPServer();
        doReturn(mock(MultiUserChatManager.class, withSettings().lenient())).when(server).getMultiUserChatManager();
        doReturn(mock(PacketRouter.class)).when(server).getPacketRouter();
        //noinspection deprecation
        XMPPServer.setInstance(server);
        FMUCHandler.FMUC_ENABLED.setValue(true);
        MultiUserChatManager.MASTER_KEY.setValue("a-site-key-for-occupant-ids");
    }

    @AfterAll
    public static void stopServer() {
        FMUCHandler.FMUC_ENABLED.setValue(FMUCHandler.FMUC_ENABLED.getDefaultValue());
        Fixtures.clearExistingProperties();
    }

    @BeforeEach
    public void createRoom() throws Exception {
        service = mock(MultiUserChatService.class, withSettings().lenient());
        doReturn("talk").when(service).getServiceName();
        doReturn(SERVICE_DOMAIN).when(service).getServiceDomain();
        doReturn(new ReentrantLock()).when(service).getChatRoomLock(any());
        // A name of its own for each test: the history of a room outlives the room object.
        room = new MUCRoom(service, "harbour-" + UUID.randomUUID());
        room.unlock(Affiliation.owner);
        adapter = new MUCRoomFMUCAdapter(room);
        MUCEventDispatcher.addListener(listener);
    }

    @AfterEach
    public void removeListener() {
        MUCEventDispatcher.removeListener(listener);
    }

    /**
     * The presence with which a node announces one of its occupants, without the 'fmuc' element, as the handler hands
     * it to the room.
     */
    private static Presence remotePresence(String nickname, String userOrNull) {
        final Presence presence = new Presence();
        presence.setFrom(new JID(WEST.getNode(), WEST.getDomain(), nickname));
        presence.addChildElement("x", MUC_USER_NS).addElement("item")
            .addAttribute("role", "participant").addAttribute("affiliation", "none");
        if (userOrNull != null) {
            presence.getChildElement("x", MUC_USER_NS).element("item").addAttribute("jid", userOrNull);
        }
        return presence;
    }

    private MUCOccupant admitRemote(String nickname) {
        final JID user = new JID(nickname.toLowerCase() + "@west.example/phone");
        return adapter.admitRemoteOccupant(WEST, user, nickname, Role.participant, Affiliation.none, remotePresence(nickname, user.toString()));
    }

    /**
     * A user joins the room directly.
     */
    private MUCOccupant localJoins(String nickname) throws Exception {
        final JID user = new JID(nickname.toLowerCase() + "@" + Fixtures.XMPP_DOMAIN + "/laptop");
        final Presence presence = new Presence();
        presence.setFrom(user);
        presence.setTo(new JID(room.getJID().getNode(), room.getJID().getDomain(), nickname));
        presence.addChildElement("x", "http://jabber.org/protocol/muc");
        return room.joinRoom(nickname, null, null, user, presence);
    }

    /**
     * A groupchat message of a remote occupant as the handler hands it to the room: from the author's address in this
     * room, without the 'fmuc' element, carrying the room's own stanza-id with the message's identity (R27, R28).
     */
    private Message remoteMessage(MUCOccupant author, String body) {
        final Message message = new Message();
        message.setType(Message.Type.groupchat);
        message.setFrom(author.getOccupantJID());
        message.setTo(room.getJID());
        message.setID("m-" + UUID.randomUUID());
        message.setBody(body);
        message.addChildElement("stanza-id", "urn:xmpp:sid:0").addAttribute("by", room.getJID().toBareJID()).addAttribute("id", UUID.randomUUID().toString());
        return message;
    }

    // --- R68: room events ---------------------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R68")
    public void testRemoteOccupantFiresOccupantJoinedOnce() {
        // Act
        admitRemote("Cy");

        // Assert
        assertEquals(List.of("occupantJoined Cy"), events, "a remote occupant that the room admits fires 'occupantJoined' once");
    }

    @Test
    @Tag("fmuc-R68")
    public void testRemoteOccupantThatLeavesFiresOccupantLeftOnce() {
        // Arrange
        final MUCOccupant cy = admitRemote("Cy");
        events.clear();

        // Act
        adapter.removeRemoteOccupant(cy, null);

        // Assert
        assertEquals(List.of("occupantLeft Cy"), events, "a remote occupant that the room removes fires 'occupantLeft' once");
    }

    @Test
    @Tag("fmuc-R68")
    public void testRemoteOccupantThatChangesNicknameFiresNicknameChangedOnce() {
        // Arrange
        final MUCOccupant cy = admitRemote("Cy");
        events.clear();

        // Act
        adapter.renameRemoteOccupant(cy, "Cyrus", remotePresence("Cyrus", "cy@west.example/phone"));

        // Assert
        assertEquals(List.of("nicknameChanged Cy Cyrus"), events, "a remote occupant that the room renames fires 'nicknameChanged' once");
    }

    @Test
    public void testRenameThatNoLongerDisclosesTheAddressWithholdsIt() {
        // Arrange
        final MUCOccupant cy = admitRemote("Cy");

        // Act
        adapter.renameRemoteOccupant(cy, "Cyrus", remotePresence("Cyrus", null));

        // Assert
        assertTrue(cy.isFmucAddressWithheld(), "a node that renames its occupant without its real address withholds that address from then on");
    }

    @Test
    public void testSubjectTimeIsTheRoomsOwnStampWhateverComesBeforeIt() {
        // Arrange
        final Message subject = new Message();
        subject.setType(Message.Type.groupchat);
        subject.setSubject("Site link trials");
        subject.addChildElement("delay", "urn:xmpp:delay").addAttribute("from", "elsewhere.example").addAttribute("stamp", "2000-01-01T00:00:00Z");
        subject.addChildElement("delay", "urn:xmpp:delay").addAttribute("from", room.getJID().toBareJID()).addAttribute("stamp", "2026-12-01T10:00:00Z");
        room.initializeSubject(subject);

        // Act
        final Instant time = adapter.getSubjectTime();

        // Assert
        assertEquals(Instant.parse("2026-12-01T10:00:00Z"), time, "the time a subject was set is the stamp the room added, not one from elsewhere that comes first");
    }

    @Test
    public void testSubjectWithAnEmptyFirstStampHasNoTime() {
        // Arrange
        final Message subject = new Message();
        subject.setType(Message.Type.groupchat);
        subject.setSubject("Site link trials");
        subject.addChildElement("delay", "urn:xmpp:delay").addAttribute("from", room.getJID().toBareJID()).addAttribute("stamp", "");
        room.initializeSubject(subject);

        // Act
        final Instant time = assertDoesNotThrow(() -> adapter.getSubjectTime(), "a subject whose first stamp is empty must not fail the caller");

        // Assert
        assertNull(time, "a subject whose stamp is not a time has no time");
    }

    @Test
    @Tag("fmuc-R68")
    public void testAppliedRemoteSubjectChangeFiresRoomSubjectChangedOnce() {
        // Arrange
        final MUCOccupant cy = admitRemote("Cy");
        events.clear();
        final Message subject = new Message();
        subject.setType(Message.Type.groupchat);
        subject.setFrom(cy.getOccupantJID());
        subject.setTo(room.getJID());
        subject.setSubject("Site link trials");

        // Act
        adapter.applyFederatedSubject(subject, Instant.now());

        // Assert
        assertEquals(List.of("roomSubjectChanged Site link trials"), events, "a remote subject change that the room applies fires 'roomSubjectChanged' once");
    }

    @Test
    @Tag("fmuc-R68")
    public void testMessageAcceptedFromANodeFiresMessageReceivedOnce() {
        // Arrange
        final MUCOccupant cy = admitRemote("Cy");
        events.clear();

        // Act
        adapter.deliverFederatedMessage(remoteMessage(cy, "From the west site"), cy);

        // Assert
        assertEquals(List.of("messageReceived Cy From the west site"), events, "a message accepted from a node fires 'messageReceived' once, as a local message does");
    }

    @Test
    @Tag("fmuc-R68")
    public void testNewlyMergedHistoryMessageFiresMessageReceivedOnce() {
        // Arrange
        final Message history = new Message();
        history.setType(Message.Type.groupchat);
        history.setFrom(new JID(room.getJID().getNode(), room.getJID().getDomain(), "Dot"));
        history.setTo(room.getJID());
        history.setBody("Said earlier");
        history.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "2026-11-28T09:00:00.000Z").addAttribute("from", room.getJID().toBareJID());

        // Act
        adapter.mergeHistory(List.of(history), List.of(new JID("dot@west.example/desk")));

        // Assert
        assertEquals(List.of("messageReceived Dot Said earlier"), events, "a history message newly merged into the room fires 'messageReceived' once");
    }

    @Test
    @Tag("fmuc-R68")
    public void testPrivateMessageFromARemoteOccupantDeliveredToALocalOccupantFiresPrivateMessageRecievedOnce() throws Exception {
        // Arrange
        final MUCOccupant ada = localJoins("Ada");
        final MUCOccupant cy = admitRemote("Cy");
        events.clear();
        final Message message = new Message();
        message.setType(Message.Type.chat);
        message.setFrom(cy.getOccupantJID());
        message.setTo(ada.getOccupantJID());
        message.setBody("A word in private");

        // Act
        adapter.deliverFederatedPrivateMessage(message, cy, ada);

        // Assert
        assertEquals(List.of("privateMessageRecieved A word in private"), events, "a private message of a remote occupant delivered to a local occupant fires 'privateMessageRecieved' once");
    }

    // --- R79: the room's maximum number of occupants --------------------------------------------------------------------

    @Test
    @Tag("fmuc-R79")
    public void testRemoteOccupantIsAdmittedWhenTheRoomIsAtItsMaximum() throws Exception {
        // Arrange
        room.setMaxUsers(2);
        localJoins("Ada");
        localJoins("Bea");

        // Act
        admitRemote("Cy");

        // Assert
        assertEquals(List.of("Ada", "Bea", "Cy"), nicknames(), "a remote occupant is not refused by the room's maximum number of occupants");
    }

    @Test
    @Tag("fmuc-R79")
    public void testRemoteOccupantsDoNotCountTowardsTheRoomMaximum() throws Exception {
        // Arrange
        room.setMaxUsers(2);
        localJoins("Ada");
        admitRemote("Cy");
        admitRemote("Dot");
        admitRemote("Eve");

        // Act
        localJoins("Bea");

        // Assert
        assertEquals(List.of("Ada", "Bea", "Cy", "Dot", "Eve"), nicknames(), "a local user can join while remote occupants outnumber the room's maximum: they do not count towards it");
    }

    @Test
    @Tag("fmuc-R79")
    public void testLocalUsersAreStillLimitedByTheRoomMaximum() throws Exception {
        // Arrange
        room.setMaxUsers(2);
        localJoins("Ada");
        admitRemote("Cy");
        localJoins("Bea");

        // Act and Assert
        assertThrows(ServiceUnavailableException.class, () -> localJoins("Fay"), "the room's maximum still applies to the users who join it directly");
        assertEquals(List.of("Ada", "Bea", "Cy"), nicknames(), "the refused user is not in the room");
    }

    private List<String> nicknames() {
        return room.getOccupants().stream().map(MUCOccupant::getNickname).sorted().collect(Collectors.toList());
    }

    // --- R40: local moderation stops at the local node ------------------------------------------------------------------

    @Test
    @Tag("fmuc-R40")
    public void testOutcastingTheAddressOfARemoteOccupantDoesNotRemoveOrChangeIt() throws Exception {
        // Arrange
        final MUCOccupant cy = admitRemote("Cy");
        final JID cyBare = new JID("cy@west.example");

        // Act
        final List<Presence> presences = room.addOutcast(cyBare, "Not here", null, Affiliation.owner, Role.moderator);

        // Assert
        assertAll(
            () -> assertTrue(room.getOutcasts().contains(cyBare), "the change to the affiliation list is stored"),
            () -> assertTrue(room.getOccupants().contains(cy), "the remote occupant is not removed"),
            () -> assertEquals(Role.participant, cy.getRole(), "the remote occupant keeps the role its node announced"),
            () -> assertEquals(Affiliation.none, cy.getAffiliation(), "the remote occupant keeps the affiliation its node announced"),
            () -> assertTrue(presences.isEmpty(), "no presence is produced for the remote occupant: " + presences));
    }

    @Test
    @Tag("fmuc-R40")
    public void testGrantingAnAffiliationToTheAddressOfARemoteOccupantDoesNotRelabelIt() throws Exception {
        // Arrange
        final MUCOccupant cy = admitRemote("Cy");
        final JID cyBare = new JID("cy@west.example");

        // Act
        final List<Presence> asMember = room.addMember(cyBare, null, Affiliation.owner);
        final List<Presence> asAdmin = room.addAdmin(cyBare, Affiliation.owner);

        // Assert
        assertAll(
            () -> assertTrue(room.getAdmins().contains(cyBare), "the change to the affiliation lists is stored"),
            () -> assertTrue(room.getOccupants().contains(cy), "the remote occupant stays"),
            () -> assertEquals(Affiliation.none, cy.getAffiliation(), "the remote occupant keeps the affiliation its node announced"),
            () -> assertEquals(Role.participant, cy.getRole(), "the remote occupant keeps the role its node announced"),
            () -> assertTrue(asMember.isEmpty() && asAdmin.isEmpty(), "no presence relabels the remote occupant: " + asMember + asAdmin));
    }

    @Test
    @Tag("fmuc-R40")
    public void testChangeToTheAffiliationListsStillAppliesToLocalOccupants() throws Exception {
        // Arrange
        final MUCOccupant ada = localJoins("Ada");
        admitRemote("Cy");

        // Act
        room.addOutcast(ada.getUserAddress().asBareJID(), "Not here", null, Affiliation.owner, Role.moderator);

        // Assert
        assertEquals(List.of("Cy"), nicknames(), "a local occupant that is made an outcast is removed, as without federation");
    }

    // --- R38: a withheld address ----------------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R38")
    public void testHistoryOfANonAnonymousRoomDoesNotRecordAnAddressTheNodeWithheld() {
        // Arrange
        room.setCanAnyoneDiscoverJID(true);
        final JID cyUser = new JID("cy@west.example/phone");
        final MUCOccupant cy = adapter.admitRemoteOccupant(WEST, cyUser, "Cy", Role.participant, Affiliation.none, remotePresence("Cy", null));

        // Act
        adapter.deliverFederatedMessage(remoteMessage(cy, "Withheld"), cy);

        // Assert
        final List<Message> history = historyOfTheRoom();
        assertEquals(1, history.size(), "the message is stored in the room's history: " + history);
        assertFalse(history.get(0).toXML().contains("cy@west.example"), "the history does not record an address that the occupant's node withheld: " + history.get(0).toXML());
    }

    @Test
    @Tag("fmuc-R38")
    public void testHistoryOfANonAnonymousRoomRecordsAnAddressTheNodeIncluded() {
        // Arrange
        room.setCanAnyoneDiscoverJID(true);
        final JID cyUser = new JID("cy@west.example/phone");
        final MUCOccupant cy = adapter.admitRemoteOccupant(WEST, cyUser, "Cy", Role.participant, Affiliation.none, remotePresence("Cy", cyUser.toString()));

        // Act
        adapter.deliverFederatedMessage(remoteMessage(cy, "Included"), cy);

        // Assert
        final List<Message> history = historyOfTheRoom();
        assertEquals(1, history.size(), "the message is stored in the room's history: " + history);
        assertTrue(history.get(0).toXML().contains("cy@west.example/phone"), "a non-anonymous room records an address that the node included, as for a local user: " + history.get(0).toXML());
    }

    private List<Message> historyOfTheRoom() {
        final List<Message> result = new ArrayList<>();
        room.getRoomHistory().getMessageHistory().forEachRemaining(result::add);
        return result;
    }

    /**
     * Records the events that the room fires.
     */
    private record RecordingListener(List<String> events) implements MUCEventListener
    {
        @Override public void roomCreated(long roomID, JID roomJID) {}
        @Override public void roomDestroyed(long roomID, JID roomJID) {}
        @Override public void roomClearChatHistory(long roomID, JID roomJID) {}
        @Override public void occupantJoined(JID roomJID, JID user, String nickname) { events.add("occupantJoined " + nickname); }
        @Override public void occupantLeft(JID roomJID, JID user, String nickname) { events.add("occupantLeft " + nickname); }
        @Override public void occupantNickKicked(JID roomJID, String nickname) { events.add("occupantNickKicked " + nickname); }
        @Override public void nicknameChanged(JID roomJID, JID user, String oldNickname, String newNickname) { events.add("nicknameChanged " + oldNickname + " " + newNickname); }
        @Override public void messageReceived(JID roomJID, JID user, String nickname, Message message) { events.add("messageReceived " + nickname + " " + message.getBody()); }
        @Override public void privateMessageRecieved(JID toJID, JID fromJID, Message message) { events.add("privateMessageRecieved " + message.getBody()); }
        @Override public void roomSubjectChanged(JID roomJID, JID user, String newSubject) { events.add("roomSubjectChanged " + newSubject); }
    }
}
