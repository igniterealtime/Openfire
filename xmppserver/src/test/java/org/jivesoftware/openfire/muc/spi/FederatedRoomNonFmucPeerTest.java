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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.fmucs;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.parse;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.refusal;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that a joining room recognises an outbound peer on a server that does not implement FMUC, which takes the
 * join request for an ordinary join (R14): the room leaves that room, logs a warning, shows why, and does not ask to
 * join again until its federation settings change. An Openfire peer, which answers in FMUC or not at all, is not
 * taken for one.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomNonFmucPeerTest
{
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
        h.room.outboundPeer = NORTH;
    }

    /**
     * The self-presence with which a group chat service without FMUC admits the joining room's occupant address as an
     * ordinary user (XEP-0045 section 7.2.3).
     */
    private static String ordinarySelfPresence() {
        return "<presence from='" + NORTH + "/Ada' to='" + ROOM + "/Ada'><x xmlns='http://jabber.org/protocol/muc#user'>"
            + "<item affiliation='none' role='participant'/><status code='110'/></x></presence>";
    }

    private FMUCFederation.Phase outboundPhase() {
        return h.handler.getOutboundFederation().getPhase();
    }

    @Test
    public void ordinaryMucAnswerWhileJoiningLeavesThatRoomAndStopsJoining() {
        // Arrange: a peer on a domain of its own, as the warning is limited for each domain (R72).
        final JID peer = new JID("orchard", "rooms." + UUID.randomUUID() + ".example", null);
        h.room.outboundPeer = peer;
        h.localJoins("Ada");
        assertEquals(1, h.joinRequestsTo(peer).size(), "scenario: one join request must be sent");
        h.forget();

        // Act
        final AtomicBoolean claimed = new AtomicBoolean();
        final List<String> warnings = FMUCTestHarness.warningsLoggedDuring(() -> claimed.set(h.handler.processStanzaWithoutFmuc(parse(
            ordinarySelfPresence().replace(NORTH.toString(), peer.toString())))));

        // Assert
        final List<Presence> sent = h.presencesTo(peer);
        assertEquals(1, sent.size(), "the room leaves the room that took its request for an ordinary join, once: " + describe(h.sent()));
        assertAll(
            () -> assertTrue(claimed.get(), "the stanza is claimed, so that the room does not take it as a stranger's"),
            () -> assertEquals(Presence.Type.unavailable, sent.get(0).getType(), "it leaves with an unavailable presence"),
            () -> assertEquals(new JID(ROOM + "/Ada"), sent.get(0).getFrom(), "from the occupant address that asked to join"),
            () -> assertEquals(new JID(peer + "/Ada"), sent.get(0).getTo(), "to the address that the join request was sent to"),
            () -> assertTrue(fmucs(sent.get(0)).isEmpty(), "as an ordinary user leaves"),
            () -> assertEquals(1, warnings.size(), "one warning is logged: " + warnings),
            () -> assertEquals(FMUCFederation.Phase.NOT_FEDERATED, outboundPhase(), "the room is not federated"),
            () -> assertEquals(FMUCCause.PEER_WITHOUT_FMUC, h.handler.getOutboundFederation().getLastCause(), "the Federation page shows why"));
    }

    @Test
    public void ordinaryMucAnswerToARejoinRemovesTheOccupantsKeptFromTheFederation() {
        // Arrange: federated with NORTH, which listed Ben; the link fails, and the room asks to join again while Ben is
        // kept listed until the link deadline.
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", "ben@north.example/desk", ""));
        h.localSays(ada, "m1", "Hello");
        h.returnUndelivered(h.messagesTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
        h.forget();
        h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().linkTimeout());
        assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: the room must ask to join again within the link timeout: " + describe(h.sent()));
        assertTrue(h.room.removed.isEmpty(), "scenario: Ben is kept listed while the room asks to join again");

        // Act: the server of NORTH no longer implements FMUC.
        h.handler.processStanzaWithoutFmuc(parse(ordinarySelfPresence()));

        // Assert
        assertEquals(List.of("Ben"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()),
            "the occupants kept listed from the federation must be removed, as no link deadline will remove them");
    }

    @Test
    public void ordinaryLeaveThatTheSenderRefusedIsSentLater() {
        // Arrange: the sender refuses every stanza when the room finds that the peer took its request for an ordinary join.
        final AtomicInteger bound = new AtomicInteger(100);
        h = new FMUCTestHarness(bound::get);
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");
        h.forget();
        bound.set(0);
        h.handler.processStanzaWithoutFmuc(parse(ordinarySelfPresence()));
        assertTrue(h.presencesTo(NORTH).isEmpty(), "scenario: the sender must have refused the leave: " + describe(h.sent()));

        // Act
        bound.set(100);
        h.elapse(Duration.ofSeconds(5));

        // Assert
        final List<Presence> sent = h.presencesTo(NORTH);
        assertAll(
            () -> assertEquals(1, sent.size(), "the room must leave the room that took its request for an ordinary join: " + describe(h.sent())),
            () -> assertEquals(Presence.Type.unavailable, sent.get(0).getType(), "it leaves with an unavailable presence"),
            () -> assertEquals(0, h.joinRequestsTo(NORTH).size(), "it does not ask to join again"));
    }

    @Test
    public void ordinaryLeaveThatTheSenderRefusedKeepsTheRoomToldTheTimeUntilItIsSent() {
        // Arrange: the sender refuses every stanza when the room finds that the peer took its request for an ordinary join.
        final AtomicInteger bound = new AtomicInteger(100);
        h = new FMUCTestHarness(bound::get);
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");
        h.forget();
        bound.set(0);

        // Act
        h.handler.processStanzaWithoutFmuc(parse(ordinarySelfPresence()));
        final boolean whileOwed = h.handler.hasDeadlines();
        bound.set(100);
        h.elapse(Duration.ofSeconds(1));
        final boolean onceSent = h.handler.hasDeadlines();

        // Assert
        assertAll(
            () -> assertTrue(whileOwed, "a room that still owes its leave must stay registered with the ticker, which sends the leave when nothing more arrives from the peer"),
            () -> assertEquals(1, h.presencesTo(NORTH).size(), "the leave is sent when the room is next told the time: " + describe(h.sent())),
            () -> assertEquals(false, onceSent, "once the leave is sent, the room no longer needs to be told the time"));
    }

    @Test
    public void roomDoesNotAskToJoinAgainUntilItsFederationSettingsChange() {
        // Arrange
        h.localJoins("Ada");
        h.handler.processStanzaWithoutFmuc(parse(ordinarySelfPresence()));
        h.forget();

        // Act: time passes and another user joins; then the federation settings change.
        h.elapse(h.settings.get().retryMax().multipliedBy(3));
        h.localJoins("Bob");
        final int requestsBeforeChange = h.joinRequestsTo(NORTH).size();
        h.handler.applyConfigurationChanges();

        // Assert
        assertAll(
            () -> assertEquals(0, requestsBeforeChange, "no join request is sent while the settings are unchanged: " + describe(h.sent())),
            () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "a change to the federation settings makes the room try again: " + describe(h.sent())));
    }

    @Test
    public void furtherOrdinaryMucTrafficFromThatRoomIsClaimedSilently() {
        // Arrange
        h.localJoins("Ada");
        h.handler.processStanzaWithoutFmuc(parse(ordinarySelfPresence()));
        h.forget();

        // Act: the room's history and subject follow, as an ordinary join brings them.
        final AtomicBoolean claimed = new AtomicBoolean();
        final List<String> warnings = FMUCTestHarness.warningsLoggedDuring(() -> claimed.set(h.handler.processStanzaWithoutFmuc(parse(
            "<message type='groupchat' from='" + NORTH + "/Ben' to='" + ROOM + "/Ada'><body>Old words</body>"
                + "<delay xmlns='urn:xmpp:delay' stamp='" + FMUCTestHarness.stamp(START.minusSeconds(60)) + "'/></message>"))));

        // Assert
        assertAll(
            () -> assertTrue(claimed.get(), "it is claimed, so that the room does not take it as a stranger's"),
            () -> assertTrue(h.sent().isEmpty(), "nothing more is sent: " + describe(h.sent())),
            () -> assertTrue(warnings.isEmpty(), "and nothing more is warned about: " + warnings),
            () -> assertTrue(h.room.given.isEmpty(), "nothing reaches the room"));
    }

    @Test
    public void errorFromTheOutboundPeerWhileJoiningIsNotTakenForAServerWithoutFmuc() {
        h.localJoins("Ada");

        final boolean claimed = h.handler.processStanzaWithoutFmuc(parse("<presence type='error' from='" + NORTH + "/Ada' to='" + ROOM + "/Ada'>"
            + "<error type='auth'><registration-required xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></presence>"));

        assertAll(
            () -> assertFalse(claimed, "an error is left to the error handling"),
            () -> assertEquals(FMUCFederation.Phase.JOINING, outboundPhase(), "the room is still joining"));
    }

    @Test
    public void stanzaWithoutFmucFromAnotherRoomIsNotClaimed() {
        h.localJoins("Ada");

        final boolean claimed = h.handler.processStanzaWithoutFmuc(parse("<presence from='" + WEST + "/Ada' to='" + ROOM + "/Ada'/>"));

        assertAll(
            () -> assertFalse(claimed, "a stanza from a room that is not the outbound peer is not FMUC's"),
            () -> assertEquals(FMUCFederation.Phase.JOINING, outboundPhase(), "the room is still joining"));
    }

    @Test
    public void stanzaWithoutFmucFromTheOutboundPeerOnceFederatedIsNotClaimed() {
        h.room.outboundPeer = null;
        h.federateWithNorth();

        final boolean claimed = h.handler.processStanzaWithoutFmuc(parse(ordinarySelfPresence()));

        assertAll(
            () -> assertFalse(claimed, "only an answer to a join request shows that the peer does not implement FMUC"),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, outboundPhase(), "the federation is unchanged"));
    }

    @Test
    public void openfirePeerThatRefusesInFmucIsJoinedAgainLater() {
        // Arrange: an Openfire peer where the room does not exist refuses with an 'fmuc' element (R78).
        h.localJoins("Ada");
        h.receive(refusal(NORTH, "The room does not exist."));
        h.forget();

        // Act
        h.elapse(h.settings.get().retryInitial().plusSeconds(2));

        // Assert
        assertAll(
            () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "the room asks to join again after the retry interval: " + describe(h.sent())),
            () -> assertFalse(FMUCCause.PEER_WITHOUT_FMUC.equals(h.handler.getOutboundFederation().getLastCause()), "a refusal is not taken for a server without FMUC"));
    }

    @Test
    public void openfirePeerWithFmucOffThatSendsNothingIsJoinedAgainLater() {
        // Arrange: an Openfire peer with FMUC off claims the join request and sends nothing back.
        h.localJoins("Ada");
        h.forget();

        // Act
        h.elapse(h.settings.get().joinTimeout().plus(h.settings.get().retryInitial()).plusSeconds(2));

        // Assert
        assertFalse(h.joinRequestsTo(NORTH).isEmpty() && h.probesTo(NORTH).isEmpty(), "after the join timeout the room tries again, as before: " + describe(h.sent()));
    }
}
