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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;

import java.util.List;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the part of FMUC that synchronises a room with a peer when a federation is set up (R10), called directly
 * rather than through the entry points of {@link FMUCHandler}: an answer to a join request is assembled from the
 * stanzas that the peer sends, completes on its subject, and is applied by difference from what the room already
 * shows.
 *
 * @author Matthew Vivian
 */
public class FMUCSynchroniserTest
{
    private static final String BEN = "ben@north.example/x";
    private static final String CY = "cy@north.example/x";
    private static final String DAN = "dan@north.example/x";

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

    private static List<String> nicknames(List<FMUCFakeRoom.Entry> entries) {
        return entries.stream().map(entry -> entry.nickname).collect(Collectors.toList());
    }

    /**
     * Hands a stanza from the outbound peer to the synchroniser, as the handler does while a join is in progress.
     */
    private void duringJoin(FMUCFederation outbound, String xml) {
        final Packet stanza = FMUCTestHarness.parse(xml);
        h.handler.synchroniser().processDuringJoin(outbound, stanza, FMUCStanzas.parse(stanza, h.now()));
    }

    @Test
    public void answerIsAppliedByDifference() {
        // Arrange: federated with NORTH, which listed Ben and Cy; an answer lists Ben, unchanged, and Dan.
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""), h.peerPresence(NORTH, "Cy", CY, ""));
        final FMUCFederation outbound = h.handler.getOutboundFederation();
        final FMUCState.PendingAnswer answer = new FMUCState.PendingAnswer(FMUCTestHarness.localUser("Ada"), "Ada");
        answer.presences.put(new JID(BEN), FMUCTestHarness.presence(h.peerPresence(NORTH, "Ben", BEN, "")));
        answer.presences.put(new JID(DAN), FMUCTestHarness.presence(h.peerPresence(NORTH, "Dan", DAN, "")));
        h.forget();

        // Act
        h.handler.synchroniser().applyAnswer(outbound, answer, FMUCTestHarness.message(h.joinSubject(NORTH, "", START.minusSeconds(3600))), null);

        // Assert
        assertAll(
            () -> assertEquals(List.of("Dan"), nicknames(h.room.admitted), "only the occupant of the answer that the room does not list is admitted"),
            () -> assertEquals(List.of("Cy"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "an occupant known through the peer that the answer does not list is removed"),
            () -> assertTrue(h.room.updated.isEmpty(), "an occupant whose presence did not change is not shown again: " + h.room.events),
            () -> assertEquals(List.of("Ben", "Dan"), h.room.nicknamesThrough(NORTH), "the room lists the peer's occupants as the answer states them"));
    }

    @Test
    public void answerAssembledAcrossStanzasCompletesOnTheSubject() {
        // Arrange: the room joins NORTH for Ada, so a join is in progress.
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");
        final FMUCFederation outbound = h.handler.getOutboundFederation();
        assertEquals(FMUCFederation.Phase.JOINING, outbound.getPhase(), "scenario: the room must be joining NORTH");
        h.forget();

        // Act: an occupant and a history message, which are kept aside
        duringJoin(outbound, h.peerPresence(NORTH, "Ben", BEN, ""));
        duringJoin(outbound, h.peerHistory(NORTH, "Ben", BEN, "h1", "Earlier", null, START.minusSeconds(60)));
        final FMUCFederation.Phase beforeSubject = outbound.getPhase();
        final List<String> admittedBeforeSubject = nicknames(h.room.admitted);
        final int givenBeforeSubject = h.room.given.size();

        // Act: the subject, which completes the answer
        duringJoin(outbound, h.joinSubject(NORTH, "", START.minusSeconds(3600)));

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.JOINING, beforeSubject, "the join is not complete before the subject arrives"),
            () -> assertTrue(admittedBeforeSubject.isEmpty(), "nothing of the answer is applied before the subject arrives"),
            () -> assertEquals(0, givenBeforeSubject, "no history of the answer is given to the room before the subject arrives"),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, outbound.getPhase(), "the subject completes the join"),
            () -> assertEquals(List.of("Ben"), nicknames(h.room.admitted), "the occupant of the answer is admitted once the answer is complete"),
            () -> assertEquals(List.of("Earlier"), h.room.given.stream().map(given -> given.message().getBody()).collect(Collectors.toList()), "the history of the answer is given to the room once the answer is complete"));
    }
}
