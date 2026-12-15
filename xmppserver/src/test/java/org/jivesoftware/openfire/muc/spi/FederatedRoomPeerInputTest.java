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

import java.time.Instant;
import java.util.UUID;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.FMUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.MUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies how {@link FMUCHandler} and {@link FMUCStanzas} treat values that another node supplies and that cannot be
 * trusted: a history request whose time cannot be read, and the text of a refusal.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomPeerInputTest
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

    private static String joinRequestWithSince(String since) {
        return "<presence from='" + WEST + "/Dee' to='" + ROOM + "/Dee'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='dee@west.example/tablet' initial='true'/>"
            + "<x xmlns='" + MUC_NS + "'><history since='" + since + "' maxstanzas='5'/></x></presence>";
    }

    @Test
    public void testHistoryRequestWhoseTimeCannotBeReadAsksForHistoryWithoutATime() {
        final FMUCStanzas.Parsed parsed = FMUCStanzas.parse(FMUCTestHarness.parse(joinRequestWithSince("not a time")), Instant.now());

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.JOIN_REQUEST, parsed.kind(), "a join request whose history time cannot be read is still a join request"),
            () -> assertNotNull(parsed.history(), "the history element is still read"),
            () -> assertNull(parsed.history().getSince(), "a 'since' value that cannot be read is left out"),
            () -> assertEquals(5, parsed.history().getMaxStanzas(), "the other limits of the history element are kept"));
    }

    @Test
    public void testHistoryRequestWithAReadableTimeKeepsIt() {
        final FMUCStanzas.Parsed parsed = FMUCStanzas.parse(FMUCTestHarness.parse(joinRequestWithSince("2026-11-28T09:58:02Z")), Instant.now());

        assertEquals(Instant.parse("2026-11-28T09:58:02Z"), parsed.history().getSince().toInstant(), "a 'since' value that can be read is kept");
    }

    @Test
    public void testUnpermittedJoinRequestWithAnUnreadableTimeIsRefused() {
        h.receive(joinRequestWithSince("not a time"));

        assertAll(
            () -> assertEquals(1, h.sentTo(WEST).size(), "a room that is not permitted is sent one refusal: " + FMUCTestHarness.describe(h.sent())),
            () -> assertTrue(FMUCTestHarness.isRefusal(h.sentTo(WEST).get(0)), "the answer is a refusal"));
    }

    @Test
    public void testRefusalTextIsKeptInFullAndOnOneLine() {
        // Arrange
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");
        final String text = "Refused.\nINFO forged log line\r\n" + "x".repeat(1000);

        // Act
        h.receive(FMUCTestHarness.refusal(NORTH, text));

        // Assert
        final String cause = h.handler.getOutboundFederation().getLastCause().toString();
        assertAll(
            () -> assertFalse(cause.contains("\n") || cause.contains("\r"), "the reason that a peer gave must not bring line breaks into the log or the admin console: " + cause),
            () -> assertTrue(cause.contains("x".repeat(1000)), "the reason that a peer gave is kept in full: " + cause.length() + " characters"),
            () -> assertTrue(cause.contains("Refused."), "the start of the reason is kept: " + cause));
    }

    @Test
    public void testHistoryOfAnAnswerToARoomThatKeepsNoneDoesNotFailTheJoin() {
        // Arrange
        h.room.historyLimit = 0;
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");

        // Act
        h.receive(h.peerHistory(NORTH, "Ben", "ben@north.example/desk", "old-1", "Said earlier", UUID.randomUUID().toString(), START.minusSeconds(600)));
        h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

        // Assert
        assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "a room that keeps no history drops the answer's history and completes the join");
    }

    @Test
    public void testHistoryOfAnAnswerToARoomThatKeepsAllIsStillLimited() {
        // Arrange
        h.room.historyLimit = Integer.MAX_VALUE;
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");

        // Act
        for (int i = 0; i <= FMUCLimits.HISTORY_IN_ANSWER.property().getDefaultValue(); i++) {
            h.receive(h.peerHistory(NORTH, "Ben", "ben@north.example/desk", "old-" + i, "history " + i, UUID.randomUUID().toString(), START.minusSeconds(7200 - i)));
        }
        h.receive(h.joinSubject(NORTH, "", START.minusSeconds(9000)));

        // Assert
        final java.util.List<String> given = h.room.given.stream().map(g -> g.message().getBody()).collect(java.util.stream.Collectors.toList());
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "history beyond the cap does not fail the join (R79)"),
            () -> assertEquals(FMUCLimits.HISTORY_IN_ANSWER.property().getDefaultValue(), given.size(), "an answer makes a room that keeps all its history hold no more than the cap"),
            () -> assertFalse(given.contains("history 0"), "the oldest message beyond the cap is the one discarded"));
    }
}
