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

import org.dom4j.Element;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.Message;

import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.DELAY_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.FMUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.MUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.stamp;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that, after a restart, the room still knows when it accepted a message that it merged from another node:
 * a message reloaded from the conversation log carries its original time first and the time it was logged last, and
 * 'since' in a join request (R35) is compared with the latter.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomReloadedHistoryTest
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
    public void testSinceIsComparedWithTheTimeAReloadedMergedMessageWasAccepted() {
        // Arrange: as MUCRoomHistory.parseHistoricMessage rebuilds a merged message from the conversation log: the
        // delay of the logged stanza (its original time), then the one that the reload adds (the time it was logged).
        final Instant original = START.minusSeconds(3900);
        final Instant accepted = START.minusSeconds(300);
        h.room.store(FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Eve' id='m-old'><body>Said long ago, merged lately</body>"
            + "<delay xmlns='" + DELAY_NS + "' from='" + ROOM + "' stamp='" + stamp(original) + "'/>"
            + "<delay xmlns='" + DELAY_NS + "' from='" + ROOM + "' stamp='" + stamp(accepted) + "'/></message>"));
        h.room.permittedNodes.add(WEST);

        // Act
        h.receive("<presence from='" + WEST + "/Dee' to='" + ROOM + "/Dee'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='dee@west.example/tablet' initial='true' sync_stamp='" + stamp(h.now()) + "'/>"
            + "<x xmlns='" + MUC_NS + "'><history since='" + stamp(accepted.minusSeconds(60)) + "'/></x>"
            + FMUCTestHarness.item("participant", "none", "dee@west.example/tablet") + "</presence>");

        // Assert
        final List<Message> history = h.messagesTo(WEST).stream().filter(message -> message.getBody() != null).collect(Collectors.toList());
        assertEquals(1, history.size(), "a merged message that the room accepted after 'since' is sent, although its original time is earlier: " + describe(h.sentTo(WEST)));
        final Element delay = history.get(0).getChildElement("delay", DELAY_NS);
        assertEquals(original, Instant.parse(delay.attributeValue("stamp")), "it is sent with its original time");
    }
}
