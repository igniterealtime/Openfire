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

import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that the durations of FMUC are kept within bounds, so that a zero, negative or huge setting cannot make a
 * room retry or fail on every tick, or overflow a deadline, and that the first retry is never later than the maximum.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomSettingsTest
{
    @Test
    public void testDurationsAreKeptWithinBounds() {
        // Arrange
        final FMUCSettings raw = new FMUCSettings(Duration.ZERO, Duration.ofSeconds(-5), Duration.ZERO, Duration.ofSeconds(-1),
            Duration.ofSeconds(Long.MAX_VALUE / 2), Duration.ZERO, Duration.ofDays(400));

        // Act
        final FMUCSettings s = raw.withinBounds();

        // Assert
        assertAll(
            () -> assertEquals(FMUCSettings.MIN_DURATION, s.joinTimeout(), "a join timeout of zero is raised to the minimum"),
            () -> assertEquals(FMUCSettings.MIN_DURATION, s.retryInitial(), "a negative initial retry interval is raised to the minimum"),
            () -> assertEquals(FMUCSettings.MIN_DURATION, s.retryMax(), "a maximum retry interval of zero is raised to the minimum"),
            () -> assertEquals(FMUCSettings.MIN_DURATION, s.confirmDelay(), "a negative confirmation delay is raised to the minimum"),
            () -> assertEquals(FMUCSettings.MAX_DURATION, s.probeInterval(), "a huge probe interval is lowered to the maximum, so a deadline cannot overflow"),
            () -> assertEquals(FMUCSettings.MIN_DURATION, s.probeTimeout(), "a probe timeout of zero is raised to the minimum, so a probe is not failed on the next tick"),
            () -> assertEquals(FMUCSettings.MAX_DURATION, s.linkTimeout(), "a link timeout above the maximum is lowered to it"));
    }

    @Test
    public void testMaximumRetryIntervalIsNeverShorterThanTheInitialOne() {
        final FMUCSettings raw = new FMUCSettings(Duration.ofSeconds(30), Duration.ofMinutes(5), Duration.ofSeconds(10), Duration.ofSeconds(5),
            Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofMinutes(2));

        assertEquals(Duration.ofMinutes(5), raw.withinBounds().retryMax(), "a maximum retry interval shorter than the initial one is raised to it");
    }

    @Test
    public void testFirstRetryIsNoLaterThanTheMaximum() {
        // Arrange
        final FMUCSettings s = new FMUCSettings(Duration.ofSeconds(30), Duration.ofMinutes(5), Duration.ofSeconds(10), Duration.ofSeconds(5),
            Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofMinutes(2));
        final FMUCFederation federation = new FMUCFederation(new JID("orchard@rooms.north.example"), FMUCFederation.Role.JOINING);
        final Instant now = Instant.parse("2026-11-28T10:00:00Z");
        federation.joinRequested(now, s);

        // Act
        federation.joinFailed("refused", now, s);

        // Assert
        assertEquals(now.plus(Duration.ofSeconds(10)), federation.getNextAttempt(), "the first retry is capped at the maximum retry interval (R14)");
    }
}
