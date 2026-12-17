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

import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @Test
    public void testEachRoomsEndNoticeIntervalIsThatOfItsOwnPeer() {
        // Arrange: WEST waits thirty seconds before it retries; NORTH has the default of five.
        h.room.permittedNodes.add(FMUCTestHarness.NORTH);
        h.peerSettings.put(WEST.getDomain(), new FMUCSettings(Duration.ofSeconds(30), Duration.ofSeconds(30), Duration.ofMinutes(1),
            Duration.ofSeconds(5), Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofSeconds(10)));
        h.receive(h.peerMessage(WEST, "Dee", DEE, "m-1", "Hello?", UUID.randomUUID().toString()));

        // Act: after six seconds NORTH sends a stray stanza, and then WEST sends another.
        h.clock.advance(Duration.ofSeconds(6));
        h.receive(h.peerMessage(FMUCTestHarness.NORTH, "Ben", "ben@north.example/desk", "m-2", "Hello?", UUID.randomUUID().toString()));
        h.receive(h.peerMessage(WEST, "Dee", DEE, "m-3", "Hello again?", UUID.randomUUID().toString()));

        // Assert
        assertAll(
            () -> assertEquals(1, h.endNoticesTo(FMUCTestHarness.NORTH).size(), "NORTH is answered with an end notice"),
            () -> assertEquals(1, h.endNoticesTo(WEST).size(), "WEST is not answered again before its own retry interval has passed, whatever the interval of another peer: " + FMUCTestHarness.describe(h.sent())));
    }

    /**
     * An end notice that the sender refuses, because too many stanzas wait for the peer's server, was not sent: the
     * next stray stanza from that room is answered with one, also within the initial retry interval.
     */
    @Test
    public void testEndNoticeThatTheSenderRefusedIsSentOnTheNextStrayStanza() {
        // Arrange: the answer to a join request of WEST fills what the sender holds for WEST's server, without a
        // stanza of it being refused.
        h = new FMUCTestHarness(2, 2);
        for (int i = 0; i < 3; i++) {
            h.addLocalOccupant("Local" + i, "");
        }
        h.room.permittedNodes.add(WEST);
        final JID pier = new JID("pier@" + WEST.getDomain());
        h.room.permittedNodes.add(pier);
        h.receive(h.joinRequest(WEST, "Wes", "wes@west.example/phone"));
        assertTrue(h.transmitter.backlog(WEST.getDomain()).isFull() && h.transmitter.backlog(WEST.getDomain()).refused() == 0,
            "scenario: the sender must hold as many stanzas for WEST's server as it may, and have refused none: " + h.transmitter.backlog(WEST.getDomain()));
        h.receive(h.peerMessage(pier, "Dee", DEE, "m-1", "Hello?", UUID.randomUUID().toString()));
        final long refusedNotices = h.transmitter.backlog(WEST.getDomain()).refused();

        // Act: WEST's server confirms what was written, so that the sender empties, and pier sends again.
        for (int i = 0; i < 10 && h.transmitter.backlog(WEST.getDomain()).queued() > 0; i++) {
            final List<IQ> pings = h.sent().stream()
                .filter(stanza -> stanza instanceof IQ && stanza.getID() != null && stanza.getID().startsWith(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX))
                .map(IQ.class::cast).collect(Collectors.toList());
            h.transmitter.confirm(IQ.createResultIQ(pings.get(pings.size() - 1)));
        }
        h.receive(h.peerMessage(pier, "Dee", DEE, "m-2", "Hello again?", UUID.randomUUID().toString()));

        // Assert
        assertAll(
            () -> assertEquals(1, refusedNotices, "scenario: the sender must have refused the first end notice to pier"),
            () -> assertEquals(1, h.endNoticesTo(pier).size(), "the end notice that the sender refused must be sent in answer to the next stray stanza: " + FMUCTestHarness.describe(h.sent())));
    }
}
