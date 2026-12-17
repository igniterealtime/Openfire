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
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.ForbiddenException;
import org.jivesoftware.openfire.muc.MUCEventDispatcher;
import org.jivesoftware.openfire.muc.MUCEventListener;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MUCRoomFMUCAdapter;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.jivesoftware.openfire.muc.NotAllowedException;
import org.jivesoftware.openfire.muc.Role;
import org.jivesoftware.openfire.muc.ServiceUnavailableException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
import static org.mockito.Mockito.clearInvocations;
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
    private static PacketRouter router;

    private MultiUserChatService service;
    private MUCRoom room;
    private FMUCRoom adapter;
    private final List<String> events = new ArrayList<>();
    private final MUCEventListener listener = new RecordingListener(events);

    @BeforeAll
    public static void startServer() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        // A room that has an owner looks up group members when a user joins it, which needs the caches.
        org.jivesoftware.util.cache.CacheFactory.initialize();
        server = Fixtures.mockXMPPServer();
        doReturn(mock(MultiUserChatManager.class, withSettings().lenient())).when(server).getMultiUserChatManager();
        router = mock(PacketRouter.class);
        doReturn(router).when(server).getPacketRouter();
        //noinspection deprecation
        XMPPServer.setInstance(server);
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(true);
        MultiUserChatManager.MASTER_KEY.setValue("a-site-key-for-occupant-ids");
    }

    @AfterAll
    public static void stopServer() {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
        Fixtures.clearExistingProperties();
    }

    @BeforeEach
    public void createRoom() throws Exception {
        service = mock(MultiUserChatService.class, withSettings().lenient());
        doReturn("talk").when(service).getServiceName();
        doReturn(SERVICE_DOMAIN).when(service).getServiceDomain();
        doReturn(new ReentrantLock()).when(service).getChatRoomLock(any());
        // The service's history settings, which a room takes as its own: Openfire's defaults (the last 25 messages).
        doReturn(new org.jivesoftware.openfire.muc.HistoryStrategy(null, null)).when(service).getHistoryStrategy();
        // A name of its own for each test: the history of a room outlives the room object.
        room = new MUCRoom(service, "harbour-" + UUID.randomUUID());
        room.unlock(Affiliation.owner);
        adapter = MUCRoomFMUCAdapter.of(room, FMUCRoom.Access.GRANTED);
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

    // --- Through a handler: what a node sends, as far as the room's events and its list of permitted rooms ---------------

    /**
     * A handler for the room under test, working on the room through its adapter, with federation switched on for the
     * room.
     */
    private FMUCHandler handlerOnTheRoom(FMUCTestHarness.RecordingOutbox outbox) {
        room.setFmucEnabled(true);
        return new FMUCHandler(adapter, outbox, Clock.systemUTC(), FMUCSettings::defaults, Runnable::run);
    }

    /**
     * A join request from WEST, with the first-join marker, for one of its occupants.
     */
    private String joinRequestFromWest(String nickname, String user) {
        return "<presence from='" + WEST + "/" + nickname + "' to='" + room.getJID() + "/" + nickname + "'>"
            + "<fmuc xmlns='" + FMUCTestHarness.FMUC_NS + "' from='" + user + "' initial='true' sync_stamp='" + FMUCTestHarness.stamp(Instant.now()) + "'/>"
            + "<x xmlns='" + FMUCTestHarness.MUC_NS + "'/>" + FMUCTestHarness.item("participant", "none", user) + "</presence>";
    }

    @Test
    @Tag("fmuc-R68")
    @Tag("fmuc-needs-R9")
    public void testMessageThatAHandlerAcceptsFromANodeFiresMessageReceivedOnce() {
        // Arrange
        room.setFmucInboundNodes(Set.of(WEST));
        final FMUCHandler handler = handlerOnTheRoom(new FMUCTestHarness.RecordingOutbox());
        handler.process(FMUCTestHarness.parse(joinRequestFromWest("Cy", "cy@west.example/phone")));
        assertEquals(List.of("Cy"), nicknames(), "scenario: the node's occupant must be in the room");
        events.clear();

        // Act
        handler.process(FMUCTestHarness.parse("<message type='groupchat' id='m-1' from='" + WEST + "/Cy' to='" + room.getJID() + "'><body>Hello from the west</body>"
            + "<fmuc xmlns='" + FMUCTestHarness.FMUC_NS + "' from='cy@west.example/phone' sync_stamp='" + FMUCTestHarness.stamp(Instant.now())
            + "' origin_id='" + UUID.randomUUID() + "'/></message>"));

        // Assert
        assertEquals(List.of("messageReceived Cy Hello from the west"), events.stream().filter(event -> event.startsWith("messageReceived")).collect(Collectors.toList()),
            "a message that the handler accepts from a node fires 'messageReceived' once on the room, as a local message does");
    }

    @Test
    @Tag("fmuc-R3")
    public void testRoomWhoseListWasNeverSetRefusesAJoin() {
        // Arrange: a room on which no list of permitted rooms was ever set.
        final FMUCTestHarness.RecordingOutbox outbox = new FMUCTestHarness.RecordingOutbox();
        final FMUCHandler handler = handlerOnTheRoom(outbox);

        // Act
        handler.process(FMUCTestHarness.parse(joinRequestFromWest("Cy", "cy@west.example/phone")));

        // Assert
        assertAll(
            () -> assertEquals(1, outbox.sent.stream().filter(FMUCTestHarness::isRefusal).filter(stanza -> WEST.equals(stanza.getTo())).count(),
                "a room whose list of permitted rooms was never set permits no room: the request is refused: " + FMUCTestHarness.describe(outbox.sent)),
            () -> assertTrue(nicknames().isEmpty(), "the occupant of a refused request is not in the room: " + nicknames()),
            () -> assertTrue(events.isEmpty(), "nothing is shown to the room: " + events));
    }

    // --- R63 with a full history: what the room missed is not pushed out by what it is sent ------------------------------

    private static final JID NORTH = new JID("orchard@rooms.north.example");
    private static final String BEN = "ben@north.example/desk";

    /**
     * A local occupant says something: the room stores the message in its history, as it does when it broadcasts it,
     * and the handler propagates it.
     */
    private void says(FMUCHandler handler, MUCOccupant occupant, String body) {
        final Message message = new Message();
        message.setType(Message.Type.groupchat);
        message.setFrom(occupant.getOccupantJID());
        message.setTo(room.getJID());
        message.setID("m-" + UUID.randomUUID());
        message.setBody(body);
        message.addChildElement("stanza-id", "urn:xmpp:sid:0").addAttribute("by", room.getJID().toBareJID()).addAttribute("id", UUID.randomUUID().toString());
        room.getRoomHistory().addMessage(message.createCopy());
        handler.propagate(message, occupant);
    }

    /**
     * The wall clock, which a room stamps the messages that it stores with, moved on by what a test advances it by: a
     * handler given this clock measures time as the room does, and can still be made to reach its deadlines at once.
     */
    private static final class WallClock extends Clock
    {
        private Duration offset = Duration.ZERO;

        void advance(Duration duration) {
            offset = offset.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.now().plus(offset);
        }
    }

    /**
     * The newest time with which the room stamped a message of its history.
     */
    private Instant newestStampInTheRoomsHistory() {
        return historyOfTheRoom().stream()
            .map(message -> Instant.parse(message.getChildElement("delay", "urn:xmpp:delay").attributeValue("stamp")))
            .max(Instant::compareTo).orElseThrow();
    }

    /**
     * Waits until the wall clock, to the millisecond to which the room stamps what it stores, is past a time, so that
     * what the room stores next is stamped later than it. Gives up after five seconds of monotonic time, as when the
     * wall clock was set back, and fails naming both times.
     */
    private static void untilTheWallClockIsPast(Instant instant) {
        final long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (!Instant.now().truncatedTo(ChronoUnit.MILLIS).isAfter(instant)) {
            if (System.nanoTime() - deadline > 0) {
                org.junit.jupiter.api.Assertions.fail("scenario: the wall clock (" + Instant.now() + ") did not pass " + instant + " within five seconds");
            }
            Thread.onSpinWait();
        }
    }

    private String presenceOfBen() {
        return "<presence from='" + NORTH + "/Ben' to='" + room.getJID() + "'>"
            + "<fmuc xmlns='" + FMUCTestHarness.FMUC_NS + "' from='" + BEN + "' sync_stamp='" + FMUCTestHarness.stamp(Instant.now()) + "'/>"
            + FMUCTestHarness.item("participant", "none", BEN) + "</presence>";
    }

    private String historyOfBen(String body, Instant original) {
        return "<message type='groupchat' id='h-" + UUID.randomUUID() + "' from='" + NORTH + "/Ben' to='" + room.getJID() + "'><body>" + body + "</body>"
            + "<delay xmlns='urn:xmpp:delay' from='" + NORTH + "' stamp='" + FMUCTestHarness.stamp(original) + "'/>"
            + "<fmuc xmlns='" + FMUCTestHarness.FMUC_NS + "' from='" + BEN + "' sync_stamp='" + FMUCTestHarness.stamp(original) + "' origin_id='" + UUID.randomUUID() + "'/></message>";
    }

    private String subjectOfNorth(Instant setAt) {
        return "<message type='groupchat' from='" + NORTH + "' to='" + room.getJID() + "'><subject></subject>"
            + "<delay xmlns='urn:xmpp:delay' from='" + NORTH + "' stamp='" + FMUCTestHarness.stamp(setAt) + "'/>"
            + "<fmuc xmlns='" + FMUCTestHarness.FMUC_NS + "' from='" + NORTH + "' sync_stamp='" + FMUCTestHarness.stamp(setAt) + "'/></message>";
    }

    /**
     * R12 and R63 send the joined node, straight after the join completes (R10, which merges the answer's history),
     * every message in the joining room's history that did not come from the peer and was accepted after the room last
     * had confirmation. R36 merges the answer's history in order of each message's original time, and R37 limits the
     * history to what the room keeps (25 messages by default). A message said here while the link was down is newer
     * than anything the joined node sends from before the failure, so merging that older history into a full room must
     * not push it out of the history before R63 reads it.
     *
     * The profile does not say in so many words whether R63 reads the history before or after the merge; this test
     * takes the reading that loses fewer messages, under which the message is sent either way.
     */
    @Test
    @Tag("fmuc-R63")
    @Tag("fmuc-needs-R36")
    @Tag("fmuc-needs-R37")
    public void testMessageSaidWhileTheLinkWasDownIsSentBackAlsoWhenTheMergedHistoryFillsTheRoomsHistory() throws Exception {
        // Arrange: muc 'harbour' joins NORTH, and Ada talks.
        final FMUCTestHarness.MutableClock clock = new FMUCTestHarness.MutableClock(Instant.now());
        final FMUCTestHarness.RecordingOutbox outbox = new FMUCTestHarness.RecordingOutbox();
        room.setFmucEnabled(true);
        room.setFmucOutboundNode(NORTH);
        room.setFmucOutboundMode(FMUCMode.MasterMaster);
        final FMUCHandler handler = new FMUCHandler(adapter, outbox, clock, FMUCSettings::defaults, Runnable::run);
        final MUCOccupant ada = localJoins("Ada");
        handler.join(ada);
        handler.propagate(ada.getPresence(), ada);
        assertTrue(outbox.sent.stream().anyMatch(FMUCTestHarness::isJoinRequest), "scenario: the room must ask NORTH to join it: " + FMUCTestHarness.describe(outbox.sent));
        handler.process(FMUCTestHarness.parse(presenceOfBen()));
        handler.process(FMUCTestHarness.parse(subjectOfNorth(clock.instant().minusSeconds(86400))));
        assertEquals(FMUCFederation.Phase.FEDERATED, handler.getOutboundFederation().getPhase(), "scenario: the room must have joined NORTH: " + FMUCTestHarness.describe(outbox.sent));
        final Instant beforeTheFailure = clock.instant();

        // The link fails: a message that Ada says comes back undelivered.
        outbox.sent.clear();
        says(handler, ada, "said before the failure");
        final Packet sent = outbox.sent.stream().filter(stanza -> stanza instanceof Message).findFirst().orElseThrow();
        handler.processPeerError(FMUCTestHarness.parse("<message type='error' id='" + sent.getID() + "' from='" + NORTH + "' to='" + sent.getFrom() + "'>"
            + "<error type='cancel'><remote-server-not-found xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></message>"));
        assertEquals(FMUCFederation.Phase.WAITING, handler.getOutboundFederation().getPhase(), "scenario: the failure must interrupt the federation");

        // While the link is down Ada says the message under test, and ten more.
        clock.advance(Duration.ofSeconds(1));
        says(handler, ada, "said while the link was down");
        for (int i = 1; i <= 10; i++) {
            says(handler, ada, "said later " + i);
        }
        outbox.sent.clear();

        // Act: the room joins again, and NORTH answers with twenty messages of its history from before the failure.
        for (int i = 0; i < FMUCSettings.defaults().retryInitial().toSeconds() + 2 && outbox.sent.stream().noneMatch(FMUCTestHarness::isProbe); i++) {
            clock.advance(Duration.ofSeconds(1));
            handler.tick(clock.instant());
        }
        // The room probes the link that failed before it asks to join again; NORTH answers the probe.
        final Packet probe = outbox.sent.stream().filter(FMUCTestHarness::isProbe).findFirst().orElseThrow(() -> new AssertionError("scenario: the room must probe the link to NORTH: " + FMUCTestHarness.describe(outbox.sent)));
        handler.processProbeAnswer(IQ.createResultIQ((IQ) probe));
        assertTrue(outbox.sent.stream().anyMatch(FMUCTestHarness::isJoinRequest), "scenario: the room must join NORTH again: " + FMUCTestHarness.describe(outbox.sent));
        outbox.sent.clear();
        handler.process(FMUCTestHarness.parse(presenceOfBen()));
        for (int i = 0; i < 20; i++) {
            handler.process(FMUCTestHarness.parse(historyOfBen("said in the north " + i, beforeTheFailure.minusSeconds(600 - i))));
        }
        handler.process(FMUCTestHarness.parse(subjectOfNorth(clock.instant().minusSeconds(86400))));

        // Assert
        final List<String> sentBack = outbox.sent.stream().filter(stanza -> stanza instanceof Message && ((Message) stanza).getBody() != null)
            .map(stanza -> ((Message) stanza).getBody()).collect(Collectors.toList());
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, handler.getOutboundFederation().getPhase(), "the join completes"),
            () -> assertEquals(25, historyOfTheRoom().size(), "scenario: the room's history is full, holding the 25 messages it keeps of the 32 said here and merged: "
                + historyOfTheRoom().stream().map(Message::getBody).collect(Collectors.toList())),
            () -> assertTrue(historyOfTheRoom().stream().anyMatch(message -> message.getBody() != null && message.getBody().startsWith("said in the north")),
                "scenario: the history that the join brought was merged into the room's history: " + historyOfTheRoom().stream().map(Message::getBody).collect(Collectors.toList())),
            () -> assertTrue(sentBack.contains("said while the link was down"), "a message said while the link was down is sent back after the join, also when the history that the join merged fills the room's history: " + sentBack),
            () -> assertTrue(sentBack.containsAll(List.of("said later 1", "said later 10")), "so are the messages said after it: " + sentBack),
            () -> assertTrue(sentBack.stream().noneMatch(body -> body.startsWith("said in the north")), "nothing that came from NORTH is sent back to it: " + sentBack));
    }

    /**
     * R63 reads the joining room's history as it stood before the answer's history was merged into it (R36). When the
     * joined node sends history said on its side while the link was down, those messages are newer than one said here
     * just before the link failed, and merging them into a full room pushes that message out of the room's history
     * (R37). It is still sent back, as are the messages said here while the link was down.
     */
    @Test
    @Tag("fmuc-R63")
    @Tag("fmuc-needs-R36")
    @Tag("fmuc-needs-R37")
    public void testMessageThatNewerMergedHistoryPushesOutOfTheRoomsHistoryIsStillSentBack() throws Exception {
        // Arrange: the room's history is already nearly full when it joins NORTH. The room stamps what it stores with the
        // wall clock, so the handler is given the same clock (moved on only for its retry), and the times that R63
        // compares are this server's own, as the profile says.
        final WallClock clock = new WallClock();
        final FMUCTestHarness.RecordingOutbox outbox = new FMUCTestHarness.RecordingOutbox();
        room.setFmucEnabled(true);
        room.setFmucOutboundNode(NORTH);
        room.setFmucOutboundMode(FMUCMode.MasterMaster);
        final FMUCHandler handler = new FMUCHandler(adapter, outbox, clock, FMUCSettings::defaults, Runnable::run);
        final MUCOccupant ada = localJoins("Ada");
        for (int i = 1; i <= 24; i++) {
            final Message earlier = new Message();
            earlier.setType(Message.Type.groupchat);
            earlier.setFrom(ada.getOccupantJID());
            earlier.setTo(room.getJID());
            earlier.setBody("said before the federation " + i);
            room.getRoomHistory().addMessage(earlier);
        }
        final Instant olderMessagesStored = newestStampInTheRoomsHistory();
        untilTheWallClockIsPast(olderMessagesStored);
        handler.join(ada);
        handler.propagate(ada.getPresence(), ada);
        handler.process(FMUCTestHarness.parse(presenceOfBen()));
        handler.process(FMUCTestHarness.parse(subjectOfNorth(clock.instant().minusSeconds(86400))));
        final Instant joined = clock.instant();
        assertEquals(FMUCFederation.Phase.FEDERATED, handler.getOutboundFederation().getPhase(), "scenario: the room must have joined NORTH: " + FMUCTestHarness.describe(outbox.sent));
        assertTrue(joined.isAfter(olderMessagesStored), "scenario: by the handler's clock the join completes after the older messages were stored: " + joined + " and " + olderMessagesStored);

        // Ada says the message under test, which fills the room's history, and the link fails before it is confirmed:
        // it comes back undelivered.
        outbox.sent.clear();
        untilTheWallClockIsPast(joined);
        says(handler, ada, "said just before the failure");
        final Instant underTestStored = newestStampInTheRoomsHistory();
        assertTrue(underTestStored.isAfter(joined), "scenario: the message under test is stored after the join completed: " + underTestStored + " and " + joined);
        assertEquals(25, historyOfTheRoom().size(), "scenario: the room's history must be full once the message is said");
        final Packet sent = outbox.sent.stream().filter(stanza -> stanza instanceof Message).findFirst().orElseThrow();
        handler.processPeerError(FMUCTestHarness.parse("<message type='error' id='" + sent.getID() + "' from='" + NORTH + "' to='" + sent.getFrom() + "'>"
            + "<error type='cancel'><remote-server-not-found xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></message>"));
        assertEquals(FMUCFederation.Phase.WAITING, handler.getOutboundFederation().getPhase(), "scenario: the failure must interrupt the federation");

        // While the link is down Ada says five more messages.
        for (int i = 1; i <= 5; i++) {
            says(handler, ada, "said while the link was down " + i);
        }
        outbox.sent.clear();

        // Act: the room joins again, and NORTH answers with twenty-five messages said on its side while the link was down,
        // each newer than anything the room holds, so that merging them leaves none of the room's own messages in its
        // history.
        for (int i = 0; i < FMUCSettings.defaults().retryInitial().toSeconds() + 2 && outbox.sent.stream().noneMatch(FMUCTestHarness::isProbe); i++) {
            clock.advance(Duration.ofSeconds(1));
            handler.tick(clock.instant());
        }
        // The room probes the link that failed before it asks to join again; NORTH answers the probe.
        final Packet probe = outbox.sent.stream().filter(FMUCTestHarness::isProbe).findFirst().orElseThrow(() -> new AssertionError("scenario: the room must probe the link to NORTH: " + FMUCTestHarness.describe(outbox.sent)));
        handler.processProbeAnswer(IQ.createResultIQ((IQ) probe));
        assertTrue(outbox.sent.stream().anyMatch(FMUCTestHarness::isJoinRequest), "scenario: the room must join NORTH again: " + FMUCTestHarness.describe(outbox.sent));
        outbox.sent.clear();
        final Instant newestHere = newestStampInTheRoomsHistory();
        handler.process(FMUCTestHarness.parse(presenceOfBen()));
        for (int i = 0; i < 25; i++) {
            handler.process(FMUCTestHarness.parse(historyOfBen("said in the north while the link was down " + i, newestHere.plusMillis(i + 1))));
        }
        handler.process(FMUCTestHarness.parse(subjectOfNorth(clock.instant().minusSeconds(86400))));

        // Assert
        final List<String> historyAfter = historyOfTheRoom().stream().map(Message::getBody).collect(Collectors.toList());
        final List<String> sentBack = outbox.sent.stream().filter(stanza -> stanza instanceof Message && ((Message) stanza).getBody() != null)
            .map(stanza -> ((Message) stanza).getBody()).collect(Collectors.toList());
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, handler.getOutboundFederation().getPhase(), "the join completes"),
            () -> assertTrue(historyAfter.stream().anyMatch(body -> body.startsWith("said in the north")), "scenario: the answer's history was merged into the room's history: " + historyAfter),
            () -> assertFalse(historyAfter.contains("said just before the failure"), "scenario: merging the newer history pushed the message under test out of the room's history: " + historyAfter),
            () -> assertTrue(sentBack.contains("said just before the failure"), "a message that the merge pushed out of the room's history is still sent back: R63 reads the history as it stood before the merge: " + sentBack),
            () -> assertTrue(sentBack.containsAll(List.of("said while the link was down 1", "said while the link was down 2", "said while the link was down 3",
                "said while the link was down 4", "said while the link was down 5")), "so is every message said here while the link was down: " + sentBack),
            () -> assertTrue(sentBack.stream().noneMatch(body -> body.startsWith("said in the north") || body.startsWith("said before the federation")),
                "nothing that came from NORTH, or that was said before the room last had confirmation, is sent back: " + sentBack));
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

    /**
     * A local moderator of the room: Ada, who is an owner of the room and so joins it as a moderator.
     */
    private MUCOccupant localModerator() throws Exception {
        room.addOwner(new JID("ada@" + Fixtures.XMPP_DOMAIN), Affiliation.owner);
        final MUCOccupant ada = localJoins("Ada");
        assertEquals(Role.moderator, ada.getRole(), "scenario: an owner of the room must join it as a moderator");
        return ada;
    }

    /**
     * A request of the room's admin namespace (XEP-0045) from a local moderator, setting the role of an occupant by
     * nickname.
     */
    private IQ roleChangeByNickname(MUCOccupant actor, String nickname, String role) throws Exception {
        return new IQ(DocumentHelper.parseText("<iq type='set' id='r-" + UUID.randomUUID() + "' from='" + actor.getUserAddress() + "' to='" + room.getJID()
            + "'><query xmlns='http://jabber.org/protocol/muc#admin'><item nick='" + nickname + "' role='" + role + "'/></query></iq>").getRootElement());
    }

    /**
     * Whether a request of the admin namespace was refused with 'not-allowed': the handler threw NotAllowedException,
     * which its caller answers with that condition, or it answered with that condition itself.
     */
    private static boolean refusedAsNotAllowed(IQ request, Exception thrown) {
        if (thrown instanceof NotAllowedException) {
            return true;
        }
        final ArgumentCaptor<Packet> routed = ArgumentCaptor.forClass(Packet.class);
        org.mockito.Mockito.verify(router, org.mockito.Mockito.atLeast(0)).route(routed.capture());
        return routed.getAllValues().stream().anyMatch(packet -> packet instanceof IQ answer
            && request.getID().equals(answer.getID()) && answer.getType() == IQ.Type.error
            && answer.getError() != null && answer.getError().getCondition() == PacketError.Condition.not_allowed);
    }

    private static Exception thrownBy(org.junit.jupiter.api.function.Executable action) {
        try {
            action.execute();
            return null;
        } catch (Exception e) {
            return e;
        } catch (Throwable t) {
            throw new AssertionError(t);
        }
    }

    @Test
    @Tag("fmuc-R88")
    @Tag("fmuc-R39")
    public void testKickOfARemoteOccupantIsRefusedWithoutAFederationToSendItThrough() throws Exception {
        // Arrange
        final MUCOccupant ada = localModerator();
        final MUCOccupant cy = admitRemote("Cy");

        // Act and Assert
        assertThrows(NotAllowedException.class, () -> room.kickOccupant(cy.getUserAddress(), Affiliation.owner, Role.moderator, ada.getUserAddress(), "Ada", "Out"),
            "a request to kick an occupant known through another node is refused with not-allowed when the room has no federation to send it through");
        assertAll(
            () -> assertTrue(room.getOccupants().contains(cy), "the remote occupant is still in the room"),
            () -> assertEquals(Role.participant, cy.getRole(), "the remote occupant keeps the role its node announced"));
    }

    @Test
    @Tag("fmuc-R40")
    @Tag("fmuc-R39")
    public void testModeratorCannotChangeTheRoleOfARemoteOccupant() throws Exception {
        // Arrange
        localModerator();
        final MUCOccupant cy = admitRemote("Cy");

        // Act
        final Exception toVisitor = thrownBy(() -> room.addVisitor(cy.getUserAddress(), Affiliation.owner, Role.moderator));
        final Exception toParticipant = thrownBy(() -> room.addParticipant(cy.getUserAddress(), "Voice", Affiliation.owner, Role.moderator));

        // Assert
        assertAll(
            () -> assertTrue(toVisitor instanceof NotAllowedException, "revoking the voice of an occupant known through another node is refused with not-allowed, but was: " + toVisitor),
            () -> assertTrue(toParticipant instanceof NotAllowedException, "setting the role of an occupant known through another node is refused with not-allowed, but was: " + toParticipant),
            () -> assertEquals(Role.participant, cy.getRole(), "the remote occupant keeps the role its node announced"),
            () -> assertTrue(room.getOccupants().contains(cy), "the remote occupant is still in the room"));
    }

    @Test
    @Tag("fmuc-R40")
    @Tag("fmuc-R39")
    public void testModeratorCannotMakeARemoteOccupantAModerator() throws Exception {
        // Arrange
        localModerator();
        final MUCOccupant cy = admitRemote("Cy");

        // Act
        final Exception toModerator = thrownBy(() -> room.addModerator(cy.getUserAddress(), Affiliation.owner));

        // Assert
        assertAll(
            () -> assertTrue(toModerator instanceof ForbiddenException, "a request to make an occupant known through another node a moderator is refused with ForbiddenException, the refusal that the method declares (R40), but was: " + toModerator),
            () -> assertEquals(Role.participant, cy.getRole(), "the remote occupant keeps the role its node announced"),
            () -> assertTrue(room.getOccupants().contains(cy), "the remote occupant is still in the room"));
    }

    @Test
    @Tag("fmuc-R40")
    @Tag("fmuc-R39")
    @Tag("fmuc-R88")
    public void testRoleChangeOrKickOfARemoteOccupantByNicknameIsRefusedWithoutAFederation() throws Exception {
        // Arrange
        final MUCOccupant ada = localModerator();
        final MUCOccupant cy = admitRemote("Cy");
        clearInvocations(router);
        final IQ toVisitor = roleChangeByNickname(ada, "Cy", "visitor");
        final IQ kick = roleChangeByNickname(ada, "Cy", "none");

        // Act
        final Exception visitorThrown = thrownBy(() -> room.getIQAdminHandler().handleIQ(toVisitor, ada));
        final Exception kickThrown = thrownBy(() -> room.getIQAdminHandler().handleIQ(kick, ada));

        // Assert
        assertAll(
            () -> assertTrue(refusedAsNotAllowed(toVisitor, visitorThrown), "a moderator's request to change the role of an occupant known through another node, by nickname, is refused with not-allowed, but was: " + visitorThrown),
            () -> assertTrue(refusedAsNotAllowed(kick, kickThrown), "a moderator's request to kick an occupant known through another node, by nickname, is refused with not-allowed when the room has no federation to send it through, but was: " + kickThrown),
            () -> assertEquals(Role.participant, cy.getRole(), "the remote occupant keeps the role its node announced"),
            () -> assertTrue(room.getOccupants().contains(cy), "the remote occupant is still in the room"));
    }

    /**
     * A kick by nickname of an occupant known through another node does not kick an occupant of this room that shares
     * its bare address: the occupant that the nickname selects is the one whose kick is relayed or refused.
     */
    @Test
    @Tag("fmuc-R88")
    @Tag("fmuc-R40")
    public void testKickByNicknameOfARemoteOccupantLeavesALocalOccupantOfTheSameAccountInTheRoom() throws Exception {
        // Arrange
        final MUCOccupant ada = localModerator();
        final JID cyHere = new JID("cy@west.example/laptop");
        final Presence join = new Presence();
        join.setFrom(cyHere);
        join.setTo(new JID(room.getJID().getNode(), room.getJID().getDomain(), "LocalCy"));
        join.addChildElement("x", "http://jabber.org/protocol/muc");
        final MUCOccupant localCy = room.joinRoom("LocalCy", null, null, cyHere, join);
        final MUCOccupant cy = admitRemote("Cy");
        clearInvocations(router);
        final IQ kick = roleChangeByNickname(ada, "Cy", "none");

        // Act
        final Exception kickThrown = thrownBy(() -> room.getIQAdminHandler().handleIQ(kick, ada));

        // Assert
        assertAll(
            () -> assertTrue(refusedAsNotAllowed(kick, kickThrown), "a kick of the remote occupant, by nickname, is refused with not-allowed when the room has no federation to send it through, but was: " + kickThrown),
            () -> assertTrue(room.getOccupants().contains(localCy), "the local occupant of the same account, which the nickname did not select, is still in the room"),
            () -> assertTrue(room.getOccupants().contains(cy), "the remote occupant is still in the room"));
    }

    @Test
    @Tag("fmuc-R40")
    public void testModeratorCanStillKickAndChangeTheRoleOfALocalOccupant() throws Exception {
        // Arrange
        final MUCOccupant ada = localModerator();
        final MUCOccupant bea = localJoins("Bea");
        final MUCOccupant dot = localJoins("Dot");
        admitRemote("Cy");

        // Act
        room.addVisitor(bea.getUserAddress(), Affiliation.owner, Role.moderator);
        final Role beaAfterTheCall = room.getOccupantsByNickname("Bea").get(0).getRole();
        room.getIQAdminHandler().handleIQ(roleChangeByNickname(ada, "Bea", "participant"), ada);
        final Role beaAfterTheRequest = room.getOccupantsByNickname("Bea").get(0).getRole();
        room.kickOccupant(dot.getUserAddress(), Affiliation.owner, Role.moderator, ada.getUserAddress(), "Ada", "Out");

        // Assert
        assertAll(
            () -> assertEquals(Role.visitor, beaAfterTheCall, "a moderator can still revoke the voice of a local occupant"),
            () -> assertEquals(Role.participant, beaAfterTheRequest, "a moderator can still change the role of a local occupant, directly and by nickname"),
            () -> assertEquals(List.of("Ada", "Bea", "Cy"), nicknames(), "a moderator can still kick a local occupant"));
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
