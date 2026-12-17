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

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.STRANGER;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the part of FMUC that decides which rooms may federate with a room and what a peer may claim (R3, R42 to
 * R49), called directly rather than through the entry points of {@link FMUCHandler}.
 *
 * @author Matthew Vivian
 */
public class FMUCPeerPolicyTest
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
    public void roomNotOnThePermittedListIsRefused() {
        // Arrange: WEST is permitted to join the room; STRANGER is not.
        h.room.permittedNodes.add(WEST);
        final FMUCPeerPolicy policy = h.handler.peerPolicy();

        // Act
        final String strangerRefusal = policy.refusalReason(STRANGER);
        final String westRefusal = policy.refusalReason(WEST);

        // Assert
        assertAll(
            () -> assertFalse(policy.isPermitted(STRANGER), "a room that is not on the permitted list is not permitted"),
            () -> assertEquals("This room does not permit " + STRANGER + " to join it.", strangerRefusal, "a room that is not on the permitted list is refused, with a reason that names it"),
            () -> assertTrue(policy.isPermitted(WEST), "a room on the permitted list is permitted"),
            () -> assertNull(westRefusal, "a room on the permitted list may join"));
    }

    @Test
    public void roomWithFederationOnAndNoPermittedListWarnsOnceThatItPermitsNoPeer() {
        // Arrange: federation is on and the list is unset, as for a room loaded with no stored value.
        h.room.federationEnabled = true;
        h.room.permittedNodes = null;

        // Act
        final java.util.List<String> atStart = FMUCTestHarness.warningsLoggedDuring(() -> h.handler.applyConfigurationChanges());
        final java.util.List<String> later = FMUCTestHarness.warningsLoggedDuring(() -> {
            h.handler.applyConfigurationChanges();
            h.handler.applyConfigurationChanges();
        });

        // Assert
        assertAll(
            () -> assertEquals(1, atStart.stream().filter(line -> line.contains("permits no")).count(), "the warning is logged when the room starts: " + atStart),
            () -> assertTrue(later.stream().noneMatch(line -> line.contains("permits no")), "and not again while the list stays unset: " + later));
    }

    @Test
    public void roomWithAPermittedListOrFederationOffDoesNotWarnThatItPermitsNoPeer() {
        // Arrange and act
        h.room.federationEnabled = true;
        h.room.permittedNodes = new java.util.LinkedHashSet<>(java.util.List.of(WEST));
        final java.util.List<String> withList = FMUCTestHarness.warningsLoggedDuring(() -> h.handler.applyConfigurationChanges());
        h.room.federationEnabled = false;
        h.room.permittedNodes = null;
        final java.util.List<String> off = FMUCTestHarness.warningsLoggedDuring(() -> h.handler.applyConfigurationChanges());

        // Assert
        assertAll(
            () -> assertTrue(withList.stream().noneMatch(line -> line.contains("permits no")), "a room with a permitted list does not warn: " + withList),
            () -> assertTrue(off.stream().noneMatch(line -> line.contains("permits no")), "a room with federation off does not warn: " + off));
    }
}
