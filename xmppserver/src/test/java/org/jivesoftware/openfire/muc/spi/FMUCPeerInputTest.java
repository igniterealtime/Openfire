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

import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.Role;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.EAST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.FMUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.MUC_USER_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.STANZA_ID_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.hasFmucChild;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.isRefusal;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.statusCodes;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests of {@link FMUCHandler} for the forms of what a peer sends and the answers the room gives to what it may
 * not accept: rules R3, R4, R20, R32, R36, R43 and R48 of the FMUC profile
 * (doc/plans/2026-11-28-fmuc-federated-muc-rework.md). Each test pins a behaviour that the profile requires and that a
 * plausible wrong implementation (one branch of a check inverted, one call left out) would not show.
 *
 * The room under test is 'harbour', with the local occupant Ada. 'quay' (WEST) has joined it and contributed Cy;
 * 'mill' (EAST) has joined it and contributed Eve.
 *
 * @author Matthew Vivian
 */
public class FMUCPeerInputTest
{
    private FMUCTestHarness h;
    private MUCOccupant ada;
    private String cy;

    @BeforeAll
    public static void startServer() throws Exception {
        FMUCTestHarness.startServer();
    }

    @AfterAll
    public static void stopServer() {
        FMUCTestHarness.stopServer();
    }

    @BeforeEach
    public void federate() {
        FMUCTestHarness.setFmucEnabledForServer(true);
        h = new FMUCTestHarness();
        h.room.occupantsCanChangeSubject = true;
        ada = h.localJoins("Ada");
        cy = h.acceptJoinFrom(WEST, "Cy");
        h.acceptJoinFrom(EAST, "Eve");
    }

    // --- R43: forms that are not in the wire format -------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
        "<message type='groupchat' from='quay@chat.west.example' to='harbour@talk.test.xmpp.domain' id='y1'><body>from the bare address of the room</body><fmuc xmlns='http://isode.com/protocol/fmuc' from='cy@west.example/phone'/></message>",
        "<message type='groupchat' from='quay@chat.west.example/Cy' to='harbour@talk.test.xmpp.domain' id='y2'><fmuc xmlns='http://isode.com/protocol/fmuc' from='cy@west.example/phone'/></message>",
        "<message type='chat' from='quay@chat.west.example/Cy' to='harbour@talk.test.xmpp.domain/Ada' id='y3'><body>private, with no author</body><fmuc xmlns='http://isode.com/protocol/fmuc'/></message>",
        "<message type='headline' from='quay@chat.west.example/Cy' to='harbour@talk.test.xmpp.domain' id='y4'><body>a headline</body><fmuc xmlns='http://isode.com/protocol/fmuc' from='cy@west.example/phone'/></message>",
        "<message from='quay@chat.west.example/Cy' to='harbour@talk.test.xmpp.domain' id='y5'><body>a normal message to the room</body><fmuc xmlns='http://isode.com/protocol/fmuc' from='cy@west.example/phone'/></message>"
    })
    @Tag("fmuc-R43")
    public void testMessageThatIsNotOneOfTheFormsIsDroppedWithoutAnException(String xml) {
        // Act and Assert
        assertDoesNotThrow(() -> h.receive(xml), "a message that is not one of the forms of the wire format is dropped without an exception: " + xml);
        assertAll(
            () -> assertTrue(h.room.events.isEmpty(), "nothing changes in the room: " + h.room.events),
            () -> assertTrue(h.sent().isEmpty(), "nothing is sent: " + describe(h.sent())),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.inbound(WEST).getPhase(), "the federation stands"));
    }

    @Test
    @Tag("fmuc-R43")
    public void testIqResultCarryingAnFmucElementIsNotAnswered() {
        // Act
        h.receive("<iq type='result' id='q-1' from='" + WEST + "' to='" + ROOM + "'><fmuc xmlns='" + FMUC_NS + "' from='" + cy + "'/></iq>");
        h.receive("<iq type='error' id='q-2' from='" + WEST + "' to='" + ROOM + "'><fmuc xmlns='" + FMUC_NS + "' from='" + cy + "'/>"
            + "<error type='cancel'><bad-request xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></iq>");

        // Assert
        assertAll(
            () -> assertTrue(h.sent().isEmpty(), "an IQ is not one of the forms of the wire format, and a result or an error is never answered (RFC 6120, 8.2.3): " + describe(h.sent())),
            () -> assertTrue(h.room.events.isEmpty(), "nothing changes in the room: " + h.room.events));
    }

    @Test
    @Tag("fmuc-R43")
    public void testIqRequestCarryingAnFmucElementIsAnsweredWithServiceUnavailable() {
        // Act
        h.receive("<iq type='get' id='q-1' from='" + WEST + "' to='" + ROOM + "'><query xmlns='urn:example:anything'/><fmuc xmlns='" + FMUC_NS + "' from='" + cy + "'/></iq>");

        // Assert
        final List<Packet> sent = h.sent();
        assertEquals(1, sent.size(), "an IQ request is always answered (RFC 6120, 8.2.3), and one with an 'fmuc' element is not a form of FMUC: " + describe(sent));
        assertAll(
            () -> assertTrue(sent.get(0) instanceof IQ && ((IQ) sent.get(0)).getType() == IQ.Type.error, "it is answered with an error"),
            () -> assertEquals(PacketError.Condition.service_unavailable, sent.get(0).getError().getCondition(), "the error is 'service-unavailable', as with FMUC off (R1)"),
            () -> assertEquals("q-1", sent.get(0).getID(), "the answer carries the request's id"),
            () -> assertEquals(WEST, sent.get(0).getTo(), "the answer goes to the sender of the request"));
    }

    // --- R3, R4: who may join, and the refusal --------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R3")
    @Tag("fmuc-R4")
    public void testJoinRequestFromAFederatedNodeThatIsNoLongerPermittedIsRefused() {
        // Arrange: the node is taken off the list without the change being applied yet.
        h.room.permittedNodes.remove(WEST);

        // Act
        h.receive(h.joinRequest(WEST, "Cy", cy));

        // Assert
        final List<Presence> refusals = h.presencesTo(WEST).stream().filter(FMUCTestHarness::isRefusal).collect(Collectors.toList());
        assertAll(
            () -> assertEquals(1, refusals.size(), "a join request from a room that is not on the list of permitted rooms is refused, also from a node that was federated: " + describe(h.sentTo(WEST))),
            () -> assertEquals(ROOM, refusals.get(0).getFrom(), "the refusal comes from the room's bare address"),
            () -> assertEquals(WEST, refusals.get(0).getTo(), "the refusal goes to the joining room's bare address"),
            () -> assertTrue(h.presencesTo(WEST).stream().noneMatch(presence -> presence.getType() == null && !isRefusal(presence)), "no occupant of the room is sent to it: " + describe(h.sentTo(WEST))));
    }

    @Test
    @Tag("fmuc-R2")
    @Tag("fmuc-R4")
    public void testJoinRequestFromTheRoomItselfIsRefusedWithAReason() {
        // Arrange
        final FMUCTestHarness empty = new FMUCTestHarness();
        empty.room.permittedNodes.add(ROOM);

        // Act
        empty.receive(empty.joinRequest(ROOM, "Echo", "echo@west.example/x"));

        // Assert
        assertRefusedWithAReason(empty, ROOM, "a room does not federate with itself");
    }

    @Test
    @Tag("fmuc-R2")
    @Tag("fmuc-R4")
    public void testJoinRequestFromTheRoomsOwnOutboundPeerIsRefusedWithAReason() {
        // Arrange
        final FMUCTestHarness empty = new FMUCTestHarness();
        empty.room.outboundPeer = NORTH;
        empty.room.permittedNodes.add(NORTH);

        // Act
        empty.receive(empty.joinRequest(NORTH, "Ben", "ben@north.example/desk"));

        // Assert
        assertRefusedWithAReason(empty, NORTH, "a room does not accept a join from the node that it is itself configured to join");
    }

    @Test
    @Tag("fmuc-R3")
    @Tag("fmuc-R4")
    public void testJoinRequestFromARoomThatIsNotPermittedIsRefusedWithAReason() {
        // Arrange
        final FMUCTestHarness empty = new FMUCTestHarness();
        final JID pier = new JID("pier@chat.west.example");

        // Act
        empty.receive(empty.joinRequest(pier, "Dee", "dee@west.example/x"));

        // Assert
        assertRefusedWithAReason(empty, pier, "a room accepts a join only from a room on its list of permitted rooms");
    }

    private static void assertRefusedWithAReason(FMUCTestHarness harness, JID joining, String why) {
        final List<Presence> refusals = harness.presencesTo(joining).stream().filter(FMUCTestHarness::isRefusal).collect(Collectors.toList());
        assertEquals(1, refusals.size(), why + ": the request is answered with one refusal: " + describe(harness.sentTo(joining)));
        final String reason = FMUCTestHarness.fmuc(refusals.get(0)).elementText("reject");
        assertAll(
            () -> assertNotNull(reason, why + ": the refusal carries a 'reject' element"),
            () -> assertFalse(reason.isBlank(), why + ": the refusal carries a human-readable reason"),
            () -> assertTrue(harness.room.nicknamesThrough(joining).isEmpty(), why + ": the request's occupant is not admitted"));
    }

    // --- R48: the end notice that answers a room that is not federated ---------------------------------------------------

    @Test
    @Tag("fmuc-R48")
    public void testEndNoticeToAPermittedRoomThatIsNotFederatedIsThatOfAJoinedNode() {
        // Arrange
        final JID pier = new JID("pier@chat.west.example");
        h.room.permittedNodes.add(pier);

        // Act
        h.receive(h.peerMessage(pier, "Dee", "dee@west.example/x", "m-1", "Are we still federated?", UUID.randomUUID().toString()));

        // Assert
        final List<Presence> notices = h.endNoticesTo(pier);
        assertEquals(1, notices.size(), "a stanza from a permitted room that is not federated is answered with an end notice: " + describe(h.sentTo(pier)));
        assertAll(
            () -> assertTrue(hasFmucChild(notices.get(0), "left"), "the room answers as the joined node it would be to that room, whose end notices carry 'left'"),
            () -> assertTrue(hasFmucChild(notices.get(0), "stop"), "every end notice carries 'stop'"),
            () -> assertEquals(ROOM, notices.get(0).getFrom(), "it comes from the room's bare address"));
    }

    @Test
    @Tag("fmuc-R48")
    public void testEndNoticeToTheOutboundPeerWhenNotFederatedIsThatOfAJoiningNode() {
        // Arrange: a room with an outbound peer and nobody in it is not federated with that peer.
        final FMUCTestHarness empty = new FMUCTestHarness();
        empty.room.outboundPeer = NORTH;

        // Act
        empty.receive(empty.peerMessage(NORTH, "Ben", "ben@north.example/desk", "m-1", "Are we still federated?", UUID.randomUUID().toString()));

        // Assert
        final List<Presence> notices = empty.endNoticesTo(NORTH);
        assertEquals(1, notices.size(), "a stanza from the outbound peer while not federated is answered with an end notice: " + describe(empty.sentTo(NORTH)));
        assertAll(
            () -> assertTrue(hasFmucChild(notices.get(0), "stop"), "every end notice carries 'stop'"),
            () -> assertFalse(hasFmucChild(notices.get(0), "left"), "'left' is sent only by a joined node, and towards its outbound peer the room is the joining node"));
    }

    // --- R52: an end notice from an interrupted node ------------------------------------------------------------------

    @Test
    @Tag("fmuc-R52")
    public void testEndNoticeFromAnInterruptedJoiningNodeRemovesItsOccupants() {
        // Arrange
        h.localSays(ada, "m-1", "Hello");
        h.returnUndelivered(h.messagesTo(WEST).get(0), PacketError.Condition.remote_server_not_found);
        assertEquals(FMUCFederation.Phase.INTERRUPTED, h.inbound(WEST).getPhase(), "scenario: the failure must interrupt the federation");
        h.forget();

        // Act
        h.receive(FMUCTestHarness.endNotice(WEST, "<stop/>"));

        // Assert
        assertAll(
            () -> assertEquals(List.of("Cy"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "a joined node removes the occupants it knows through a node that ends the federation, also while it is interrupted"),
            () -> assertTrue(h.inbound(WEST) == null || h.inbound(WEST).getPhase() == FMUCFederation.Phase.NOT_FEDERATED, "the federation is forgotten"),
            () -> assertTrue(h.sentTo(WEST).isEmpty(), "an end notice is not answered (R53): " + describe(h.sentTo(WEST))));
    }

    // --- R20 and R44: a nickname change announced with status 303 alone -------------------------------------------------

    private String renameOfCy(String newNicknameAttribute) {
        return "<presence type='unavailable' from='" + WEST + "/Cy' to='" + ROOM + "/Cy'>" + h.fmucElement(cy)
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant'" + newNicknameAttribute + "/><status code='303'/></x></presence>";
    }

    @Test
    @Tag("fmuc-R20")
    @Tag("fmuc-R44")
    public void testUnavailablePresenceWithStatus303RenamesTheNodesOwnOccupant() {
        // Act
        h.receive(renameOfCy(" nick='Cyrus'"));

        // Assert
        assertAll(
            () -> assertEquals(List.of("Cy -> Cyrus"), h.room.renamed, "an unavailable presence with status 303 and a new nickname, for an occupant known through the sending node, renames it: " + h.room.events),
            () -> assertTrue(h.room.removed.isEmpty(), "it is not a leave"),
            () -> assertEquals(List.of("Cyrus"), h.room.nicknamesThrough(WEST), "the occupant is listed under its new nickname"));
    }

    @Test
    @Tag("fmuc-R20")
    @Tag("fmuc-R22")
    public void testNicknameChangeAcceptedFromANodeIsPassedOnAsTheTwoPresencesOfXep0045() {
        // Act
        h.receive(renameOfCy(" nick='Cyrus'"));

        // Assert
        final List<Presence> toEast = h.presencesTo(EAST);
        assertEquals(2, toEast.size(), "a nickname change accepted from one node is passed on to every other federated node, as two presences: " + describe(toEast));
        assertAll(
            () -> assertEquals(Presence.Type.unavailable, toEast.get(0).getType(), "first the unavailable presence under the old nickname"),
            () -> assertTrue(statusCodes(toEast.get(0)).contains("303"), "it carries status 303"),
            () -> assertEquals("Cyrus", FMUCTestHarness.item(toEast.get(0)).attributeValue("nick"), "it names the new nickname"),
            () -> assertTrue(toEast.get(1).isAvailable(), "then the available presence under the new nickname"),
            () -> assertEquals(cy, FMUCTestHarness.fmucAttribute(toEast.get(1), "from"), "with the author unchanged"),
            () -> assertTrue(h.sentTo(WEST).isEmpty(), "nothing goes back to the node it came from: " + describe(h.sentTo(WEST))));
    }

    @Test
    @Tag("fmuc-R20")
    @Tag("fmuc-R43")
    public void testStatus303WithoutANewNicknameRenamesNobody() {
        // Act
        h.receive(renameOfCy(""));
        h.receive(renameOfCy(" nick='  '"));

        // Assert
        assertAll(
            () -> assertTrue(h.room.renamed.isEmpty(), "a nickname change that names no new nickname renames nobody: " + h.room.events),
            () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "the occupant keeps its nickname"));
    }

    @Test
    @Tag("fmuc-R20")
    @Tag("fmuc-R24")
    public void testStatus303ToANicknameHeldByAnotherOccupantRenamesNobody() {
        // Act
        h.receive(renameOfCy(" nick='Eve'"));

        // Assert
        assertAll(
            () -> assertTrue(h.room.renamed.isEmpty(), "a remote occupant is not renamed to a nickname another occupant holds: " + h.room.events),
            () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "the occupant keeps its nickname"),
            () -> assertEquals(List.of("Eve"), h.room.nicknamesThrough(EAST), "the occupant that holds the nickname keeps it"));
    }

    @Test
    @Tag("fmuc-R20")
    @Tag("fmuc-R38")
    public void testRenameAnnouncedWithANewRoleAppliesBoth() {
        // Act
        h.receive(h.peerPresence(WEST, "Cyrus", cy, "<status>Renamed</status>", "moderator", "none"));

        // Assert
        assertAll(
            () -> assertEquals(List.of("Cy -> Cyrus"), h.room.renamed, "an available presence under a new nickname for a known author is a rename: " + h.room.events),
            () -> assertEquals(Role.moderator, h.room.occupant("Cyrus").getRole(), "a change of role announced with it is shown"));
    }

    // --- R32: the subject a node changes, as the room shows it ----------------------------------------------------------

    @Test
    @Tag("fmuc-R32")
    public void testRemoteSubjectChangeIsShownAsComingFromItsAuthorInThisRoom() {
        // Act
        h.receive(h.peerSubject(WEST, "Cy", cy, "Changed in the west", h.now()));

        // Assert
        assertEquals(1, h.room.appliedSubjects.size(), "the subject change is applied: " + h.room.events);
        final Message applied = h.room.appliedSubjects.get(0).subject();
        assertAll(
            () -> assertEquals(new JID(ROOM.getNode(), ROOM.getDomain(), "Cy"), applied.getFrom(), "the room stores and shows the subject as set by its author's address in this room, not the node's"),
            () -> assertTrue(FMUCTestHarness.fmucs(applied).isEmpty(), "without the 'fmuc' element (R11)"));
    }

    // --- R36 and R46: history accepted from a node, as the room holds it --------------------------------------------------

    @Test
    @Tag("fmuc-R36")
    @Tag("fmuc-R46")
    public void testHistoryAcceptedFromANodeIsHeldAsFromItsAuthorInThisRoomWithItsIdentity() {
        // Arrange
        final String identity = UUID.randomUUID().toString();

        // Act
        h.receive(h.peerHistory(WEST, "Dot", "dot@west.example/desk", "m-1", "Said while you were away", identity, START.minusSeconds(600)));

        // Assert
        assertEquals(1, h.room.given.size(), "history from a federated node that the room does not hold is accepted: " + h.room.events);
        final Message held = h.room.given.get(0).message();
        final List<org.dom4j.Element> stanzaIds = held.getElement().elements(org.dom4j.QName.get("stanza-id", STANZA_ID_NS));
        assertAll(
            () -> assertEquals(new JID(ROOM.getNode(), ROOM.getDomain(), "Dot"), held.getFrom(), "it is held as from its author's address in this room, not the node's"),
            () -> assertEquals(1, stanzaIds.stream().filter(id -> ROOM.toBareJID().equals(id.attributeValue("by"))).count(), "it carries one stanza-id of this room: " + held.toXML()),
            () -> assertEquals(identity, stanzaIds.stream().filter(id -> ROOM.toBareJID().equals(id.attributeValue("by"))).findFirst().map(id -> id.attributeValue("id")).orElse(null),
                "whose id is the message's identity (R28)"));
    }

    @Test
    @Tag("fmuc-R36")
    public void testHistoryInAJoinAnswerIsHandedToTheRoomInOrderOfItsOriginalTime() {
        // Arrange
        final FMUCTestHarness joining = new FMUCTestHarness();
        final Instant older = START.minusSeconds(900);
        final Instant newer = START.minusSeconds(300);

        // Act: the joined node sends its history newest first.
        joining.federateWithNorth(
            joining.peerHistory(NORTH, "Ben", "ben@north.example/desk", "m-2", "Second", UUID.randomUUID().toString(), newer),
            joining.peerHistory(NORTH, "Ben", "ben@north.example/desk", "m-1", "First", UUID.randomUUID().toString(), older));

        // Assert: federateWithNorth forgets what the room was asked during the join, so read the history it holds.
        assertEquals(List.of("First", "Second"), joining.room.history.stream().map(Message::getBody).collect(Collectors.toList()),
            "history is merged into the room in order of its original time, whatever order it arrived in");
    }
}
