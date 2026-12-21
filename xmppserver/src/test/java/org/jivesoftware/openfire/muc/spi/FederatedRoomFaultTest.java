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
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that a fault inside FMUC does not stop a room: an error thrown while one stanza is sent does not stop later
 * stanzas from being sent, and an exception while a federation is started does not stop a user's join or presence.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomFaultTest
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
    public void testLinkageErrorWhileSendingDoesNotStopLaterSends() {
        // Arrange: an outbox whose first send fails as a packet interceptor left behind by a plugin reload might.
        final List<Packet> sent = new ArrayList<>();
        final AtomicBoolean failNext = new AtomicBoolean(true);
        final FMUCOutbox outbox = stanza -> {
            if (failNext.getAndSet(false)) {
                throw new NoClassDefFoundError("a class of an unloaded plugin");
            }
            sent.add(stanza.createCopy());
        };
        final FMUCHandler handler = new FMUCHandler(h.room, outbox, h.clock, h.settings::get, Runnable::run);
        final MUCOccupant ada = h.addLocalOccupant("Ada", "");

        // Act
        assertDoesNotThrow(() -> handler.join(ada), "a failure to send must not reach the caller");
        handler.stopOutbound();

        // Assert
        assertAll(
            () -> assertEquals(1, sent.size(), "the stanza after the one that failed is sent: " + FMUCTestHarness.describe(sent)),
            () -> assertTrue(FMUCTestHarness.isEndNotice(sent.get(0)), "what is sent is the end notice of the stop: " + FMUCTestHarness.describe(sent)));
    }

    @Test
    public void testExceptionWhileStartingAFederationDoesNotReachTheCaller() {
        // Arrange
        final MUCOccupant ada = h.addLocalOccupant("Ada", "");
        h.room.entry(ada).presence = unreadablePresence();

        // Act, Assert
        assertAll(
            () -> assertDoesNotThrow(() -> h.handler.join(ada), "an FMUC fault must not stop a user's join (R8)"),
            () -> assertDoesNotThrow(() -> h.handler.propagate(new Presence(), ada), "an FMUC fault must not stop the room's broadcast of a presence"));
    }

    /**
     * A presence that cannot be read: the fake room's occupant answers getPresence with a copy of its presence, so an
     * occupant that holds this one throws from getPresence.
     */
    static Presence unreadablePresence() {
        return new Presence() {
            @Override
            public Presence createCopy() {
                throw new IllegalStateException("cannot read the presence");
            }
        };
    }
}
