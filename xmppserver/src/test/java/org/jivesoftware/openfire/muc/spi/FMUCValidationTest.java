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
import org.jivesoftware.openfire.muc.spi.FMUCFederation.Phase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.xmpp.packet.JID;
import org.xmpp.packet.PacketError;

import java.time.Duration;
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
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.STRANGER;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.endNotice;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.localUser;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.refusal;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.stamp;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests of what {@link FMUCHandler} does with what a peer sends that it should not: the validation rules of the
 * FMUC profile (doc/plans/2026-11-28-fmuc-federated-muc-rework.md, R42 to R49). For each rule there is a test that
 * the bad input is refused, next to one that the good input is accepted, so that a test cannot pass because nothing
 * is accepted at all.
 *
 * The room under test is 'harbour', with the local occupant Ada. 'quay' (WEST) has joined it and contributed Cy;
 * 'mill' (EAST) has joined it and contributed Eve. WEST is the peer that misbehaves.
 *
 * Each test is tagged with the rule that it proves and with any rule of a later step that it cannot pass without.
 *
 * @author Matthew Vivian
 */
public class FMUCValidationTest
{
    private static final String EVE = "eve@east.example/phone";

    /**
     * A user of another server, not federated with this room, who joins the room directly.
     */
    private static final JID DAN = new JID("dan@elsewhere.example/laptop");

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

    private List<String> bodiesGivenToRoom() {
        return h.room.given.stream().map(given -> given.message().getBody()).collect(Collectors.toList());
    }

    private void assertNothingHappened(String why) {
        assertAll(
            () -> assertTrue(h.room.events.isEmpty(), why + ": nothing may change in the room: " + h.room.events),
            () -> assertTrue(h.sent().isEmpty(), why + ": nothing may be sent: " + describe(h.sent())),
            () -> assertTrue(h.room.entry(ada).sentDirectly.isEmpty(), why + ": the local occupant may be sent nothing"));
    }

    // --- R42: only from a federated node ----------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R42")
    public void testStanzaFromAFederatedJoiningNodeIsProcessed() {
        h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "From a federated node", UUID.randomUUID().toString()));

        assertEquals(List.of("From a federated node"), bodiesGivenToRoom(), "a message with an 'fmuc' element from a node that is federated as a joining node is processed");
    }

    @Test
    @Tag("fmuc-R42")
    public void testStanzasFromARoomThatIsNotFederatedAreNotProcessed() {
        h.receive(h.peerMessage(STRANGER, "Mal", "mal@elsewhere.example/x", "m-1", "Let me in", UUID.randomUUID().toString()));
        h.receive(h.peerPresence(STRANGER, "Mal", "mal@elsewhere.example/x", ""));
        h.receive(h.peerSubject(STRANGER, "Mal", "mal@elsewhere.example/x", "Mine", h.now()));
        h.receive(h.peerLeave(STRANGER, "Cy", cy));
        h.receive(h.peerHistory(STRANGER, "Mal", "mal@elsewhere.example/x", "m-0", "Old words", UUID.randomUUID().toString(), START.minusSeconds(60)));

        assertNothingHappened("a presence or message with an 'fmuc' element from a room that is neither federated nor permitted is not processed");
    }

    @Test
    @Tag("fmuc-R42")
    public void testStanzaFromAnotherRoomOfAFederatedNodesServiceIsNotProcessed() {
        final JID sibling = new JID("another-room@" + WEST.getDomain());

        // A message under the name of the federated node's occupant, and the announcement of a new occupant: R44 would
        // refuse the first even without R42, but nothing but R42 refuses the second.
        h.receive(h.peerMessage(sibling, "Cy", cy, "m-1", "From the room next door", UUID.randomUUID().toString()));
        h.receive(h.peerPresence(sibling, "Dee", "dee@west.example/tablet", ""));

        assertAll(
            () -> assertNothingHappened("a federation is with one room: another room of the same service is not federated"),
            () -> assertNull(h.room.occupant("Dee"), "an occupant announced by a room that is not federated is not admitted"));
    }

    @Test
    @Tag("fmuc-R42")
    public void testStanzaFromTheOutboundPeerIsNotProcessedAfterItRefused() {
        h.room.outboundPeer = NORTH;
        h.handler.applyConfigurationChanges();
        h.receive(refusal(NORTH, "No."));
        h.forget();

        h.receive(h.peerPresence(NORTH, "Ben", "ben@north.example/desk", ""));
        h.receive(h.peerMessage(NORTH, "Ben", "ben@north.example/desk", "m-1", "After refusing you", UUID.randomUUID().toString()));
        h.receive(h.peerHistory(NORTH, "Ben", "ben@north.example/desk", "m-0", "Earlier words", UUID.randomUUID().toString(), START.minusSeconds(60)));
        h.receive(h.peerSubject(NORTH, "Ben", "ben@north.example/desk", "A subject after refusing you", h.now()));
        h.receive(h.joinSubject(NORTH, "A subject that would complete a join", START.minusSeconds(60)));

        assertAll(
            () -> assertTrue(h.room.events.isEmpty(), "what the outbound peer sends is processed only while joining or federated: after a refusal nobody is admitted and nothing is delivered, merged or applied as the subject: " + h.room.events),
            () -> assertEquals(Phase.WAITING, h.handler.getOutboundFederation().getPhase(), "nothing the refusing peer sends, not even a subject from its bare address, completes a join: the room stays Waiting"),
            () -> assertTrue(h.room.nicknamesThrough(NORTH).isEmpty(), "no occupant of the refusing peer is listed"));
    }

    @Test
    @Tag("fmuc-R42")
    @Tag("fmuc-needs-R56")
    public void testStanzasFromAJoiningNodeWhoseFederationIsInterruptedAreNotProcessed() {
        // Arrange: a message to WEST comes back undelivered, which interrupts the federation with it.
        h.localSays(ada, "m-0", "Hello");
        h.returnUndelivered(h.messagesTo(WEST).get(0), PacketError.Condition.remote_server_not_found);
        assertEquals(Phase.INTERRUPTED, h.inbound(WEST).getPhase(), "scenario: the failure must interrupt the federation");
        h.forget();

        // Act: WEST, not knowing, goes on sending.
        h.receive(h.peerPresence(WEST, "Dee", "dee@west.example/tablet", ""));
        h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Can you hear me?", UUID.randomUUID().toString()));
        h.receive(h.peerPresence(WEST, "Cy", cy, "<show>away</show>"));
        h.receive(h.peerSubject(WEST, "Cy", cy, "A subject while interrupted", h.now()));
        h.receive(h.peerLeave(WEST, "Cy", cy));

        // Assert
        assertAll(
            () -> assertTrue(h.room.events.isEmpty(), "a presence or message from a joining node whose federation is not in the Federated state is not processed: nobody is admitted, updated or removed, nothing is delivered and the subject is not changed: " + h.room.events),
            () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "the node's occupant stays listed, unchanged, and no new occupant is listed"),
            () -> assertEquals(Phase.INTERRUPTED, h.inbound(WEST).getPhase(), "the federation stays Interrupted until the node joins again"));
    }

    // --- R43: well-formed or dropped --------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
        "<message type='groupchat' from='quay@chat.west.example/Cy' to='harbour@talk.test.xmpp.domain' id='x1'><body>two fmuc elements</body><fmuc xmlns='http://isode.com/protocol/fmuc' from='cy@west.example/phone'/><fmuc xmlns='http://isode.com/protocol/fmuc' from='cy@west.example/phone'/></message>",
        "<message type='groupchat' from='quay@chat.west.example/Cy' to='harbour@talk.test.xmpp.domain' id='x2'><body>no author</body><fmuc xmlns='http://isode.com/protocol/fmuc'/></message>",
        "<message type='groupchat' from='quay@chat.west.example/Cy' to='harbour@talk.test.xmpp.domain' id='x3'><body>author is not an address</body><fmuc xmlns='http://isode.com/protocol/fmuc' from='cy@@west.example'/></message>",
        "<message type='groupchat' from='quay@chat.west.example/Cy' to='harbour@talk.test.xmpp.domain' id='x4'><body>empty author</body><fmuc xmlns='http://isode.com/protocol/fmuc' from=''/></message>",
        "<presence from='quay@chat.west.example/Dee' to='harbour@talk.test.xmpp.domain/Dee'><fmuc xmlns='http://isode.com/protocol/fmuc'/><x xmlns='http://jabber.org/protocol/muc#user'><item affiliation='none' role='participant'/></x></presence>",
        "<presence from='quay@chat.west.example/Dee' to='harbour@talk.test.xmpp.domain/Dee'><fmuc xmlns='http://isode.com/protocol/fmuc' from='dee@west.example/x'/><fmuc xmlns='http://isode.com/protocol/fmuc' from='dee@west.example/x'/></presence>",
        "<presence from='quay@chat.west.example/Dee' to='harbour@talk.test.xmpp.domain/Dee'><fmuc xmlns='http://isode.com/protocol/fmuc' from='not an address@'/></presence>",
        "<presence type='unavailable' from='quay@chat.west.example/Cy' to='harbour@talk.test.xmpp.domain/Cy'><fmuc xmlns='http://isode.com/protocol/fmuc'/></presence>",
        "<presence from='quay@chat.west.example' to='harbour@talk.test.xmpp.domain'><fmuc xmlns='http://isode.com/protocol/fmuc' from='cy@west.example/phone'/></presence>",
        "<message type='groupchat' from='quay@chat.west.example/Cy' to='harbour@talk.test.xmpp.domain'><subject>no author</subject><fmuc xmlns='http://isode.com/protocol/fmuc'/></message>"
    })
    @Tag("fmuc-R43")
    public void testMalformedStanzaFromAFederatedNodeIsDroppedWithoutAnException(String xml) {
        h.forget();

        final List<String> logged = assertDoesNotThrow(() -> FMUCTestHarness.errorsAndExceptionsLoggedDuring(() -> h.receive(xml)),
            "a stanza that is not one of the forms of the wire format is dropped without an exception: " + xml);

        assertAll(
            () -> assertTrue(logged.isEmpty(), "a malformed stanza is dropped without an exception and without an ERROR line in the log, also none that was caught and logged: " + logged),
            () -> assertNothingHappened("a malformed stanza is dropped"),
            () -> assertEquals(Phase.FEDERATED, h.inbound(WEST).getPhase(), "a malformed stanza does not end the federation"),
            () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "the node's occupant stays"));
    }

    @Test
    @Tag("fmuc-R43")
    public void testMessageThatNamesAnUnknownAuthorIsDroppedWithoutAnException() {
        h.forget();

        final String ghostsMessage = h.peerMessage(WEST, "Ghost", "ghost@west.example/x", "m-1", "From nobody you know", UUID.randomUUID().toString());
        final List<String> logged = assertDoesNotThrow(() -> FMUCTestHarness.errorsAndExceptionsLoggedDuring(() -> h.receive(ghostsMessage)),
            "a message that names an author who is not in the room must not raise an exception");

        assertAll(
            () -> assertTrue(logged.isEmpty(), "a message that names an unknown author is dropped without an ERROR line in the log, and no exception is raised and caught on the way: " + logged),
            () -> assertNothingHappened("a message that names an unknown author is dropped"));
    }

    /**
     * An 'fmuc from' that is not a valid address. A refusal, an end notice and the subject of a join need no 'fmuc from'
     * ("Wire format"), but one that is present and is not a valid address makes the stanza malformed (R43).
     */
    private static final String INVALID_FMUC_FROM = "not a valid address@";

    @Test
    @Tag("fmuc-R43")
    @Tag("fmuc-needs-R13")
    public void testRefusalWithAnInvalidFmucFromIsDroppedAsMalformed() {
        // Arrange: the room asks NORTH to join it.
        h.room.outboundPeer = NORTH;
        h.handler.applyConfigurationChanges();
        assertEquals(Phase.JOINING, h.handler.getOutboundFederation().getPhase(), "scenario: the room must be joining NORTH");
        h.forget();

        // Act
        h.receive("<presence from='" + NORTH + "' to='" + ROOM + "'><fmuc xmlns='" + FMUC_NS + "' from='" + INVALID_FMUC_FROM + "'><reject>No.</reject></fmuc></presence>");
        final Phase afterTheMalformedRefusal = h.handler.getOutboundFederation().getPhase();
        h.receive(refusal(NORTH, "No."));

        // Assert
        assertAll(
            () -> assertEquals(Phase.JOINING, afterTheMalformedRefusal, "a refusal whose 'fmuc from' is not a valid address is malformed and dropped: the join is still in progress"),
            () -> assertEquals(Phase.WAITING, h.handler.getOutboundFederation().getPhase(), "control: the same refusal without the invalid address ends the join attempt"));
    }

    @Test
    @Tag("fmuc-R43")
    @Tag("fmuc-needs-R52")
    public void testEndNoticeWithAnInvalidFmucFromIsDroppedAsMalformed() {
        // Arrange
        h.forget();

        // Act
        h.receive("<presence from='" + WEST + "' to='" + ROOM + "'><fmuc xmlns='" + FMUC_NS + "' from='" + INVALID_FMUC_FROM + "'><left/><stop/></fmuc></presence>");
        final Phase afterTheMalformedNotice = h.inbound(WEST).getPhase();
        final List<String> listedAfterTheMalformedNotice = h.room.nicknamesThrough(WEST);
        h.receive(endNotice(WEST, "<left/><stop/>"));

        // Assert
        assertAll(
            () -> assertEquals(Phase.FEDERATED, afterTheMalformedNotice, "an end notice whose 'fmuc from' is not a valid address is malformed and dropped: the federation stands"),
            () -> assertEquals(List.of("Cy"), listedAfterTheMalformedNotice, "the node's occupant stays listed"),
            () -> assertTrue(h.room.nicknamesThrough(WEST).isEmpty(), "control: the same end notice without the invalid address ends the federation and removes the node's occupants"));
    }

    @Test
    @Tag("fmuc-R43")
    @Tag("fmuc-needs-R10")
    public void testSubjectOfAJoinWithAnInvalidFmucFromIsDroppedAsMalformed() {
        // Arrange: the room asks NORTH to join it, and NORTH sends an occupant of its answer.
        h.room.outboundPeer = NORTH;
        h.handler.applyConfigurationChanges();
        h.receive(h.peerPresence(NORTH, "Ben", "ben@north.example/desk", ""));
        h.forget();

        // Act
        h.receive("<message type='groupchat' from='" + NORTH + "' to='" + ROOM + "'><subject>Malformed</subject>"
            + "<delay xmlns='urn:xmpp:delay' from='" + NORTH + "' stamp='" + stamp(START.minusSeconds(60)) + "'/>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + INVALID_FMUC_FROM + "' sync_stamp='" + stamp(START.minusSeconds(60)) + "'/></message>");
        final Phase afterTheMalformedSubject = h.handler.getOutboundFederation().getPhase();
        final List<String> eventsAfterTheMalformedSubject = List.copyOf(h.room.events);
        h.receive(h.joinSubject(NORTH, "Well formed", START.minusSeconds(60)));

        // Assert
        assertAll(
            () -> assertEquals(Phase.JOINING, afterTheMalformedSubject, "the subject of a join whose 'fmuc from' is not a valid address is malformed and dropped: it does not complete the join"),
            () -> assertTrue(eventsAfterTheMalformedSubject.isEmpty(), "nothing of the answer is applied, and its subject is not stored: " + eventsAfterTheMalformedSubject),
            () -> assertEquals(Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "control: the same subject without the invalid address completes the join"));
    }

    @Test
    @Tag("fmuc-R43")
    public void testWellFormedStanzaIsStillProcessedAfterMalformedOnes() {
        h.receive("<message type='groupchat' from='" + WEST + "/Cy' to='" + ROOM + "' id='x1'><body>no author</body><fmuc xmlns='" + FMUC_NS + "'/></message>");
        h.receive("<presence from='" + WEST + "/Dee' to='" + ROOM + "/Dee'><fmuc xmlns='" + FMUC_NS + "' from='@'/></presence>");

        h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Well-formed", UUID.randomUUID().toString()));

        assertEquals(List.of("Well-formed"), bodiesGivenToRoom(), "dropping malformed stanzas does not stop the node's well-formed stanzas from being processed");
    }

    // --- R44: a node speaks only for its own occupants ---------------------------------------------------------------

    @Test
    @Tag("fmuc-R44")
    public void testMessageUnderTheNameOfALocalUserIsNotDelivered() {
        h.forget();

        h.receive(h.peerMessage(WEST, "Ada", localUser("Ada").toString(), "m-1", "Words that Ada never said", UUID.randomUUID().toString()));

        assertNothingHappened("a federated room cannot post a message under the name of a local user");
    }

    @Test
    @Tag("fmuc-R44")
    public void testMessageUnderTheNameOfAnOccupantOfAnotherNodeIsNotDelivered() {
        h.forget();

        h.receive(h.peerMessage(WEST, "Eve", EVE, "m-1", "Words that Eve never said", UUID.randomUUID().toString()));

        assertNothingHappened("a live message is accepted only if its author is an occupant the room knows through the sending node");
    }

    @Test
    @Tag("fmuc-R44")
    public void testMessageIsDeliveredAsItsAuthorsWhateverNicknameItIsSentFrom() {
        h.forget();

        h.receive(h.peerMessage(WEST, "Ada", cy, "m-1", "Sent from Ada's nickname by Cy's node", UUID.randomUUID().toString()));

        assertAll(
            () -> assertEquals(1, h.room.given.size(), "a message whose author is an occupant known through the sending node is accepted, and delivered once: " + h.room.events),
            () -> assertTrue(h.room.given.stream().allMatch(given -> given.author() == h.room.occupant("Cy")), "a message whose author is the node's own occupant is never delivered as coming from another occupant, whatever nickname it was sent from"),
            () -> assertTrue(h.room.given.stream().noneMatch(given -> given.author() == ada), "it is not delivered as Ada's"));
    }

    @Test
    @Tag("fmuc-R44")
    public void testPresenceUpdateForAnOccupantOfAnotherNodeIsRefused() {
        h.forget();

        h.receive(h.peerPresence(WEST, "Eve", EVE, "<status>Not what Eve said</status>", "moderator", "owner"));

        assertAll(
            () -> assertTrue(h.room.updated.isEmpty(), "a presence update is accepted only for an occupant the room knows through the sending node: " + h.room.events),
            () -> assertEquals(Role.participant, h.room.occupant("Eve").getRole(), "the occupant keeps the role its own node announced"),
            () -> assertEquals(Affiliation.none, h.room.occupant("Eve").getAffiliation(), "the occupant keeps the affiliation its own node announced"),
            () -> assertEquals(EAST, h.room.occupant("Eve").getFmucNode(), "the occupant is still known through its own node"));
    }

    @Test
    @Tag("fmuc-R44")
    public void testLeaveForAnOccupantOfAnotherNodeOrALocalUserIsRefused() {
        h.forget();

        h.receive(h.peerLeave(WEST, "Eve", EVE));
        h.receive(h.peerLeave(WEST, "Ada", localUser("Ada").toString()));

        assertAll(
            () -> assertTrue(h.room.removed.isEmpty() && h.room.removedForConflict.isEmpty(), "a leave is accepted only for an occupant the room knows through the sending node: " + h.room.events),
            () -> assertEquals(3, h.room.getOccupants().size(), "all three occupants are still in the room"));
    }

    @Test
    @Tag("fmuc-R44")
    public void testNicknameChangeForAnOccupantOfAnotherNodeIsRefused() {
        h.forget();

        h.receive("<presence type='unavailable' from='" + WEST + "/Eve' to='" + ROOM + "/Eve'>" + h.fmucElement(EVE)
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant' nick='Evil'/><status code='303'/></x></presence>");

        assertAll(
            () -> assertTrue(h.room.renamed.isEmpty() && h.room.removed.isEmpty(), "a nickname change is accepted only for an occupant the room knows through the sending node: " + h.room.events),
            () -> assertSame(h.room.occupant("Eve"), h.room.getOccupants().stream().filter(occupant -> EAST.equals(occupant.getFmucNode())).findFirst().orElse(null), "the occupant keeps its nickname"));
    }

    @Test
    @Tag("fmuc-R44")
    public void testSubjectChangeByAnAuthorTheNodeDoesNotSpeakForIsRefused() {
        h.forget();

        h.receive(h.peerSubject(WEST, "Eve", EVE, "Set in Eve's name", h.now()));
        h.receive(h.peerSubject(WEST, "Ada", localUser("Ada").toString(), "Set in Ada's name", h.now()));
        h.receive(h.peerSubject(WEST, "Ghost", "ghost@west.example/x", "Set by nobody", h.now()));

        assertNothingHappened("a subject change is accepted only if its author is an occupant the room knows through the sending node");
    }

    @Test
    @Tag("fmuc-R44")
    public void testNodeMaySpeakForItsOwnOccupant() {
        h.forget();

        h.receive(h.peerPresence(WEST, "Cy", cy, "<show>away</show>"));
        h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Cy's own words", UUID.randomUUID().toString()));
        h.receive(h.peerSubject(WEST, "Cy", cy, "Cy's subject", h.now()));

        assertEquals(List.of("update Cy", "deliver Cy's own words", "subject Cy's subject"), h.room.events, "a node's presence update, message and subject change for its own occupant are accepted");
    }

    // --- R45: a new occupant must be new ------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R45")
    public void testAnnouncedOccupantWhoseFullAddressIsAlreadyInTheRoomLocallyIsDroppedWithNothingReturned() {
        // Arrange: a user of another server who joined the room directly, so that the address is not on a domain this
        // server hosts and only R45 can drop an announcement of it (R44 drops those that are).
        final MUCOccupant dan = h.localJoinsFromAnotherServer("Dan", DAN);
        h.forget();

        // Act
        h.receive(h.peerPresence(WEST, "Dan", DAN.toString(), "<status>Claimed by another node</status>", "moderator", "owner"));
        h.receive(h.peerPresence(WEST, "Imposter", DAN.toString(), ""));

        // Assert
        assertAll(
            () -> assertNothingHappened("an announced occupant whose full address is already in the room locally is dropped, with nothing returned"),
            () -> assertSame(dan, h.room.occupant("Dan"), "the local user is still the room's occupant of that nickname"),
            () -> assertEquals(Role.participant, dan.getRole(), "the local user's role is unchanged"),
            () -> assertTrue(h.room.nicknamesThrough(WEST).contains("Cy") && !h.room.nicknamesThrough(WEST).contains("Imposter"), "the node does not gain an occupant with that address: " + h.room.nicknamesThrough(WEST)),
            () -> assertTrue(h.room.entry(dan).sentDirectly.isEmpty(), "the local user is sent nothing"));
    }

    @Test
    @Tag("fmuc-R45")
    public void testAnnouncedOccupantWhoseFullAddressIsInTheRoomThroughAnotherNodeIsDroppedWithNothingReturned() {
        h.forget();

        h.receive(h.peerPresence(WEST, "Eve", EVE, ""));
        h.receive(h.peerPresence(WEST, "Eve2", EVE, ""));

        assertAll(
            () -> assertNothingHappened("an announced occupant whose full address is already in the room through another node is dropped, with nothing returned"),
            () -> assertEquals(EAST, h.room.occupant("Eve").getFmucNode(), "the occupant is still known through its own node"));
    }

    @Test
    @Tag("fmuc-R45")
    public void testAnnouncedOccupantWhoIsNewIsAdmitted() {
        h.forget();

        h.receive(h.peerPresence(WEST, "Dee", "dee@west.example/tablet", ""));

        assertEquals(List.of("admit Dee"), h.room.events, "an announced occupant whose full address is not in the room is admitted");
    }

    // --- R46: history and repeats ---------------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R46")
    public void testDelayedMessageOfAnAuthorWhoHasLeftIsAccepted() {
        h.forget();

        h.receive(h.peerHistory(WEST, "Gone", "gone@west.example/x", "m-1", "Said before leaving", UUID.randomUUID().toString(), h.now().minusSeconds(300)));

        assertEquals(List.of("Said before leaving"), bodiesGivenToRoom(), "a message with a delay is accepted from a federated node also when its author is not an occupant: the author may have left");
    }

    @Test
    @Tag("fmuc-R46")
    public void testDelayedMessageOfAnOccupantOfTheSendingNodeIsAccepted() {
        h.forget();

        h.receive(h.peerHistory(WEST, "Cy", cy, "m-1", "Said by Cy during the outage", UUID.randomUUID().toString(), h.now().minusSeconds(300)));

        assertEquals(List.of("Said by Cy during the outage"), bodiesGivenToRoom(), "a delayed message whose author is an occupant known through the sending node is accepted");
    }

    @Test
    @Tag("fmuc-R46")
    public void testDelayedMessageThatTheRoomAlreadyHoldsIsDropped() {
        final String originId = UUID.randomUUID().toString();
        h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Said once", originId));
        h.forget();

        h.receive(h.peerHistory(WEST, "Cy", cy, "m-1", "Said once", originId, h.now().minusSeconds(5)));

        assertNothingHappened("a delayed message that the room already holds is dropped");
    }

    @Test
    @Tag("fmuc-R46")
    public void testDelayedMessageAttributedToTheAddressOfALocalOccupantIsRefused() {
        // Arrange: a user of another server who joined the room directly, so that the address is not on a domain this
        // server hosts and only the clause about local occupants can refuse the message.
        h.localJoinsFromAnotherServer("Dan", DAN);
        h.forget();

        // Act
        h.receive(h.peerHistory(WEST, "SomeNickname", DAN.toString(), "m-1", "Words that Dan never said", UUID.randomUUID().toString(), h.now().minusSeconds(300)));

        // Assert
        assertNothingHappened("a new delayed message whose author address belongs to an occupant the room knows locally is refused");
    }

    @Test
    @Tag("fmuc-R46")
    public void testDelayedMessageUnderTheNicknameOfALocalOccupantIsRefused() {
        h.forget();

        h.receive(h.peerHistory(WEST, "Ada", "someone@west.example/x", "m-1", "Words under Ada's nickname", UUID.randomUUID().toString(), h.now().minusSeconds(300)));

        assertNothingHappened("a new delayed message whose nickname belongs to an occupant the room knows locally is refused");
    }

    @Test
    @Tag("fmuc-R46")
    public void testDelayedMessageAttributedToAnOccupantOfAnotherNodeIsRefused() {
        h.forget();

        h.receive(h.peerHistory(WEST, "SomeNickname", EVE, "m-1", "Words that Eve never said", UUID.randomUUID().toString(), h.now().minusSeconds(300)));
        h.receive(h.peerHistory(WEST, "Eve", "someone@west.example/x", "m-2", "Words under Eve's nickname", UUID.randomUUID().toString(), h.now().minusSeconds(300)));

        assertNothingHappened("a new delayed message whose author address or nickname belongs to an occupant the room knows through another node is refused");
    }

    @Test
    @Tag("fmuc-R46")
    public void testDelayedMessageAttributedToAUserOfThisServerIsRefused() {
        h.forget();

        h.receive(h.peerHistory(WEST, "Zoe", "zoe@" + Fixtures.XMPP_DOMAIN + "/desk", "m-1", "Words attributed to a user of this server", UUID.randomUUID().toString(), h.now().minusSeconds(300)));

        assertNothingHappened("a new delayed message whose author address is on a domain that this server hosts is refused: history that names a user present here, a member's reserved nickname or a user of this server is refused");
    }

    @Test
    @Tag("fmuc-R46")
    public void testDelayedMessageFromARoomThatIsNotFederatedIsRefused() {
        h.room.permittedNodes.add(NORTH);
        h.forget();

        h.receive(h.peerHistory(STRANGER, "Gone", "gone@elsewhere.example/x", "m-1", "History from a stranger", UUID.randomUUID().toString(), h.now().minusSeconds(300)));

        assertAll(
            () -> assertTrue(h.room.events.isEmpty(), "a delayed message is accepted from a federated node only: " + h.room.events),
            () -> assertTrue(h.sentTo(STRANGER).isEmpty(), "a room that is not permitted is sent nothing"));
    }

    // --- R47: roles and affiliations in a presence -------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"", "<x xmlns='http://jabber.org/protocol/muc#user'><item/></x>", "<x xmlns='http://jabber.org/protocol/muc#user'><item role='superuser' affiliation='emperor'/></x>", "<x xmlns='http://jabber.org/protocol/muc#user'><item role='none' affiliation='none'/></x>"})
    @Tag("fmuc-R47")
    public void testOccupantAnnouncedWithoutAUsableRoleOrAffiliationIsAdmittedAsAParticipantWithoutAffiliation(String extension) {
        h.forget();

        h.receive("<presence from='" + WEST + "/Dee' to='" + ROOM + "/Dee'>" + h.fmucElement("dee@west.example/tablet") + extension + "</presence>");

        assertEquals(1, h.room.admitted.size(), "an occupant announced with a missing or unknown role or affiliation is still admitted: " + h.room.events);
        assertAll(
            () -> assertEquals(Role.participant, h.room.admitted.get(0).role, "a missing or unknown role, and role 'none' on an available presence, is read as participant"),
            () -> assertEquals(Affiliation.none, h.room.admitted.get(0).affiliation, "a missing or unknown affiliation is read as none"));
    }

    @Test
    @Tag("fmuc-R47")
    public void testUnknownRoleGivesNoStandingForTheSubject() {
        h.room.occupantsCanChangeSubject = false;
        h.receive("<presence from='" + WEST + "/Dee' to='" + ROOM + "/Dee'>" + h.fmucElement("dee@west.example/tablet")
            + "<x xmlns='" + MUC_USER_NS + "'><item role='administrator' affiliation='superowner'/></x></presence>");
        h.forget();

        h.receive(h.peerSubject(WEST, "Dee", "dee@west.example/tablet", "Mine now", h.now()));

        assertTrue(h.room.appliedSubjects.isEmpty(), "an unknown role is read as participant and gives no more standing than that: " + h.room.events);
    }

    // --- R49: timestamps ----------------------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R49")
    public void testLiveSubjectChangeDatedMoreThanAMinuteAheadIsRefused() {
        h.forget();

        h.receive(h.peerSubject(WEST, "Cy", cy, "Dated in the future", h.now().plusSeconds(61)));
        h.receive(h.peerSubject(WEST, "Cy", cy, "Dated far in the future", h.now().plus(Duration.ofDays(3650))));

        assertNothingHappened("a live subject change whose time is more than one minute ahead of the local clock is refused, so that a peer cannot fix the subject by dating it in the future");
    }

    @Test
    @Tag("fmuc-R49")
    public void testLiveSubjectChangeDatedLessThanAMinuteAheadIsAccepted() {
        h.forget();
        final Instant ahead = h.now().plusSeconds(59);

        h.receive(h.peerSubject(WEST, "Cy", cy, "From a clock that runs a little fast", ahead));

        assertEquals(1, h.room.appliedSubjects.size(), "a live subject change whose time is within one minute of the local clock is accepted: " + h.room.events);
        assertEquals(ahead, h.room.appliedSubjects.get(0).stamp(), "it keeps the time its node stated");
    }

    @Test
    @Tag("fmuc-R49")
    public void testTimestampThatCannotBeParsedIsTreatedAsAbsent() {
        h.forget();

        h.receive("<message type='groupchat' from='" + WEST + "/Cy' to='" + ROOM + "'><subject>With a broken timestamp</subject><fmuc xmlns='" + FMUC_NS + "' from='" + cy + "' sync_stamp='the day after tomorrow'/></message>");
        h.receive("<message type='groupchat' from='" + WEST + "/Cy' to='" + ROOM + "' id='m-1'><body>With a broken timestamp</body><fmuc xmlns='" + FMUC_NS + "' from='" + cy + "' sync_stamp='99:99'/></message>");

        assertAll(
            () -> assertEquals(1, h.room.appliedSubjects.size(), "a subject change whose 'sync_stamp' cannot be parsed is not dropped: " + h.room.events),
            () -> assertEquals(h.now(), h.room.appliedSubjects.get(0).stamp(), "its timestamp is treated as absent, so it is given the time of receipt"),
            () -> assertEquals(List.of("With a broken timestamp"), bodiesGivenToRoom(), "a message whose 'sync_stamp' cannot be parsed is delivered"));
    }

    @Test
    @Tag("fmuc-R49")
    public void testTimestampOnAPresenceOrMessageIsComparedWithNothing() {
        h.forget();
        final String longAgo = stamp(Instant.parse("1999-12-31T23:59:59Z"));
        final String farAhead = stamp(Instant.parse("2099-01-01T00:00:00Z"));

        h.receive("<presence from='" + WEST + "/Dee' to='" + ROOM + "/Dee'><fmuc xmlns='" + FMUC_NS + "' from='dee@west.example/tablet' sync_stamp='" + farAhead + "'/>" + FMUCTestHarness.item("participant", "none", null) + "</presence>");
        h.receive("<message type='groupchat' from='" + WEST + "/Cy' to='" + ROOM + "' id='m-1'><body>dated long ago</body><fmuc xmlns='" + FMUC_NS + "' from='" + cy + "' sync_stamp='" + longAgo + "'/></message>");
        h.receive("<message type='groupchat' from='" + WEST + "/Cy' to='" + ROOM + "' id='m-2'><body>dated far ahead</body><fmuc xmlns='" + FMUC_NS + "' from='" + cy + "' sync_stamp='" + farAhead + "'/></message>");

        assertEquals(List.of("admit Dee", "deliver dated long ago", "deliver dated far ahead"), h.room.events, "on a presence or message the timestamp is compared with nothing here: whatever it says, the stanza is processed");
    }
}
