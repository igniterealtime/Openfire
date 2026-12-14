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
import org.xmpp.packet.PacketError;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.EAST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that a room whose outbound peer was changed, and whose handler is reached by a user's presence or a retry
 * before it is told of the change, ends the federation with the old peer as a change of the outbound peer ends it
 * (R51) rather than forgetting it.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomOutboundChangeTest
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

    @Test
    public void testPresenceAfterAnUntoldChangeOfPeerEndsTheOldFederation() {
        // Arrange
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.forget();
        h.room.outboundPeer = EAST;

        // Act
        h.localUpdates(ada, "<show>away</show>");

        // Assert
        assertAll(
            () -> assertEquals(1, h.endNoticesTo(NORTH).size(), "the old peer is sent an end notice: " + FMUCTestHarness.describe(h.sent())),
            () -> assertTrue(h.room.nicknamesThrough(NORTH).isEmpty(), "the occupants known through the old peer are removed"),
            () -> assertEquals(1, h.joinRequestsTo(EAST).size(), "the room asks to join the new peer: " + FMUCTestHarness.describe(h.sent())),
            () -> assertEquals(EAST, h.handler.getOutboundFederation().getPeer(), "the outbound federation is with the new peer"));
    }

    @Test
    public void testRetryAfterAnUntoldChangeOfPeerEndsTheOldFederation() {
        // Arrange
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.localSays(ada, "m1", "Hello");
        h.returnUndelivered(h.messagesTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
        h.forget();
        h.room.outboundPeer = EAST;

        // Act
        h.elapse(h.settings.get().retryInitial().plusSeconds(1));

        // Assert
        assertAll(
            () -> assertEquals(1, h.endNoticesTo(NORTH).size(), "the old peer is sent an end notice: " + FMUCTestHarness.describe(h.sent())),
            () -> assertTrue(h.joinRequestsTo(NORTH).isEmpty(), "no join request goes to the old peer: " + FMUCTestHarness.describe(h.sent())),
            () -> assertTrue(h.room.nicknamesThrough(NORTH).isEmpty(), "the occupants known through the old peer, kept after the failure, are removed"),
            () -> assertEquals(1, h.joinRequestsTo(EAST).size(), "the room asks to join the new peer: " + FMUCTestHarness.describe(h.sent())));
    }
}
