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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.Presence;

import java.time.Duration;
import java.util.List;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that a room whose federations are still held when the ticker finds FMUC switched off (the ticker reached the
 * room before the listener of the switch did) ends them as a switch-off does: the peers are told (R51), and no state or
 * deadline is left (R1).
 *
 * @author Matthew Vivian
 */
public class FederatedRoomSwitchOffTest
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

    @AfterEach
    public void switchBackOn() {
        FMUCTestHarness.setFmucEnabledForServer(true);
    }

    @Test
    public void testTickThatFindsTheServerSwitchedOffTellsEveryPeer() {
        // Arrange
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.acceptJoinFrom(WEST, "Cy");
        h.forget();
        FMUCTestHarness.setFmucEnabledForServer(false);

        // Act
        h.elapse(Duration.ofSeconds(1));
        final List<Presence> toNorth = h.presencesTo(NORTH);

        // Assert
        assertAll(
            () -> assertEquals(1, h.endNoticesTo(NORTH).size(), "the joined room is sent an end notice: " + FMUCTestHarness.describe(h.sent())),
            () -> assertEquals(1, h.endNoticesTo(WEST).size(), "the joining room is sent an end notice: " + FMUCTestHarness.describe(h.sent())),
            () -> assertTrue(toNorth.size() >= 2 && toNorth.get(0).getType() == Presence.Type.unavailable, "the joined room is first sent the leave of each contributed occupant: " + FMUCTestHarness.describe(toNorth)),
            () -> assertTrue(h.room.nicknamesThrough(NORTH).isEmpty() && h.room.nicknamesThrough(WEST).isEmpty(), "the occupants known through the peers are removed"),
            () -> assertFalse(h.handler.hasDeadlines(), "no deadline is left, so that no timer runs for the room"));
    }

    @Test
    public void testTickOfARoomWithoutFederationsSendsNothingWhenSwitchedOff() {
        // Arrange
        h.localJoins("Ada");
        h.forget();
        FMUCTestHarness.setFmucEnabledForServer(false);

        // Act
        h.elapse(Duration.ofSeconds(5));

        // Assert
        assertTrue(h.sent().isEmpty(), "a room that holds no federation sends nothing when FMUC is off: " + FMUCTestHarness.describe(h.sent()));
    }
}
