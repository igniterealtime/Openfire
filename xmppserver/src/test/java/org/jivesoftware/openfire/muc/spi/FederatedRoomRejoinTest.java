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
import org.xmpp.packet.IQ;
import org.xmpp.packet.PacketError;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that on the joined side a node that joins again after a failure, but never shows that the answer reached it
 * (a link that works only towards this room), is still lost when the link timeout has passed since the failure (R59),
 * and that one that does show it stays federated.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomRejoinTest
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
     * WEST joined the room under test for Cy, and the link then failed.
     *
     * @return Cy's real address.
     */
    private String westFailed() {
        final MUCOccupant ada = h.localJoins("Ada");
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        h.localSays(ada, "m1", "Hello");
        h.returnUndelivered(h.messagesTo(WEST).get(0), PacketError.Condition.remote_server_not_found);
        assertEquals(FMUCFederation.Phase.INTERRUPTED, h.inbound(WEST).getPhase(), "scenario: the failure must interrupt the federation");
        h.forget();
        return cy;
    }

    @Test
    public void testNodeThatOnlyEverRequestsIsLostAtTheLinkTimeoutSinceTheFailure() {
        // Arrange
        final String cy = westFailed();
        final Instant failedAt = h.now();

        // Act: the node's requests arrive until shortly before the link timeout, but nothing shows that the answers
        // reach it.
        final Instant deadline = failedAt.plus(h.settings.get().linkTimeout());
        while (h.now().isBefore(deadline.minusSeconds(20))) {
            h.receive(h.joinRequest(WEST, "Cy", cy));
            h.elapse(Duration.ofSeconds(20));
        }
        h.elapse(Duration.between(h.now(), deadline).plusSeconds(2));

        // Assert
        assertAll(
            () -> assertTrue(h.room.removed.stream().anyMatch(removal -> "Cy".equals(removal.nickname()) && Integer.valueOf(333).equals(removal.statusCode())),
                "the request's occupant is removed with status 333 once the link timeout has passed since the failure: " + h.room.removed),
            () -> assertNull(h.inbound(WEST), "the joined side forgets the federation"));
    }

    @Test
    public void testNodeThatJoinsAgainJustBeforeTheLinkTimeoutHasTheJoinTimeoutToAnnounceItsOccupants() {
        // Arrange
        final MUCOccupant ada = h.localJoins("Ada");
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        h.receive(h.peerPresence(WEST, "Dee", "dee@west.example/x", ""));
        h.localSays(ada, "m1", "Hello");
        h.returnUndelivered(h.messagesTo(WEST).get(0), PacketError.Condition.remote_server_not_found);
        assertEquals(List.of("Cy", "Dee"), h.room.nicknamesThrough(WEST), "scenario: both occupants of the node must be listed when the link fails");
        final Instant deadline = h.now().plus(h.settings.get().linkTimeout());
        h.elapse(Duration.between(h.now(), deadline).minusSeconds(10));

        // Act: the request arrives ten seconds before the link timeout, and the node's other presence fifteen seconds
        // later, after an answer that took that long.
        h.receive(h.joinRequest(WEST, "Cy", cy));
        h.elapse(Duration.ofSeconds(15));
        h.receive(h.peerPresence(WEST, "Dee", "dee@west.example/x", ""));
        h.elapse(Duration.ofSeconds(5));

        // Assert
        assertAll(
            () -> assertTrue(h.room.removed.isEmpty(), "an occupant announced again within the join timeout of the request is not removed, though the link timeout since the failure has passed: " + h.room.removed),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.inbound(WEST).getPhase(), "the federation is re-established"));
    }

    @Test
    public void testNodeThatRetriesFasterThanTheJoinTimeoutIsStillLost() {
        // Arrange
        final String cy = westFailed();
        final Instant end = h.now().plus(h.settings.get().linkTimeout()).plus(h.settings.get().joinTimeout()).plusSeconds(10);

        // Act: requests every ten seconds, none of whose answers arrive.
        while (h.now().isBefore(end)) {
            h.receive(h.joinRequest(WEST, "Cy", cy));
            h.elapse(Duration.ofSeconds(10));
        }

        // Assert
        assertTrue(h.room.removed.stream().anyMatch(removal -> "Cy".equals(removal.nickname()) && Integer.valueOf(333).equals(removal.statusCode())),
            "the grace of one join timeout is given once: a node that retries more often cannot keep its occupant listed: " + h.room.removed);
    }

    @Test
    public void testNodeThatShowsTheAnswerArrivedStaysFederated() {
        // Arrange
        final String cy = westFailed();
        final Instant failedAt = h.now();

        // Act
        h.receive(h.joinRequest(WEST, "Cy", cy));
        h.receive(h.peerMessage(WEST, "Cy", cy, "m-2", "Back", UUID.randomUUID().toString()));
        while (h.now().isBefore(failedAt.plus(h.settings.get().linkTimeout()).plusSeconds(20))) {
            h.elapse(Duration.ofSeconds(1));
            for (final IQ probe : h.probesTo(WEST)) {
                h.answerProbe(probe);
            }
            h.outbox.sent.removeIf(FMUCTestHarness::isProbe);
        }

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.inbound(WEST).getPhase(), "a node that joined again and then sent its traffic stays federated"),
            () -> assertTrue(h.room.removed.isEmpty(), "nobody is removed: " + h.room.removed));
    }

    @Test
    public void testNodeThatOnlyReturnsACollisionAfterJoiningAgainIsStillLost() {
        // Arrange
        final String cy = westFailed();
        final Instant failedAt = h.now();
        h.receive(h.joinRequest(WEST, "Cy", cy));

        // Act: the node refuses one presence of the answer, which it can do before the rest of the answer reaches it,
        // and nothing more arrives from it. Its probes go unanswered.
        h.receive("<presence type='error' from='" + WEST + "/Ada' to='" + FMUCTestHarness.ROOM + "'><fmuc xmlns='" + FMUCTestHarness.FMUC_NS + "' from='" + FMUCTestHarness.localUser("Ada") + "'/>"
            + "<error type='cancel'><conflict xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></presence>");
        final Instant deadlineAfterTheCollision = h.inbound(WEST) == null ? null : h.inbound(WEST).getLinkDeadline();
        h.elapse(Duration.between(h.now(), failedAt.plus(h.settings.get().linkTimeout())).plus(h.settings.get().joinTimeout()).plusSeconds(2));

        // Assert
        assertAll(
            () -> assertNotNull(deadlineAfterTheCollision, "a collision does not show that the answer reached the node: the deadline that the failure set must stand"),
            () -> assertTrue(h.room.removed.stream().anyMatch(removal -> "Cy".equals(removal.nickname()) && Integer.valueOf(333).equals(removal.statusCode())),
                "the node's occupant is removed with status 333 when nothing but a collision arrived from it: " + h.room.removed));
    }

    /**
     * WEST joined the room under test for Cy and announced Dee, and then joins again with the first-join marker, so
     * that Dee awaits confirmation.
     *
     * @return how long Dee has to be announced again when nothing shows progress.
     */
    private Duration westJoinsAgainWithDeeUnconfirmed() {
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        h.receive(h.peerPresence(WEST, "Dee", "dee@west.example/x", ""));
        h.receive(h.joinRequest(WEST, "Cy", cy));
        assertTrue(h.inbound(WEST).isConfirming(), "scenario: the node's other occupant must await confirmation after the node joined again");
        final FMUCSettings s = h.settings.get();
        return s.joinTimeout().compareTo(s.linkTimeout()) > 0 ? s.joinTimeout() : s.linkTimeout();
    }

    /**
     * The peer's server confirms a window of the repair stanzas that this server sent it.
     */
    private void westConfirmsAWindow() {
        final IQ answer = new IQ(IQ.Type.result, FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX + UUID.randomUUID());
        answer.setFrom(WEST.getDomain());
        answer.setTo(FMUCTestHarness.ROOM.getDomain());
        assertTrue(h.transmitter.confirm(answer), "scenario: the answer must be taken as the confirmation of a window");
    }

    @Test
    public void testWindowConfirmedJustBeforeTheConfirmationDeadlineKeepsTheOccupantsThatAwaitAnnouncement() {
        // Arrange: nothing arrives until a second before the occupants that were not announced again are removed.
        final Duration wait = westJoinsAgainWithDeeUnconfirmed();
        h.elapse(wait.minusSeconds(1));
        assertTrue(h.room.removed.isEmpty(), "scenario: nobody is removed before the deadline: " + h.room.removed);

        // Act: the peer's server confirms a window of the answer, which the next tick is the first to see.
        h.clock.advance(Duration.ofMillis(500));
        westConfirmsAWindow();
        h.clock.advance(Duration.ofMillis(500));
        h.handler.tick(h.now());

        // Assert
        assertTrue(h.room.removed.isEmpty(), "progress of the answer that came before the deadline must be counted before the occupants that await announcement are removed: " + h.room.removed);
    }

    @Test
    public void testWindowConfirmedAfterTheConfirmationDeadlineDoesNotKeepTheOccupantsThatAwaitAnnouncement() {
        // Arrange: the deadline passes between two ticks.
        final Duration wait = westJoinsAgainWithDeeUnconfirmed();
        h.elapse(wait.minusSeconds(1));
        h.clock.advance(Duration.ofMillis(1500));

        // Act: the peer's server confirms a window only then, before the next tick.
        westConfirmsAWindow();
        h.clock.advance(Duration.ofMillis(500));
        h.handler.tick(h.now());

        // Assert
        assertEquals(List.of("Dee"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).toList(),
            "progress that came only after the deadline must not keep an occupant that was not announced again");
    }
}
