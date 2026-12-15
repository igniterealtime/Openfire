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

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests of {@link FMUCDropLog}: how often a refused or dropped FMUC stanza is logged at WARN (R72).
 *
 * @author Matthew Vivian
 */
public class MUCFederationDropLogTest
{
    private static final Instant T0 = Instant.parse("2026-11-28T12:00:00Z");

    @Test
    public void testOneWarningAMinuteForEachDomain()
    {
        // Arrange
        final FMUCDropLog log = new FMUCDropLog();

        // Act
        final boolean first = log.shouldWarn("north.example", T0);
        final boolean secondSoonAfter = log.shouldWarn("north.example", T0.plusSeconds(5));
        final boolean otherDomain = log.shouldWarn("west.example", T0.plusSeconds(5));
        final boolean justBeforeTheMinute = log.shouldWarn("north.example", T0.plusSeconds(59));
        final boolean afterTheMinute = log.shouldWarn("north.example", T0.plusSeconds(60));

        // Assert
        assertAll(
            () -> assertTrue(first, "the first refused stanza of a domain is logged at WARN"),
            () -> assertFalse(secondSoonAfter, "a second one within the minute is not"),
            () -> assertTrue(otherDomain, "each sending domain has its own minute"),
            () -> assertFalse(justBeforeTheMinute, "nothing more is logged at WARN until the minute has passed"),
            () -> assertTrue(afterTheMinute, "once the minute has passed, the next one is logged at WARN"));
    }

    @Test
    public void testTheRecordOfDomainsIsLimited()
    {
        final FMUCDropLog log = new FMUCDropLog();

        for (int i = 0; i < FMUCLimits.SERVERS_REMEMBERED.property().getDefaultValue() + 50; i++) {
            log.shouldWarn("domain" + i + ".example", T0);
        }

        assertEquals(FMUCLimits.SERVERS_REMEMBERED.property().getDefaultValue(), log.size(), "no more than " + FMUCLimits.SERVERS_REMEMBERED.property().getDefaultValue() + " domains are remembered");
        assertTrue(log.shouldWarn("domain0.example", T0.plusSeconds(1)), "the domain used least recently is forgotten first, and is warned about again");
    }

    @Test
    public void testAClockThatGoesBackDoesNotSilenceADomain()
    {
        final FMUCDropLog log = new FMUCDropLog();
        log.shouldWarn("north.example", T0);

        assertTrue(log.shouldWarn("north.example", T0.minusSeconds(3600)), "a time before the last warning does not keep the domain silent");
    }
}
