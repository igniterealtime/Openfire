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

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.STRANGER;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the part of FMUC that decides which rooms may federate with a room and what a peer may claim (R3, R42 to
 * R49), called directly rather than through the entry points of {@link FMUCHandler}.
 *
 * @author Matthew Vivian
 */
public class FMUCPeerPolicyTest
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

    @Test
    public void roomNotOnThePermittedListIsRefused() {
        // Arrange: WEST is permitted to join the room; STRANGER is not.
        h.room.permittedNodes.add(WEST);
        final FMUCPeerPolicy policy = h.handler.peerPolicy();

        // Act
        final String strangerRefusal = policy.refusalReason(STRANGER);
        final String westRefusal = policy.refusalReason(WEST);

        // Assert
        assertAll(
            () -> assertFalse(policy.isPermitted(STRANGER), "a room that is not on the permitted list is not permitted"),
            () -> assertEquals("This room does not permit " + STRANGER + " to join it.", strangerRefusal, "a room that is not on the permitted list is refused, with a reason that names it"),
            () -> assertTrue(policy.isPermitted(WEST), "a room on the permitted list is permitted"),
            () -> assertNull(westRefusal, "a room on the permitted list may join"));
    }
}
