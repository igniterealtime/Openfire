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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.IQ;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.FMUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that a room for which FMUC is off answers an IQ request that carries an 'fmuc' element (R1) without
 * starting the thread that sends FMUC stanzas, which would otherwise stay idle until the service stops.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomDisabledIqTest
{
    private static final String SEND_THREAD_PREFIX = FMUCSendExecutor.THREAD_NAME_PREFIX;

    private FMUCTestHarness h;
    private final List<Packet> sent = new ArrayList<>();
    private FMUCHandler handler;
    private final FMUCSendExecutor executor = new FMUCSendExecutor("conference");

    @BeforeAll
    public static void startServer() throws Exception {
        FMUCTestHarness.startServer();
    }

    @AfterAll
    public static void stopServer() {
        FMUCTestHarness.stopServer();
    }

    @BeforeEach
    public void createHandlerOnTheRealSendExecutor() {
        // Any send thread that an earlier test started is stopped, so that only this test can start one.
        executor.shutdown();
        h = new FMUCTestHarness();
        handler = new FMUCHandler(h.room, sent::add, h.clock, h.settings::get, executor);
    }

    @AfterEach
    public void restore() {
        FMUCTestHarness.setFmucEnabledForServer(true);
        h.room.federationEnabled = true;
        executor.shutdown();
    }

    private static List<String> sendThreads() {
        return Thread.getAllStackTraces().keySet().stream()
            .filter(Thread::isAlive)
            .map(Thread::getName)
            .filter(name -> name.startsWith(SEND_THREAD_PREFIX))
            .collect(Collectors.toList());
    }

    private void assertAnsweredWithoutASendThread(String why) {
        // Act
        handler.process(FMUCTestHarness.parse("<iq type='get' id='iq-1' from='" + WEST + "/Cy' to='" + ROOM + "/Ada'><vCard xmlns='vcard-temp'/><fmuc xmlns='" + FMUC_NS + "' from='cy@west.example/phone'/></iq>"));

        // Assert
        assertEquals(1, sent.size(), why + ": the IQ request is answered, once, before process returns: " + FMUCTestHarness.describe(sent));
        final Packet answer = sent.get(0);
        assertAll(
            () -> assertTrue(answer instanceof IQ && ((IQ) answer).getType() == IQ.Type.error, why + ": the answer is an IQ error"),
            () -> assertEquals(PacketError.Condition.service_unavailable, answer.getError().getCondition(), why + ": the condition is 'service-unavailable'"),
            () -> assertEquals("iq-1", answer.getID(), why + ": the answer carries the id of the request"),
            () -> assertTrue(sendThreads().isEmpty(), why + ": no thread for sending FMUC stanzas is started: " + sendThreads()));
    }

    @Test
    @Tag("fmuc-R1")
    public void testIqRequestWithFmucOffForTheServerStartsNoSendThread() {
        // Arrange
        FMUCTestHarness.setFmucEnabledForServer(false);
        assertTrue(sendThreads().isEmpty(), "scenario: no send thread may be running: " + sendThreads());

        assertAnsweredWithoutASendThread("FMUC is off for the server");
    }

    @Test
    @Tag("fmuc-R1")
    public void testIqRequestWithFmucOffForTheRoomStartsNoSendThread() {
        // Arrange
        h.room.federationEnabled = false;
        assertTrue(sendThreads().isEmpty(), "scenario: no send thread may be running: " + sendThreads());

        assertAnsweredWithoutASendThread("FMUC is off for the room");
    }
}
