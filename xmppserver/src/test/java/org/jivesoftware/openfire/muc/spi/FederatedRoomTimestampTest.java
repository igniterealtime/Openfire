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
import org.xmpp.packet.Message;
import org.xmpp.packet.PacketError;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the latest timestamp a joining room received from its peer, which it later hands back as 'since'
 * (R62), advances only with stanzas that the room applied: not with those it ignored while waiting to join again, nor
 * with those it held during a join whose answer was then discarded.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomTimestampTest
{
    private static final String BEN = "ben@north.example/desk";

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
     * The room under test joined NORTH, which contributed Ben, and the link then failed: the room is Waiting.
     */
    private Instant northFailed() {
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.clock.advance(Duration.ofSeconds(1));
        h.localSays(ada, "m1", "Hello");
        final Message sent = h.messagesTo(NORTH).get(0);
        h.returnUndelivered(sent, PacketError.Condition.remote_server_not_found);
        assertEquals(FMUCFederation.Phase.WAITING, h.handler.getOutboundFederation().getPhase(), "scenario: the failure must leave the room Waiting");
        return h.handler.getOutboundFederation().getLatestStamp();
    }

    @Test
    public void testStanzaIgnoredWhileWaitingDoesNotAdvanceTheTimestamp() {
        // Arrange
        final Instant before = northFailed();
        h.clock.advance(Duration.ofSeconds(2));

        // Act
        h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-2", "Lost while the room waits", UUID.randomUUID().toString()));

        // Assert
        assertEquals(before, h.handler.getOutboundFederation().getLatestStamp(), "a message ignored while Waiting must not advance the timestamp handed back as 'since'");
    }

    @Test
    public void testStanzaHeldInADiscardedAnswerDoesNotAdvanceTheTimestamp() {
        // Arrange
        final Instant before = northFailed();
        h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(1));
        assertEquals(FMUCFederation.Phase.JOINING, h.handler.getOutboundFederation().getPhase(), "scenario: the room must be joining again");

        // Act
        h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-2", "Held, then discarded", UUID.randomUUID().toString()));
        h.elapse(h.settings.get().joinTimeout().plusSeconds(1));

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.WAITING, h.handler.getOutboundFederation().getPhase(), "scenario: the join must have timed out"),
            () -> assertEquals(before, h.handler.getOutboundFederation().getLatestStamp(), "a message held in an answer that was discarded must not advance the timestamp"));
    }

    @Test
    public void testStanzasOfACompletedAnswerAdvanceTheTimestamp() {
        // Arrange
        northFailed();
        h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(1));
        final Instant answeredAt = h.now();

        // Act
        h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.receive(h.joinSubject(NORTH, "", START));

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "scenario: the join must complete"),
            () -> assertEquals(answeredAt, h.handler.getOutboundFederation().getLatestStamp(), "the timestamp of a presence of an answer that was applied must be kept"));
    }

    @Test
    public void testLiveMessageThatTheRoomDropsDoesNotAdvanceTheTimestamp() {
        // Arrange: NORTH contributed Ben; Cy was never announced.
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        final Instant before = h.handler.getOutboundFederation().getLatestStamp();
        h.clock.advance(Duration.ofSeconds(2));

        // Act
        h.receive(h.peerMessage(NORTH, "Cy", "cy@north.example/phone", "m-1", "From someone the room does not know", UUID.randomUUID().toString()));

        // Assert
        assertEquals(before, h.handler.getOutboundFederation().getLatestStamp(), "a message that the room dropped must not advance the timestamp handed back as 'since', or a later join would not ask for it again");
    }

    @Test
    public void testLiveMessageThatTheRoomDeliversAdvancesTheTimestamp() {
        // Arrange
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.clock.advance(Duration.ofSeconds(2));
        final Instant said = h.now();

        // Act
        h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-1", "Hello", UUID.randomUUID().toString()));

        // Assert
        assertEquals(said, h.handler.getOutboundFederation().getLatestStamp(), "a message that the room delivered advances the timestamp");
    }

    @Test
    public void testHeldMessageThatTheRoomDropsDoesNotAdvanceTheTimestamp() {
        // Arrange: the room joins NORTH again, and while it is joining NORTH sends a message by Cy, whom its answer
        // does not list, dated after everything in the answer.
        northFailed();
        h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(1));
        final Instant answeredAt = h.now();
        h.receive(h.peerMessage(NORTH, "Cy", "cy@north.example/phone", "m-2", "Held, then dropped", UUID.randomUUID().toString())
            .replaceFirst("sync_stamp='[^']*'", "sync_stamp='" + FMUCTestHarness.stamp(answeredAt.plusSeconds(30)) + "'"));

        // Act
        h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.receive(h.joinSubject(NORTH, "", START));

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "scenario: the join must complete"),
            () -> assertEquals(answeredAt, h.handler.getOutboundFederation().getLatestStamp(), "a held message that the room dropped must not advance the timestamp"));
    }

    @Test
    public void testHistoryOfAnAnswerThatTheRoomDropsDoesNotAdvanceTheTimestamp() {
        // Arrange: the room joins NORTH again, whose answer holds a history message whose original time cannot be read.
        northFailed();
        h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(1));
        final Instant answeredAt = h.now();
        final String unreadable = h.peerHistory(NORTH, "Ben", BEN, "m-old", "Said at no readable time", UUID.randomUUID().toString(), answeredAt.plusSeconds(30))
            .replaceFirst("stamp='[^']*'", "stamp='yesterday-ish'");

        // Act
        h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.receive(unreadable);
        h.receive(h.joinSubject(NORTH, "", START));

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "scenario: the join must complete"),
            () -> assertEquals(answeredAt, h.handler.getOutboundFederation().getLatestStamp(), "a history message that the room dropped must not advance the timestamp"));
    }

    @Test
    public void historyWhoseDelayStampCannotBeReadIsDropped() {
        // Arrange
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        final String unreadable = h.peerHistory(NORTH, "Ben", BEN, "m-old", "Said at no readable time", UUID.randomUUID().toString(), START.minusSeconds(3600))
            .replaceFirst("stamp='[^']*'", "stamp='yesterday-ish'");

        // Act
        h.receive(unreadable);

        // Assert: taken as dated now, it would pass the cut-off of R28 however old it is, and could be shown twice.
        assertAll(
            () -> assertTrue(h.room.given.isEmpty(), "history whose original time cannot be read is not given to the room: " + h.room.events),
            () -> assertTrue(h.room.history.isEmpty(), "nor is it added to the room's history"));
    }
}
