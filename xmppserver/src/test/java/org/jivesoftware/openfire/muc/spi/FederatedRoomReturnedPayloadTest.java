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
import org.xmpp.packet.Message;
import org.xmpp.packet.PacketError;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that a stanza returned as an error with a condition of R55 is a failure also when the server that returned
 * it kept the original payload, 'fmuc' element included (RFC 6120 allows it), and so reaches the handler through
 * {@code process} rather than {@code processPeerError}.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomReturnedPayloadTest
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
    public void testMessageReturnedWithItsPayloadIsAFailure() {
        // Arrange
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.localSays(ada, "m1", "Hello");
        final Message sent = h.messagesTo(NORTH).get(0);
        final Message returned = sent.createCopy();
        returned.setType(Message.Type.error);
        returned.setFrom(sent.getTo());
        returned.setTo(sent.getFrom());
        returned.setError(PacketError.Condition.remote_server_not_found);

        // Act
        h.handler.process(returned);

        // Assert
        assertEquals(FMUCFederation.Phase.WAITING, h.handler.getOutboundFederation().getPhase(), "a message returned with its 'fmuc' element and remote-server-not-found is a failure: the joining room is Waiting");
    }
}
