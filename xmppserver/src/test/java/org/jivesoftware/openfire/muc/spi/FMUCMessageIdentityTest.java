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

import java.util.UUID;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Verifies the part of FMUC that remembers the messages a room accepted and recognises them again (R28), called
 * directly rather than through the entry points of {@link FMUCHandler}.
 *
 * @author Matthew Vivian
 */
public class FMUCMessageIdentityTest
{
    private static final JID BEN = new JID("ben@north.example/x");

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

    private static Message message(String nickname, String id, String body) {
        return FMUCTestHarness.message("<message type='groupchat' id='" + id + "' from='" + ROOM + "/" + nickname + "' to='" + ROOM + "'><body>" + body + "</body></message>");
    }

    @Test
    public void sameMessageByEitherKeyIsRecognised() {
        // Arrange: the room accepted Ben's message from NORTH with an identity.
        final String identity = UUID.randomUUID().toString();
        final FMUCMessageIdentity memory = h.handler.messageIdentity();
        memory.remember(identity, message("Ben", "m-1", "Hello"), NORTH, BEN, h.now());

        // Act
        final FMUCState.Remembered byIdentity = memory.remembered(identity, message("Ben", "m-2", "Hello, edited elsewhere"));
        final FMUCState.Remembered bySecondKey = memory.remembered(null, message("Ben", "m-1", "Hello"));
        final FMUCState.Remembered other = memory.remembered(UUID.randomUUID().toString(), message("Ben", "m-1", "Hello again"));

        // Assert
        assertAll(
            () -> assertNotNull(byIdentity, "a message whose 'origin_id' matches a remembered one is recognised, whatever its other keys"),
            () -> assertNotNull(bySecondKey, "a message without 'origin_id' is recognised by its author's nickname, its 'id' attribute and its body together"),
            () -> assertNull(other, "a message that matches neither key is new"));
    }
}
