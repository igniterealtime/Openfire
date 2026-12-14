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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies how the link of a federation is supervised: the join timeout and the probe timeout are measured from the
 * last progress that was seen (a stanza from the peer room, or the peer's server confirming repair traffic), a link
 * that was not heard from is probed before the room joins again, one join request at a time is outstanding for a peer
 * room, and a stanza that the sender refuses fails the link.
 *
 * @author Matthew Vivian
 */
public class FMUCLinkSupervisorTest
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
    }

    /**
     * The pings that the sender wrote after a window of repair stanzas, in order.
     */
    private static List<IQ> windowPings(final FMUCTestHarness harness) {
        return harness.sent().stream()
            .filter(stanza -> stanza instanceof IQ && stanza.getID() != null && stanza.getID().startsWith(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX))
            .map(IQ.class::cast)
            .collect(Collectors.toList());
    }

    /**
     * An answer of thirty occupants, about 20 KB, that arrives over ninety seconds at an even pace (which is what a
     * link of 2.4 kbit/s does to it) completes the join with the one request that was sent, although the join timeout
     * is thirty seconds.
     */
    @Test
    @Tag("fmuc-R83")
    public void joinDeadlineMovesWithEachStanzaOfTheAnswer() {
        // Arrange
        h.room.outboundPeer = NORTH;
        assertEquals(Duration.ofSeconds(30), h.settings.get().joinTimeout(), "scenario: the join timeout must be thirty seconds");
        h.localJoins("Ada");

        // Act
        for (int i = 0; i < 30; i++) {
            h.elapse(Duration.ofSeconds(3));
            h.receive(h.peerPresence(NORTH, "Far" + i, "far" + i + "@north.example/desk", ""));
        }
        final FMUCFederation.Phase phaseBeforeTheSubject = h.handler.getOutboundFederation().getPhase();
        final int requestsBeforeTheSubject = h.joinRequestsTo(NORTH).size();
        h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.JOINING, phaseBeforeTheSubject, "a join whose answer still arrives must not time out, however long the answer takes"),
            () -> assertEquals(1, requestsBeforeTheSubject, "the join request must not be repeated while its answer arrives: " + describe(h.joinRequestsTo(NORTH))),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "the subject must complete the join that the one request began"),
            () -> assertEquals(30, h.handler.occupantsThrough(NORTH).size(), "every occupant of the answer must be listed, also those that arrived more than the join timeout after the request"));
    }

    /**
     * An answer that stops arriving is given up once nothing has arrived for the join timeout.
     */
    @Test
    @Tag("fmuc-R83")
    public void stalledAnswerStillTimesOut() {
        // Arrange
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");
        h.elapse(Duration.ofSeconds(3));
        h.receive(h.peerPresence(NORTH, "Far0", "far0@north.example/desk", ""));
        h.elapse(Duration.ofSeconds(3));
        h.receive(h.peerPresence(NORTH, "Far1", "far1@north.example/desk", ""));

        // Act
        h.elapse(h.settings.get().joinTimeout().minusSeconds(1));
        final FMUCFederation.Phase phaseBeforeTheTimeout = h.handler.getOutboundFederation().getPhase();
        h.elapse(Duration.ofSeconds(1));

        // Assert
        final FMUCFederation outbound = h.handler.getOutboundFederation();
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.JOINING, phaseBeforeTheTimeout, "the join must still be in progress one second before the join timeout has passed since the last stanza of the answer"),
            () -> assertEquals(FMUCFederation.Phase.WAITING, outbound.getPhase(), "an answer of which nothing arrived for the join timeout must fail the join"),
            () -> assertEquals(FMUCCause.JOIN_TIMEOUT, outbound.getLastCause(), "the join must be recorded as failed by the join timeout"),
            () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "no further join request must have been sent by the time the join fails: " + describe(h.joinRequestsTo(NORTH))));
    }

    /**
     * The room's probe waits behind the answer that the room is sending, which the sender paces. The probe timeout
     * does not pass while the peer's server confirms what is ahead of the probe, and runs from the last confirmation.
     */
    @Test
    @Tag("fmuc-R83")
    public void probeTimeoutRunsFromWhenTheBacklogAheadOfItDrained() {
        // Arrange: a joined room with ten occupants, whose sender writes four repair stanzas at a time.
        h = new FMUCTestHarness(4, FMUCPeerTransmit.QUEUE_BOUND);
        for (int i = 0; i < 10; i++) {
            h.addLocalOccupant("Local" + i, "");
        }
        h.room.permittedNodes.add(WEST);
        h.receive(h.joinRequest(WEST, "Wes", "wes@west.example/phone"));
        assertEquals(1, windowPings(h).size(), "scenario: the first window of the answer must be followed by a ping: " + describe(h.sent()));
        h.elapse(h.settings.get().confirmDelay());
        assertTrue(h.probesTo(WEST).isEmpty(), "scenario: the room's probe must wait behind the part of the answer that is not yet written");

        // Act: the peer's server confirms the windows 25 seconds after the join, after which the probe is written.
        h.elapse(Duration.ofSeconds(20));
        h.transmitter.confirm(IQ.createResultIQ(windowPings(h).get(0)));
        h.transmitter.confirm(IQ.createResultIQ(windowPings(h).get(1)));
        assertEquals(1, h.probesTo(WEST).size(), "scenario: the room's probe must be written once the answer ahead of it is: " + describe(h.sent()));
        h.elapse(Duration.ofSeconds(20));
        final FMUCFederation.Phase phaseBeforeTheTimeout = h.inbound(WEST).getPhase();
        h.elapse(Duration.ofSeconds(11));

        // Assert
        final FMUCFederation inbound = h.inbound(WEST);
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, phaseBeforeTheTimeout, "a probe that waited behind the answer must not time out before the probe timeout has passed since the answer ahead of it was confirmed"),
            () -> assertEquals(FMUCFederation.Phase.INTERRUPTED, inbound.getPhase(), "a probe that is not answered within the probe timeout after the answer ahead of it was confirmed must fail the link"),
            () -> assertEquals(FMUCCause.PROBE_TIMEOUT, inbound.getLastCause(), "the failure must be recorded as a probe timeout"));
    }

    /**
     * After a failure the room hears nothing from the peer. It sends a ping, not a join request, when the retry is
     * due, and joins again only once a ping is answered.
     */
    @Test
    public void silentLinkIsProbedBeforeARejoin() {
        // Arrange: a federation whose probe is not answered.
        final MUCOccupant ada = h.federateWithNorth();
        h.localSays(ada, "m1", "Anyone there?");
        h.elapse(h.settings.get().confirmDelay().plus(h.settings.get().probeTimeout()));
        assertEquals(FMUCFederation.Phase.WAITING, h.handler.getOutboundFederation().getPhase(), "scenario: the unanswered probe must have failed the link");
        h.forget();

        // Act
        h.elapse(Duration.ofMinutes(2));
        final int requestsIntoTheSilentLink = h.joinRequestsTo(NORTH).size();
        final int probesIntoTheSilentLink = h.probesTo(NORTH).size();
        h.forget();
        final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofMinutes(2));
        assertNotNull(probe, "scenario: the room must go on probing the silent link");
        h.answerProbe(probe);

        // Assert
        assertAll(
            () -> assertEquals(0, requestsIntoTheSilentLink, "no join request must be sent into a link that the room has not heard from since it failed"),
            () -> assertTrue(probesIntoTheSilentLink >= 2, "the link must be probed each time a retry is due, but " + probesIntoTheSilentLink + " probes were sent in two minutes"),
            () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "the room must ask to join again as soon as a probe is answered: " + describe(h.sent())),
            () -> assertEquals(FMUCFederation.Phase.JOINING, h.handler.getOutboundFederation().getPhase(), "the answered probe must start the join"));
    }

    /**
     * A join request that is not answered stays the only one: the room does not send another while it cannot tell
     * whether the first arrived.
     */
    @Test
    public void onlyOneJoinRequestIsOutstandingPerPeerRoom() {
        // Arrange
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");
        assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: the first occupant must cause a join request");

        // Act: nothing comes back for five minutes.
        h.elapse(Duration.ofMinutes(5));
        final IQ probe = nextProbe();
        final int requestsWhileSilent = h.joinRequestsTo(NORTH).size();
        final List<Packet> sentWhileSilent = h.sent();
        h.answerProbe(probe);

        // Assert
        assertAll(
            () -> assertEquals(1, requestsWhileSilent, "a join request that was not answered must not be followed by another while nothing is heard from the peer: " + describe(sentWhileSilent)),
            () -> assertEquals(2, h.joinRequestsTo(NORTH).size(), "once a probe is answered, the room must ask to join again, once: " + describe(h.joinRequestsTo(NORTH))));
    }

    /**
     * Lets time pass until the room sends its next probe to the room that it joins.
     */
    private IQ nextProbe() {
        final int before = h.probesTo(NORTH).size();
        for (int i = 0; i < 120 && h.probesTo(NORTH).size() == before; i++) {
            h.elapse(Duration.ofSeconds(1));
        }
        final List<IQ> probes = h.probesTo(NORTH);
        assertTrue(probes.size() > before, "scenario: the room must go on probing the silent link");
        return probes.get(probes.size() - 1);
    }

    /**
     * A stanza that the sender refuses, because too many wait for the peer's server, is a failure of the link: the
     * peer misses the stanza, and only the join that follows a failure brings it up to date.
     */
    @Test
    @Tag("fmuc-R82")
    public void refusedStanzaFailsTheLink() {
        // Arrange: a joined room with eight occupants, whose sender writes two repair stanzas at a time and holds five.
        h = new FMUCTestHarness(2, 5);
        for (int i = 0; i < 8; i++) {
            h.addLocalOccupant("Local" + i, "");
        }
        h.room.permittedNodes.add(WEST);

        // Act: the answer to the join request is longer than what the sender holds.
        h.receive(h.joinRequest(WEST, "Wes", "wes@west.example/phone"));

        // Assert
        final FMUCFederation inbound = h.inbound(WEST);
        assertAll(
            () -> assertTrue(h.transmitter.backlog(WEST.getDomain()).refused() > 0, "scenario: the sender must have refused a stanza of the answer"),
            () -> assertNotNull(inbound, "the federation must still be known, so that its occupants stay listed for the link timeout"),
            () -> assertEquals(FMUCFederation.Phase.INTERRUPTED, inbound.getPhase(), "a refused stanza must fail the link, so that the peer is brought up to date by joining again"),
            () -> assertEquals(FMUCCause.SEND_QUEUE_FULL, inbound.getLastCause(), "the reason shown for the failure must be that too many stanzas waited to be sent"));
    }

    /**
     * A join request that is sent again while the occupants of the peer are still listed after a failure keeps them
     * listed for as long as its answer arrives, also when that takes longer than the link timeout.
     */
    @Test
    @Tag("fmuc-R83")
    public void occupantsStayListedWhileTheAnswerToAJoinAfterAFailureArrives() {
        // Arrange
        h.room.outboundPeer = NORTH;
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", "ben@north.example/desk", ""));
        h.localSays(ada, "m1", "Hello");
        h.returnUndelivered(h.messagesTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
        h.forget();
        h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().linkTimeout());
        assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: the room must ask to join again within the link timeout: " + describe(h.sent()));

        // Act
        for (int i = 0; i < 20; i++) {
            h.elapse(Duration.ofSeconds(3));
            h.receive(h.peerPresence(NORTH, i == 0 ? "Ben" : "Far" + i, i == 0 ? "ben@north.example/desk" : "far" + i + "@north.example/desk", ""));
        }
        final List<String> removedWhileTheAnswerArrived = h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList());
        h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

        // Assert
        assertAll(
            () -> assertTrue(removedWhileTheAnswerArrived.isEmpty(), "the occupants of the peer must not be shown leaving while the answer that keeps them arrives, although the link timeout has passed since the failure: " + removedWhileTheAnswerArrived),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "the join must complete"),
            () -> assertTrue(h.room.removed.isEmpty(), "Ben, who is in the answer, must never be shown leaving: " + h.room.events));
    }

    /**
     * An answer to a join after a failure that stops arriving keeps the occupants of the peer listed no longer than
     * the join timeout after its last stanza.
     */
    @Test
    @Tag("fmuc-R83")
    public void occupantsAreRemovedWhenTheAnswerToAJoinAfterAFailureStalls() {
        // Arrange
        h.room.outboundPeer = NORTH;
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", "ben@north.example/desk", ""));
        h.localSays(ada, "m1", "Hello");
        h.returnUndelivered(h.messagesTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
        h.forget();
        h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().linkTimeout());
        h.elapse(Duration.ofSeconds(3));
        h.receive(h.peerPresence(NORTH, "Ben", "ben@north.example/desk", ""));

        // Act
        h.elapse(h.settings.get().joinTimeout().minusSeconds(1));
        final int removedBefore = h.room.removed.size();
        h.elapse(Duration.ofSeconds(1));

        // Assert
        assertAll(
            () -> assertEquals(0, removedBefore, "the occupants of the peer stay listed until the join timeout has passed since the last stanza of the answer"),
            () -> assertEquals(List.of("Ben"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "when the answer has stalled for the join timeout, and the link timeout has passed since the failure, the occupants of the peer are removed"),
            () -> assertEquals(FMUCFederation.Phase.WAITING, h.handler.getOutboundFederation().getPhase(), "the room is Waiting again"));
    }

    /**
     * The peer's server sending the ping that follows a window of its own repair stanzas is progress on the link: a
     * join whose answer waits behind the repair of other rooms does not time out while those windows arrive.
     */
    @Test
    @Tag("fmuc-R83")
    public void joinDeadlineMovesWhileThePeersServerSendsWindowsOfRepairTraffic() {
        // Arrange
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");
        final JID northService = new JID(NORTH.getDomain());
        final JID localService = new JID(h.room.getJID().getDomain());

        // Act
        for (int i = 0; i < 6; i++) {
            h.elapse(Duration.ofSeconds(20));
            final IQ ping = new IQ(IQ.Type.get, FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX + i);
            ping.setFrom(northService);
            ping.setTo(localService);
            ping.setChildElement("ping", "urn:xmpp:ping");
            assertTrue(h.transmitter.windowPingReceived(ping), "scenario: the ping must be recognised as one that follows a window");
        }
        final FMUCFederation.Phase whileWindowsArrive = h.handler.getOutboundFederation().getPhase();
        final int requests = h.joinRequestsTo(NORTH).size();
        h.elapse(h.settings.get().joinTimeout().plusSeconds(2));

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.JOINING, whileWindowsArrive, "a join must not time out while the peer's server shows that its repair traffic moves"),
            () -> assertEquals(1, requests, "the join request must not be repeated meanwhile: " + describe(h.joinRequestsTo(NORTH))),
            () -> assertEquals(FMUCFederation.Phase.WAITING, h.handler.getOutboundFederation().getPhase(), "once the windows stop for the join timeout, the join times out"));
    }
}
