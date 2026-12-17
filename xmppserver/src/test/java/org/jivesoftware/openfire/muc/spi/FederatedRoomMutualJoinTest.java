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

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.refusal;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that a room refuses a join request from the room that it is configured to join while it is itself joining
 * that room or waiting to join it again (R2, R4), so that two rooms configured to join each other are each told so
 * instead of taking each other's request for part of an answer.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomMutualJoinTest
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
        h.room.outboundPeer = NORTH;
        h.room.permittedNodes.add(NORTH);
    }

    @Test
    public void testJoinRequestFromTheOutboundPeerIsRefusedWhileJoining() {
        // Arrange
        h.localJoins("Ada");
        h.forget();

        // Act
        h.receive(h.joinRequest(NORTH, "Ben", BEN));

        // Assert
        assertAll(
            () -> assertEquals(1, h.presencesTo(NORTH).stream().filter(FMUCTestHarness::isRefusal).count(), "the request is refused: " + FMUCTestHarness.describe(h.sent())),
            () -> assertEquals(FMUCFederation.Phase.JOINING, h.handler.getOutboundFederation().getPhase(), "the room's own join goes on"),
            () -> assertTrue(h.room.admitted.isEmpty(), "the request's occupant is not admitted"));
    }

    @Test
    public void testJoinRequestFromTheOutboundPeerIsRefusedWhileWaiting() {
        // Arrange
        h.localJoins("Ada");
        h.receive(refusal(NORTH, "No."));
        h.forget();

        // Act
        h.receive(h.joinRequest(NORTH, "Ben", BEN));

        // Assert
        assertEquals(1, h.presencesTo(NORTH).stream().filter(FMUCTestHarness::isRefusal).count(), "the request is refused while the room waits to join again: " + FMUCTestHarness.describe(h.sent()));
    }
}
