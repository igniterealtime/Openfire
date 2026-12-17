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

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the subject with which a joined room completes a join is shown to the joining room's occupants only
 * when it differs from the subject that the room shows (R34, R61): a join that re-establishes a federation must not
 * show, log or announce a subject change that did not happen.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomJoinSubjectTest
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

    /**
     * The room under test shows a subject and has a user, and is about to join NORTH.
     */
    private void roomShows(String subject) {
        h.room.outboundPeer = NORTH;
        h.room.subject = FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada'><subject>" + subject + "</subject></message>");
        h.room.subjectTime = START.minusSeconds(600);
        h.localJoins("Ada");
    }

    @Test
    public void testJoinSubjectThatTheRoomAlreadyShowsIsNotShownAgain() {
        // Arrange
        roomShows("Site link trials");

        // Act
        h.receive(h.joinSubject(NORTH, "Site link trials", START.minusSeconds(900)));

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "the subject completes the join all the same"),
            () -> assertTrue(h.room.appliedSubjects.isEmpty(), "a subject that the room already shows is not applied again, so it is not broadcast, logged or announced: " + h.room.events));
    }

    @Test
    public void testJoinSubjectThatDiffersIsShown() {
        // Arrange
        roomShows("Site link trials");

        // Act
        h.receive(h.joinSubject(NORTH, "Site link trials, week 2", START.minusSeconds(900)));

        // Assert
        assertEquals(1, h.room.appliedSubjects.size(), "a subject that differs from the one the room shows is adopted and shown: " + h.room.events);
        assertEquals("Site link trials, week 2", h.room.appliedSubjects.get(0).subject().getSubject(), "the subject adopted is that of the joined room");
    }
}
