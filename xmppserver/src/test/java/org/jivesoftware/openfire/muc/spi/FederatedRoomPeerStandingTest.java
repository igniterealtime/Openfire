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
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.Role;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import java.util.List;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * Verifies what another node may claim about its occupants (R44 as changed by decision 132): it may not announce a
 * user of a domain that this server hosts, so that it can neither speak for that user nor receive the private
 * messages sent to that user's nickname. A private message from another node's occupant is subject to this room's
 * rule on who may send private messages (R30 as changed by decision 133).
 *
 * @author Matthew Vivian
 */
public class FederatedRoomPeerStandingTest
{
    private static final String LOCAL_ALICE = "alice@" + Fixtures.XMPP_DOMAIN + "/x";

    private FMUCTestHarness h;

    @BeforeAll
    public static void startServer() throws Exception {
        FMUCTestHarness.startServer();
    }

    @AfterAll
    public static void stopServer() {
        FMUCTestHarness.stopServer();
    }

    @BeforeEach
    public void createHarness() {
        FMUCTestHarness.setFmucEnabledForServer(true);
        h = new FMUCTestHarness();
    }

    @Test
    public void testLiveAnnouncementOfAUserOfThisServerIsDropped() {
        // Arrange
        h.acceptJoinFrom(WEST, "Cy");
        h.forget();

        // Act
        h.receive(h.peerPresence(WEST, "alice", LOCAL_ALICE, ""));

        // Assert
        assertAll(
            () -> assertTrue(h.room.admitted.isEmpty(), "a node may not announce a user of a domain this server hosts: " + h.room.events),
            () -> assertTrue(h.sent().isEmpty(), "the announcement is dropped without an answer"));
    }

    @Test
    public void testJoinRequestForAUserOfThisServerDoesNotAdmitThatUser() {
        // Arrange
        h.room.permittedNodes.add(WEST);

        // Act
        h.receive(h.joinRequest(WEST, "alice", LOCAL_ALICE));

        // Assert
        assertTrue(h.room.admitted.isEmpty(), "the occupant of a join request that is a user of this server is not admitted: " + h.room.events);
    }

    @Test
    public void testAnswerThatAnnouncesAUserOfThisServerDoesNotAdmitThatUser() {
        // Arrange
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");

        // Act
        h.receive(h.peerPresence(NORTH, "alice", LOCAL_ALICE, ""));
        h.receive(h.peerPresence(NORTH, "Ben", "ben@north.example/desk", ""));
        h.receive(h.joinSubject(NORTH, "", START.minusSeconds(60)));

        // Assert
        assertEquals(List.of("Ben"), h.room.nicknamesThrough(NORTH), "of the answer, the user of this server is not admitted and the others are");
    }

    @Test
    public void testPrivateMessageToTheNicknameOfAUserOfThisServerDoesNotReachTheNode() {
        // Arrange
        final MUCOccupant ada = h.localJoins("Ada");
        h.acceptJoinFrom(WEST, "Cy");
        h.receive(h.peerPresence(WEST, "alice", LOCAL_ALICE, ""));
        h.forget();

        // Act
        h.handler.propagate(FMUCTestHarness.message("<message type='chat' id='pm-1' from='" + ada.getOccupantJID() + "' to='"
            + FMUCTestHarness.ROOM + "/alice'><body>For Alice only</body></message>"), ada);

        // Assert
        assertTrue(h.sentTo(WEST).isEmpty(), "a private message to that nickname is not sent to the node: " + h.sentTo(WEST));
    }

    /**
     * Federates a room whose setting of who may send private messages is given with WEST (Cy), and seats a local
     * occupant, Ada; then Cy sends Ada a private message.
     *
     * @return the room, which records what it delivered.
     */
    private FMUCFakeRoom roomWhosePolicyIs(final String policy) {
        final FMUCFakeRoom room = spy(new FMUCFakeRoom(FMUCTestHarness.ROOM, h.clock));
        doReturn(policy).when(room).getPrivateMessagePolicy();
        final FMUCHandler handler = new FMUCHandler(room, h.outbox, h.clock, h.settings::get, Runnable::run);
        final JID ada = new JID("ada@" + Fixtures.XMPP_DOMAIN + "/laptop");
        room.addLocalOccupant("Ada", ada, Role.participant, Affiliation.none, FMUCTestHarness.presence("<presence/>"));
        room.permittedNodes.add(WEST);
        final String cy = "cy@west.example/phone";
        handler.process(FMUCTestHarness.presence(h.joinRequest(WEST, "Cy", cy)));
        h.forget();
        handler.process(FMUCTestHarness.message("<message type='chat' id='pm-1' from='" + WEST + "/Cy' to='" + FMUCTestHarness.ROOM + "/Ada'><body>A word</body>" + h.fmucElement(cy) + "</message>"));
        return room;
    }

    @Test
    public void testPrivateMessageFromAnotherNodeIsRefusedWhereNobodyMaySendThem() {
        // Act
        final FMUCFakeRoom room = roomWhosePolicyIs("none");

        // Assert
        final List<Packet> toWest = h.sentTo(WEST);
        assertAll(
            () -> assertTrue(room.privateDeliveries.isEmpty(), "a room that lets nobody send private messages delivers none from another node"),
            () -> assertEquals(1, toWest.size(), "the message is returned to the sending node: " + toWest),
            () -> assertEquals(PacketError.Condition.forbidden, toWest.get(0).getError().getCondition(), "it is returned as forbidden"),
            () -> assertEquals(Message.Type.error, ((Message) toWest.get(0)).getType(), "it is returned as an error message"));
    }

    @Test
    public void testPrivateMessageFromAnotherNodeIsRefusedWhereOnlyModeratorsMaySendThem() {
        // Act
        final FMUCFakeRoom room = roomWhosePolicyIs("moderators");

        // Assert
        assertTrue(room.privateDeliveries.isEmpty(), "the announced role of a remote occupant gives it no standing for private messages (R39), so only a room that lets anyone send them delivers one");
    }

    @Test
    public void testPrivateMessageFromAnotherNodeIsDeliveredWhereAnyoneMaySendThem() {
        // Act
        final FMUCFakeRoom room = roomWhosePolicyIs("anyone");

        // Assert
        assertEquals(1, room.privateDeliveries.size(), "a room that lets anyone send private messages delivers one from another node");
    }

    @Test
    public void testMessageFromANodeCarriesTheOccupantIdentifierThatThisRoomGaveItsAuthor() {
        // Arrange
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        final String forged = h.peerMessage(WEST, "Cy", cy, "m-1", "Claimed", java.util.UUID.randomUUID().toString())
            .replace("</message>", "<occupant-id xmlns='urn:xmpp:occupant-id:0' id='the-id-of-alice'/></message>");

        // Act
        h.receive(forged);

        // Assert
        assertEquals(1, h.room.given.size(), "scenario: the message must be delivered");
        final List<org.dom4j.Element> ids = h.room.given.get(0).message().getElement().elements(org.dom4j.QName.get("occupant-id", "urn:xmpp:occupant-id:0"));
        assertAll(
            () -> assertEquals(1, ids.size(), "the delivered message carries one occupant identifier"),
            () -> assertEquals(h.room.occupant("Cy").getOccupantId(), ids.get(0).attributeValue("id"), "it is the identifier this room gave the author, not the one the node sent"));
    }

    @Test
    public void testHistoryDatedInTheFutureIsKeptWithTheTimeItArrived() {
        // Arrange
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        h.forget();

        // Act
        h.receive(h.peerHistory(WEST, "Dee", "dee@west.example/x", "m-9", "From the future", java.util.UUID.randomUUID().toString(), h.now().plus(java.time.Duration.ofDays(3650))));

        // Assert
        assertEquals(1, h.room.given.size(), "scenario: the history message must be accepted: " + h.room.events);
        assertEquals(h.now(), FMUCStanzas.delayStamp(h.room.given.get(0).message()), "a history message dated more than a minute ahead is kept with the time it arrived, so that it cannot stay the newest of the room's history");
    }

    @Test
    public void testHistoryDatedWithinTheClockMarginKeepsItsTime() {
        // Arrange
        h.acceptJoinFrom(WEST, "Cy");
        h.forget();
        final java.time.Instant stated = h.now().plusSeconds(30);

        // Act
        h.receive(h.peerHistory(WEST, "Dee", "dee@west.example/x", "m-9", "Slightly ahead", java.util.UUID.randomUUID().toString(), stated));

        // Assert
        assertEquals(stated, FMUCStanzas.delayStamp(h.room.given.get(0).message()), "a history message within a minute of this server's clock keeps the time it came with");
    }

    @Test
    public void testJoinSubjectDatedInTheFutureIsAdoptedWithTheTimeItArrived() {
        // Arrange
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");

        // Act
        h.receive(h.joinSubject(NORTH, "Fixed for ten years", h.now().plus(java.time.Duration.ofDays(3650))));

        // Assert
        assertAll(
            () -> assertEquals("Fixed for ten years", h.room.subject.getSubject(), "the joining node adopts the joined node's subject whatever the times say (R34)"),
            () -> assertEquals(h.now(), h.room.subjectTime, "a subject dated more than a minute ahead is kept with the time it arrived, so that later live changes are not refused for good"));
    }

    @Test
    public void testSecondKeyOfAMessageDoesNotGrowWithItsBody() {
        // Arrange
        final String large = "x".repeat(100_000);
        final Message one = FMUCTestHarness.message("<message type='groupchat' from='" + WEST + "/Cy' id='m-1'><body>" + large + "</body></message>");
        final Message other = FMUCTestHarness.message("<message type='groupchat' from='" + WEST + "/Cy' id='m-1'><body>" + large + "y</body></message>");

        // Act
        final String key = FMUCStanzas.fallbackKey(one).orElseThrow();

        // Assert
        assertAll(
            () -> assertEquals(64, key.length(), "the second key is a digest of fixed size, so remembering 1000 messages does not keep 1000 bodies"),
            () -> assertTrue(!key.equals(FMUCStanzas.fallbackKey(other).orElseThrow()), "a different body gives a different key"));
    }

    @Test
    public void testNodeCannotSpoilTheSecondKeyOfAnotherNodesOccupant() {
        // Arrange: Mallory of WEST sends a message under the nickname of Eve of EAST.
        final String mallory = h.acceptJoinFrom(WEST, "Mallory");
        final String eve = h.acceptJoinFrom(org.jivesoftware.openfire.muc.spi.FMUCTestHarness.EAST, "Eve");
        h.receive(h.peerMessage(WEST, "Eve", mallory, "purple7", "yes", null));
        h.forget();

        // Act: Eve sends her own message with that id and body.
        h.receive(h.peerMessage(org.jivesoftware.openfire.muc.spi.FMUCTestHarness.EAST, "Eve", eve, "purple7", "yes", null));

        // Assert
        assertEquals(1, h.room.given.size(), "a node's message is remembered under its author's nickname in this room, so it cannot make another node's occupant's message look like one the room already holds: " + h.room.events);
    }

    @Test
    public void testErrorFromANicknameThatIsNotTheNodesOwnIsNotDelivered() {
        // Arrange
        final MUCOccupant ada = h.localJoins("Ada");
        h.acceptJoinFrom(WEST, "Cy");
        h.forget();

        // Act: WEST returns an "error" from a nickname that none of its occupants holds here.
        h.receive("<message type='error' id='x' from='" + WEST + "/Ada' to='" + FMUCTestHarness.ROOM + "/Ada'><body>Click here</body>"
            + "<fmuc xmlns='http://isode.com/protocol/fmuc' from='" + ada.getUserAddress() + "'/><error type='cancel'><item-not-found xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></message>");

        // Assert
        assertAll(
            () -> assertTrue(h.room.entry(ada).sentDirectly.isEmpty(), "a local occupant is not sent an error that a node returns from a nickname that is not its own occupant's"),
            () -> assertTrue(h.room.privateDeliveries.isEmpty(), "nothing is delivered"));
    }

    @Test
    public void testJoinSubjectIsAdoptedWithoutTheOtherPayloadsOfItsStanza() {
        // Arrange
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");
        final String subject = h.joinSubject(NORTH, "Plain", START.minusSeconds(60))
            .replace("</message>", "<x xmlns='http://jabber.org/protocol/muc#user'><status code='104'/></x><thread>t-1</thread></message>");

        // Act
        h.receive(subject);

        // Assert
        assertAll(
            () -> assertEquals("Plain", h.room.subject.getSubject(), "the text of the subject is adopted (R34)"),
            () -> assertTrue(h.room.subject.getElement().element(org.dom4j.QName.get("x", "http://jabber.org/protocol/muc#user")) == null, "a payload the peer added is not adopted with it: " + h.room.subject.toXML()),
            () -> assertTrue(h.room.subject.getThread() == null, "a thread the peer added is not adopted with it: " + h.room.subject.toXML()));
    }

    @Test
    public void testTimestampBeyondWhatADateHoldsIsTreatedAsAbsent() {
        // Arrange
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        final String presence = h.peerPresence(WEST, "Cy", cy, "<status>Far</status>")
            .replaceFirst("sync_stamp='[^']*'", "sync_stamp='+300000000-01-01T00:00:00Z'");

        // Act
        final FMUCStanzas.Parsed parsed = FMUCStanzas.parse(FMUCTestHarness.presence(presence), h.now());

        // Assert
        assertAll(
            () -> assertTrue(presence.contains("+300000000"), "scenario: the presence must carry the far timestamp: " + presence),
            () -> assertTrue(parsed.stamp() == null, "a timestamp outside the years a date can hold is treated as absent (R49)"));
    }

    @Test
    public void testTimestampFarAheadIsNotKeptAsTheLatestReceived() {
        // Arrange
        final FMUCFederation federation = new FMUCFederation(WEST, FMUCFederation.Role.JOINED);

        // Act
        federation.received(h.now(), h.now().minusSeconds(10));
        federation.received(h.now(), h.now().plus(java.time.Duration.ofDays(365)));

        // Assert
        assertEquals(h.now().minusSeconds(10), federation.getLatestStamp(), "a timestamp more than a minute ahead is not kept as the latest, which every later join would ask for history since");
    }

    @Test
    public void testHistoryNamingAnOccupantAddressOnAServiceOfThisServerIsRefused() {
        // Arrange
        final org.jivesoftware.openfire.XMPPServer server = org.jivesoftware.openfire.XMPPServer.getInstance();
        final JID onOurService = new JID("lobby@conference." + Fixtures.XMPP_DOMAIN + "/Alice");
        doReturn(true).when(server).matchesComponent(onOurService);
        try {
            h.acceptJoinFrom(WEST, "Cy");
            h.forget();

            // Act
            h.receive(h.peerHistory(WEST, "Alice", onOurService.toString(), "m-1", "Words for Alice", java.util.UUID.randomUUID().toString(), h.now().minusSeconds(60)));

            // Assert
            assertTrue(h.room.given.isEmpty(), "history whose author is an address on a service of this server is refused (R46): " + h.room.events);
        } finally {
            doReturn(false).when(server).matchesComponent(onOurService);
        }
    }

    @Test
    public void testHistoryUnderANicknameReservedForAMemberIsRefused() {
        // Arrange
        final FMUCFakeRoom room = spy(new FMUCFakeRoom(FMUCTestHarness.ROOM, h.clock));
        doReturn(true).when(room).isNicknameReserved("Alice");
        final FMUCHandler handler = new FMUCHandler(room, h.outbox, h.clock, h.settings::get, Runnable::run);
        room.permittedNodes.add(WEST);
        handler.process(FMUCTestHarness.presence(h.joinRequest(WEST, "Cy", "cy@west.example/phone")));

        // Act
        handler.process(FMUCTestHarness.message(h.peerHistory(WEST, "Alice", "alice@west.example/x", "m-1", "Not the member", java.util.UUID.randomUUID().toString(), h.now().minusSeconds(60))));

        // Assert
        assertTrue(room.given.isEmpty(), "history under a nickname that a member of this room has reserved is refused (R46): " + room.events);
    }
}
