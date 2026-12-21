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
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@link FMUCHandler} compares nicknames as the room does, without regard to case: another node cannot
 * place a user of its own in the room under the nickname of a present occupant written in another case, which would
 * let it receive that occupant's private messages.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomNicknameCaseTest
{
    private static final String EVE = "eve@west.example/x";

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

    private List<String> admittedNicknames() {
        return h.room.admitted.stream().map(entry -> entry.nickname).collect(Collectors.toList());
    }

    @Test
    public void testAnnouncedOccupantUnderALocalNicknameInAnotherCaseIsNotAdmitted() {
        // Arrange
        h.addLocalOccupant("alice", "");
        h.acceptJoinFrom(WEST, "Cy");

        // Act
        h.receive(h.peerPresence(WEST, "Alice", EVE, ""));
        h.receive(h.peerPresence(WEST, "ALICE", "mallory@west.example/y", ""));

        // Assert
        assertAll(
            () -> assertTrue(h.room.admitted.isEmpty(), "an occupant announced under a present occupant's nickname in another case must not be admitted: " + h.room.events),
            () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "only the node's earlier occupant is listed"));
    }

    @Test
    public void testJoinRequestUnderALocalNicknameInAnotherCaseDoesNotAdmitItsOccupant() {
        // Arrange
        h.addLocalOccupant("alice", "");
        h.room.permittedNodes.add(WEST);

        // Act
        h.receive(h.joinRequest(WEST, "Alice", EVE));

        // Assert
        assertTrue(h.room.admitted.isEmpty(), "the occupant of a join request whose nickname a local occupant holds in another case must not be admitted: " + h.room.events);
    }

    @Test
    public void testAnswerThatAnnouncesALocalNicknameInAnotherCaseDoesNotAdmitThatOccupant() {
        // Arrange
        h.addLocalOccupant("bea", "");
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");

        // Act
        h.receive(h.peerPresence(NORTH, "BEA", "bea@north.example/z", ""));
        h.receive(h.peerPresence(NORTH, "Ben", "ben@north.example/desk", ""));
        h.receive(h.joinSubject(NORTH, "", START.minusSeconds(60)));

        // Assert
        assertEquals(List.of("Ben"), admittedNicknames(), "of the answer, only the occupant whose nickname is free in any case is admitted");
    }

    @Test
    public void testSameUserUnderTheSameNicknameInAnotherCaseIsAnUpdate() {
        // Arrange
        final String cy = h.acceptJoinFrom(WEST, "Cy");

        // Act
        h.receive(h.peerPresence(WEST, "CY", cy, "<status>Back</status>"));

        // Assert
        assertAll(
            () -> assertTrue(h.room.admitted.isEmpty(), "the same user under the same nickname in another case is not a second occupant: " + h.room.events),
            () -> assertEquals(1, h.room.updated.size(), "it is an update of that occupant: " + h.room.events));
    }
}
