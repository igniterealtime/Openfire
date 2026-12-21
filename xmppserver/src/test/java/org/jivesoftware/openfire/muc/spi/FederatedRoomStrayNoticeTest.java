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

import java.util.UUID;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that a room answers the stanzas and pings of a room with which it is not federated with at most one end
 * notice in each initial retry interval (R48, R60), so that an answer of many stanzas that arrives after a federation
 * was given up is not answered stanza by stanza.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomStrayNoticeTest
{
    private static final String DEE = "dee@west.example/x";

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
        h.room.permittedNodes.add(WEST);
    }

    @Test
    public void testBurstOfStrayStanzasIsAnsweredWithOneEndNotice() {
        // Act
        for (int i = 0; i < 50; i++) {
            h.receive(h.peerMessage(WEST, "Dee", DEE, "m-" + i, "Message " + i, UUID.randomUUID().toString()));
        }
        h.handler.probeReceived(WEST);

        // Assert
        assertEquals(1, h.endNoticesTo(WEST).size(), "a burst of stray stanzas and a ping is answered with one end notice: " + FMUCTestHarness.describe(h.sent()));
    }

    @Test
    public void testAnotherEndNoticeFollowsOnceTheRetryIntervalHasPassed() {
        // Arrange
        h.receive(h.peerMessage(WEST, "Dee", DEE, "m-1", "Hello?", UUID.randomUUID().toString()));
        final int afterFirst = h.endNoticesTo(WEST).size();

        // Act
        h.clock.advance(h.settings.get().retryInitial());
        h.receive(h.peerMessage(WEST, "Dee", DEE, "m-2", "Hello again?", UUID.randomUUID().toString()));

        // Assert
        assertAll(
            () -> assertEquals(1, afterFirst, "the first stray stanza is answered with an end notice"),
            () -> assertEquals(2, h.endNoticesTo(WEST).size(), "a stray stanza after the initial retry interval is answered again, in case the first notice was lost"));
    }
}
