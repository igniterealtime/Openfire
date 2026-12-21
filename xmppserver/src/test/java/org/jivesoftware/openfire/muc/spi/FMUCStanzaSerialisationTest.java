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

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.config.Configurator;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.message;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.parse;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * Verifies that FMUC writes a stanza out as XML only when something reads the result: not to send it to a peer, and
 * not for a log line at a level that is switched off. Serialising a stanza is the costliest step that a room could
 * otherwise take for every stanza that it relays.
 *
 * @author Matthew Vivian
 */
public class FMUCStanzaSerialisationTest
{
    private static final String BEN = "ben@north.example/desk";
    private static final String HANDLER_LOGGER = FMUCHandler.class.getName();

    private FMUCTestHarness h;
    private Level levelBefore;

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
        levelBefore = org.apache.logging.log4j.LogManager.getLogger(HANDLER_LOGGER).getLevel();
        // TRACE is off, as it is unless an administrator switches it on; DEBUG is on, so that only the TRACE lines are
        // kept from serialising.
        Configurator.setLevel(HANDLER_LOGGER, Level.DEBUG);
    }

    @AfterEach
    public void restoreLevel() {
        Configurator.setLevel(HANDLER_LOGGER, levelBefore);
    }

    /**
     * A stanza that a room sends to a federated peer is handed to the server as it is: the room does not write it out
     * as XML on the way, under the lock of the room.
     */
    @Test
    public void testStanzaSentToAPeerIsNotSerialised() {
        // Arrange
        h.federateWithNorth();
        final FMUCFederation outbound = h.handler.getOutboundFederation();
        final Message stanza = spy(message("<message type='groupchat' from='" + ROOM + "/Ada' to='" + NORTH + "'><body>hello</body></message>"));

        // Act
        h.handler.sendVia(outbound, stanza);

        // Assert
        assertEquals(1, h.messagesTo(NORTH).size(), "scenario: the stanza must be sent to the peer");
        verify(stanza, never().description("a stanza sent to a peer must not be written out as XML on the way")).toXML();
    }

    /**
     * The room broadcasts what an occupant known through another node says, and FMUC does not send it on a second
     * time. The line that records that is at TRACE, so with TRACE off the stanza is not written out as XML for it.
     */
    @Test
    public void testBroadcastOfARemoteOccupantIsNotSerialisedWithTraceOff() {
        // Arrange
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        final MUCOccupant ben = h.room.getOccupants().stream().filter(occupant -> NORTH.equals(occupant.getFmucNode())).findFirst().orElse(null);
        assertNotNull(ben, "scenario: the room must know Ben through NORTH");
        final Message broadcast = spy(message("<message type='groupchat' from='" + ROOM + "/Ben' to='" + ROOM + "'><body>hello</body></message>"));

        // Act
        h.handler.propagate(broadcast, ben);

        // Assert
        assertEquals(List.of(), h.sent(), "scenario: nothing is sent for the broadcast of an occupant known through another node");
        verify(broadcast, never().description("the broadcast of a remote occupant must not be written out as XML with TRACE off")).toXML();
    }

    /**
     * A message that a node sends twice is dropped the second time. The line that records that is at TRACE, so with
     * TRACE off the message is not written out as XML for it.
     */
    @Test
    public void testDuplicateLiveMessageIsNotSerialisedWithTraceOff() {
        // Arrange
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        final String xml = h.peerMessage(NORTH, "Ben", BEN, "m1", "hello", UUID.randomUUID().toString());
        h.receive(xml);
        final Packet again = spy(parse(xml));

        // Act
        h.handler.process(again);

        // Assert
        assertAll(
            () -> assertEquals(1, h.room.given.size(), "scenario: the message is delivered once"),
            () -> verify(again, never().description("a duplicate live message must not be written out as XML with TRACE off")).toXML());
    }

    /**
     * A history message that the room already holds is dropped. The line that records that is at TRACE, so with TRACE
     * off the message is not written out as XML for it.
     */
    @Test
    public void testDuplicateHistoryMessageIsNotSerialisedWithTraceOff() {
        // Arrange
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        final String xml = h.peerHistory(NORTH, "Ben", BEN, "m1", "hello", UUID.randomUUID().toString(), FMUCTestHarness.START.minusSeconds(60));
        h.handler.messageIdentity().acceptHistory(NORTH, List.of(message(xml)));
        final Message again = spy(message(xml));

        // Act
        h.handler.messageIdentity().acceptHistory(NORTH, List.of(again));

        // Assert
        verify(again, never().description("a duplicate history message must not be written out as XML with TRACE off")).toXML();
    }

    /**
     * A stanza that a peer sends and the room drops is logged at DEBUG, and at WARN at most once a minute for each
     * sending domain. With DEBUG off, a drop within that minute is logged nowhere, so neither its description nor the
     * stanza is formatted.
     */
    @Test
    public void testDropThatIsLoggedNowhereIsNotFormatted() {
        // Arrange: DEBUG is off, and the sending domain was warned about a moment ago.
        Configurator.setLevel(HANDLER_LOGGER, Level.INFO);
        final JID sender = new JID("orchard@rooms.drop-" + UUID.randomUUID() + ".example/Ben");
        h.handler.dropped(sender, null, "Dropping a first stanza from '{}'.", sender);
        final AtomicInteger formatted = new AtomicInteger();
        final Object reason = new Object() {
            @Override
            public String toString() {
                formatted.incrementAndGet();
                return "a reason";
            }
        };
        final Message stanza = spy(message("<message type='groupchat' from='" + sender + "' to='" + ROOM + "'><body>hello</body></message>"));

        // Act
        final List<String> warnings = FMUCTestHarness.warningsLoggedDuring(() -> h.handler.dropped(sender, stanza, "Dropping a stanza from '{}': {}.", sender, reason));

        // Assert
        assertAll(
            () -> assertEquals(List.of(), warnings, "scenario: a second drop from the same domain within a minute is not warned about"),
            () -> assertEquals(0, formatted.get(), "the description of a drop that is logged nowhere must not be formatted"),
            () -> verify(stanza, never().description("a stanza whose drop is logged nowhere must not be written out as XML")).toXML());
    }
}
