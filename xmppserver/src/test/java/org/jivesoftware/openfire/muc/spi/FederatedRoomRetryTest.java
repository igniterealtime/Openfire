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

import java.time.Duration;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.refusal;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that a joining room keeps a retry scheduled when a join request cannot be built, so that one failure does
 * not stop it joining for good, and that a room for which FMUC is switched off without its handler being told keeps
 * no deadline.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomRetryTest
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

    @Test
    public void testRetryThatCannotBuildItsRequestStaysScheduled() {
        // Arrange
        final MUCOccupant ada = h.localJoins("Ada");
        h.receive(refusal(NORTH, "No."));
        h.room.entry(ada).presence = FederatedRoomFaultTest.unreadablePresence();
        assertThrows(IllegalStateException.class, ada::getPresence, "scenario: the occupant's presence must not be readable");

        // Act
        h.elapse(h.settings.get().retryInitial().plusSeconds(2));

        // Assert
        final FMUCFederation outbound = h.handler.getOutboundFederation();
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.WAITING, outbound.getPhase(), "a retry that could not be sent leaves the room Waiting"),
            () -> assertNotNull(outbound.getNextAttempt(), "a retry that could not be sent must leave the next attempt scheduled"),
            () -> assertTrue(h.handler.hasDeadlines(), "the room must stay registered with the ticker"));
    }

    @Test
    public void testRoomSwitchedOffWithoutBeingToldEndsItsFederationAndKeepsNoDeadline() {
        // Arrange
        h.localJoins("Ada");
        h.receive(refusal(NORTH, "No."));
        h.room.federationEnabled = false;
        h.forget();

        // Act
        h.elapse(Duration.ofSeconds(1));
        final int sentByTheSwitchOff = h.sent().size();
        h.elapse(Duration.ofSeconds(30));

        // Assert
        assertAll(
            () -> assertTrue(!h.handler.hasDeadlines(), "a room for which FMUC is off keeps no deadline, so that no timer runs for it"),
            () -> assertEquals(1, h.endNoticesTo(NORTH).size(), "a switch-off ends the federation that awaits its retry with an end notice (R51): " + FMUCTestHarness.describe(h.sent())),
            () -> assertEquals(sentByTheSwitchOff, h.sent().size(), "after the switch-off the room sends nothing more: " + FMUCTestHarness.describe(h.sent())));
    }
}
