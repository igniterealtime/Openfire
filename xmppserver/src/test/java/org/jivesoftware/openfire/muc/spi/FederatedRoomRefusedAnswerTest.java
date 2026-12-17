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

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that on the joined side the occupant of a join request is admitted only when the answer to the request was
 * taken for sending in full: when the sender refuses a stanza of the answer (too many stanzas wait for the peer's
 * server), the joining room cannot complete its join, and the local occupants are not shown its user until it asks
 * again and is answered.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomRefusedAnswerTest
{
    private static final String WES = "wes@west.example/phone";

    private FMUCTestHarness h;

    /** How many stanzas the sender holds for a peer server at most. */
    private final AtomicInteger bound = new AtomicInteger(100);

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
        bound.set(100);
        h = new FMUCTestHarness(bound::get);
        h.localJoins("Ada");
        h.room.permittedNodes.add(WEST);
    }

    @Test
    public void testOccupantOfAFirstJoinRequestIsNotAdmittedWhenTheAnswerIsRefusedBySender() {
        // Arrange: the sender takes nothing more for the server of WEST.
        bound.set(0);

        // Act
        h.receive(h.joinRequest(WEST, "Wes", WES));
        final List<String> admittedWhileRefused = List.copyOf(h.room.nicknamesThrough(WEST));
        final FMUCFederation.Phase phaseWhileRefused = h.inbound(WEST) == null ? null : h.inbound(WEST).getPhase();
        // The joining room got no complete answer, and asks again once the sender has room.
        bound.set(100);
        h.receive(h.joinRequest(WEST, "Wes", WES));

        // Assert
        assertAll(
            () -> assertNotEquals(FMUCFederation.Phase.FEDERATED, phaseWhileRefused, "scenario: an answer that the sender refused must not leave the federation established"),
            () -> assertTrue(admittedWhileRefused.isEmpty(), "the occupant of a request whose answer could not be sent must not be shown joining: " + h.room.events),
            () -> assertEquals(List.of("Wes"), h.room.nicknamesThrough(WEST), "the occupant is admitted once the room that asked again is answered"),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.inbound(WEST).getPhase(), "the federation is established by the request that was answered"));
    }

    @Test
    public void testOccupantOfARequestToJoinAgainIsNotAdmittedWhenTheAnswerIsRefusedBySender() {
        // Arrange: WEST joined for Wes, and joins again for another of its users while the sender takes nothing more.
        h.receive(h.joinRequest(WEST, "Wes", WES));
        assertEquals(List.of("Wes"), h.room.nicknamesThrough(WEST), "scenario: the first request must be answered and its occupant admitted");
        bound.set(0);

        // Act
        h.receive(h.joinRequest(WEST, "Wil", "wil@west.example/phone"));

        // Assert
        assertAll(
            () -> assertNotEquals(FMUCFederation.Phase.FEDERATED, h.inbound(WEST).getPhase(), "scenario: an answer that the sender refused must interrupt the federation"),
            () -> assertEquals(List.of("Wes"), h.room.nicknamesThrough(WEST), "the occupant of a request whose answer could not be sent must not be shown joining: " + h.room.events));
    }
}
