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

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that a groupchat message with neither body nor subject (a chat state notification, a marker), which is not
 * one of the forms of the FMUC wire format and which a peer would drop as malformed, is not sent to federated rooms;
 * and that a message with a body still is.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomBodylessMessageTest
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
    public void testChatStateIsNotSentToAFederatedRoom() {
        // Arrange
        final MUCOccupant ada = h.federateWithNorth();

        // Act
        h.handler.propagate(FMUCTestHarness.message("<message type='groupchat' from='" + ada.getOccupantJID() + "' to='" + ROOM + "' id='cs-1'>"
            + "<composing xmlns='http://jabber.org/protocol/chatstates'/></message>"), ada);

        // Assert
        assertTrue(h.sentTo(NORTH).isEmpty(), "a groupchat message without body or subject is not sent to a federated room: " + describe(h.sentTo(NORTH)));
    }

    @Test
    public void testMessageWithABodyIsStillSent() {
        // Arrange
        final MUCOccupant ada = h.federateWithNorth();

        // Act
        h.localSays(ada, "m-1", "Hello");

        // Assert
        assertEquals(1, h.messagesTo(NORTH).size(), "a groupchat message with a body is sent to the federated room: " + describe(h.sentTo(NORTH)));
    }
}
