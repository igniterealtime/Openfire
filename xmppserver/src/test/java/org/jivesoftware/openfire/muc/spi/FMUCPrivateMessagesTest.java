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
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;

import java.util.List;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.EAST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.fmucAttribute;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the part of FMUC that sends, routes and returns private messages between nodes (R30, R31), called directly
 * rather than through the entry points of {@link FMUCHandler}.
 *
 * @author Matthew Vivian
 */
public class FMUCPrivateMessagesTest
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
    public void privateMessageToAnOccupantOfAnotherNodeIsRelayed() {
        // Arrange: Cy is known through WEST and Eve through EAST, both of which joined the room.
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        h.acceptJoinFrom(EAST, "Eve");
        final Message message = FMUCTestHarness.message("<message type='chat' id='pm-1' from='" + WEST + "/Cy' to='" + ROOM + "/Eve'><body>A word in private</body>" + h.fmucElement(cy) + "</message>");

        // Act
        h.handler.privateMessages().routePrivateMessage(WEST, message, FMUCStanzas.parse(message, h.now()));

        // Assert
        final List<Packet> sent = h.sent();
        assertEquals(1, sent.size(), "a private message for an occupant known through another node is relayed to that node, and to no other: " + describe(sent));
        assertAll(
            () -> assertEquals(new JID(EAST + "/Eve"), sent.get(0).getTo(), "it goes to the recipient's nickname in the room of the node it is known through"),
            () -> assertEquals(new JID(ROOM + "/Cy"), sent.get(0).getFrom(), "it comes from the sender's occupant address in the local room"),
            () -> assertEquals(cy, fmucAttribute(sent.get(0), "from"), "'fmuc from' is the sender's real address"),
            () -> assertTrue(h.room.privateDeliveries.isEmpty(), "it is not delivered locally"));
    }
}
