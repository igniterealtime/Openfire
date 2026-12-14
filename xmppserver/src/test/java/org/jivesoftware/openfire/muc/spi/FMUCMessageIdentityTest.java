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
import org.mockito.MockedStatic;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mockStatic;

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

    /**
     * Counts how often the second key of a message is computed (a SHA-256 digest of its body) while an action runs.
     */
    private static int secondKeysComputedDuring(final Runnable action) {
        final AtomicInteger computed = new AtomicInteger();
        try (final MockedStatic<FMUCStanzas> ignored = mockStatic(FMUCStanzas.class, invocation -> {
            if (invocation.getMethod().getName().equals("fallbackKey")) {
                computed.incrementAndGet();
            }
            return invocation.callRealMethod();
        })) {
            action.run();
        }
        return computed.get();
    }

    @Test
    public void secondKeyIsComputedOnceForANewMessageAndNotAtAllWhenTheIdentityMatches() {
        // Arrange: the room knows Ben through NORTH, and its memory of messages is built.
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN.toString(), ""));
        h.receive(h.peerMessage(NORTH, "Ben", BEN.toString(), "m-0", "earlier", UUID.randomUUID().toString()));
        final String live = h.peerMessage(NORTH, "Ben", BEN.toString(), "m-1", "Hello", UUID.randomUUID().toString());
        final String history = h.peerHistory(NORTH, "Ben", BEN.toString(), "m-2", "Hello again", UUID.randomUUID().toString(), FMUCTestHarness.START.minusSeconds(60));

        // Act
        final int newLive = secondKeysComputedDuring(() -> h.receive(live));
        final int repeatedLive = secondKeysComputedDuring(() -> h.receive(live));
        final int newHistory = secondKeysComputedDuring(() -> h.handler.messageIdentity().acceptHistory(NORTH, List.of(FMUCTestHarness.message(history))));
        final int repeatedHistory = secondKeysComputedDuring(() -> h.handler.messageIdentity().acceptHistory(NORTH, List.of(FMUCTestHarness.message(history))));

        // Assert
        assertAll(
            () -> assertEquals(2, h.room.given.stream().filter(given -> "Hello".equals(given.message().getBody()) || "earlier".equals(given.message().getBody())).count(), "scenario: each live message is delivered once"),
            () -> assertEquals(1, newLive, "the second key of a new live message must be computed once, to look it up and to remember it"),
            () -> assertEquals(0, repeatedLive, "the second key of a live message whose identity the room remembers must not be computed"),
            () -> assertEquals(1, newHistory, "the second key of a new history message must be computed once, to look it up and to remember it"),
            () -> assertEquals(0, repeatedHistory, "the second key of a history message whose identity the room remembers must not be computed"));
    }

    private long delivered(final String body) {
        return h.room.given.stream().filter(given -> body.equals(given.message().getBody())).count();
    }

    @Test
    public void messagesWithTheSameSecondKeyAndDifferentIdentitiesAreBothDelivered() {
        // Arrange: Ben's client reuses its stanza 'id', so two different messages share nickname, 'id' and body.
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN.toString(), ""));

        // Act
        h.receive(h.peerMessage(NORTH, "Ben", BEN.toString(), "m-1", "Yes", UUID.randomUUID().toString()));
        h.receive(h.peerMessage(NORTH, "Ben", BEN.toString(), "m-1", "Yes", UUID.randomUUID().toString()));

        // Assert
        assertEquals(2, delivered("Yes"), "a message with an identity of its own that the room does not remember is new, whatever its second key");
    }

    @Test
    public void messageWithARememberedIdentityIsDroppedAsARepeat() {
        // Arrange
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN.toString(), ""));
        final String live = h.peerMessage(NORTH, "Ben", BEN.toString(), "m-1", "Yes", UUID.randomUUID().toString());

        // Act
        h.receive(live);
        h.receive(live);

        // Assert
        assertEquals(1, delivered("Yes"), "a message whose identity the room remembers is a repeat");
    }

    @Test
    public void messageWithoutIdentityIsDroppedAsARepeatByItsSecondKey() {
        // Arrange: a peer that follows only the published XEP sends no identity.
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN.toString(), ""));
        final String live = h.peerMessage(NORTH, "Ben", BEN.toString(), "m-1", "Yes", null);

        // Act
        h.receive(live);
        h.receive(live);

        // Assert
        assertEquals(1, delivered("Yes"), "a message without identity is recognised by its nickname, 'id' attribute and body");
    }

    @Test
    public void messageWithAnIdentityIsRecognisedByItsSecondKeyOnlyAgainstAMessageRememberedWithoutOne() {
        // Arrange: one message remembered without identity (as from history stored before a restart), one with.
        final FMUCMessageIdentity memory = h.handler.messageIdentity();
        memory.remember(null, message("Ben", "m-1", "Hello"), NORTH, BEN, h.now());
        memory.remember(UUID.randomUUID().toString(), message("Ben", "m-2", "Hello"), NORTH, BEN, h.now());

        // Act
        final FMUCState.Remembered withoutIdentity = memory.remembered(UUID.randomUUID().toString(), message("Ben", "m-1", "Hello"));
        final FMUCState.Remembered withOtherIdentity = memory.remembered(UUID.randomUUID().toString(), message("Ben", "m-2", "Hello"));
        final FMUCState.Remembered noIdentity = memory.remembered(null, message("Ben", "m-2", "Hello"));

        // Assert
        assertAll(
            () -> assertNotNull(withoutIdentity, "a message remembered without identity is recognised by its second key"),
            () -> assertNull(withOtherIdentity, "a message remembered with another identity is a different message"),
            () -> assertNotNull(noIdentity, "a message without identity is recognised by its second key"));
    }
}
