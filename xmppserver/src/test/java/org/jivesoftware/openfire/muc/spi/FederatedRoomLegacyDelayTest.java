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
import org.xmpp.packet.Message;

import java.time.Instant;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.FMUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Verifies that the time of a delayed-delivery element is read also in the legacy form (XEP-0091,
 * CCYYMMDDThh:mm:ss in UTC) that the examples of XEP-0289 use, so that history sent that way keeps its original time.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomLegacyDelayTest
{
    private static final Instant SAID_AT = Instant.parse("2012-04-19T16:00:44Z");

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

    private static Message withDelay(String delay) {
        return FMUCTestHarness.message("<message type='groupchat' from='" + NORTH + "/Ben' to='" + ROOM + "' id='m-1'><body>Hello</body>" + delay + "</message>");
    }

    @Test
    public void testLegacyFormOfTheTimeIsRead() {
        assertAll(
            () -> assertEquals(SAID_AT, FMUCStanzas.delayStamp(withDelay("<x xmlns='urn:xmpp:delay' stamp='20120419T16:00:44'/>")), "the legacy element of the XEP's examples, with the legacy form of the time, must be read"),
            () -> assertEquals(SAID_AT, FMUCStanzas.delayStamp(withDelay("<delay xmlns='urn:xmpp:delay' stamp='20120419T16:00:44'/>")), "the legacy form of the time must be read in a delay element as well"),
            () -> assertEquals(SAID_AT, FMUCStanzas.delayStamp(withDelay("<delay xmlns='urn:xmpp:delay' stamp='2012-04-19T16:00:44Z'/>")), "the XEP-0082 form is still read"),
            () -> assertNull(FMUCStanzas.delayStamp(withDelay("<delay xmlns='urn:xmpp:delay' stamp='yesterday'/>")), "a time that cannot be read is absent"));
    }

    @Test
    public void testHistoryWithTheLegacyFormKeepsItsOriginalTime() {
        // Arrange
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");

        // Act
        h.receive("<message type='groupchat' from='" + NORTH + "/Ben' to='" + ROOM + "' id='m-1'><body>Said long ago</body>"
            + "<x xmlns='urn:xmpp:delay' from='" + NORTH + "' stamp='20120419T16:00:44'/>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk'/></message>");
        h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

        // Assert
        assertEquals(1, h.room.given.size(), "scenario: the history message must be given to the room: " + h.room.events);
        assertEquals(SAID_AT, FMUCStanzas.delayStamp(h.room.given.get(0).message()), "a history message whose time is in the legacy form keeps its original time, rather than the time of receipt");
    }
}
