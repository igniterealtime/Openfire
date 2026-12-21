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

import org.jivesoftware.util.SystemProperty;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies which system properties govern the federations of a room.
 *
 * @author Matthew Vivian
 */
public class FMUCSettingsTest
{
    @Test
    @Tag("fmuc-R56")
    public void holdAndRepeatPropertiesAreNotRegistered() {
        // Arrange: reading a setting loads the class that registers the properties of FMUC.
        final String registered = FMUCSettings.LINK_TIMEOUT.getKey();

        // Act, Assert
        assertAll(
            () -> assertTrue(SystemProperty.getProperty(registered).isPresent(), "scenario: the properties of FMUC are registered"),
            () -> assertTrue(SystemProperty.getProperty("xmpp.muc.room.fmuc.link.hold-and-repeat").isEmpty(), "the setting that switched on keeping copies for sending again is gone: a stored value is ignored"),
            () -> assertTrue(SystemProperty.getProperty("xmpp.muc.room.fmuc.link.max-unconfirmed").isEmpty(), "the setting for the number of copies kept is gone: a stored value is ignored"));
    }
    @Test
    public void eachTimingPropertyDescribesTheBoundsWithinWhichItTakesEffect() {
        // Arrange: the properties are declared beside the bounds that FMUCSettings#withinBounds applies.
        final List<SystemProperty<Duration>> properties = List.of(FMUCSettings.JOIN_TIMEOUT, FMUCSettings.RETRY_INITIAL, FMUCSettings.RETRY_MAX,
            FMUCSettings.CONFIRM_DELAY, FMUCSettings.PROBE_INTERVAL, FMUCSettings.PROBE_TIMEOUT, FMUCSettings.LINK_TIMEOUT, FMUCSettings.RESUMPTION_HOLD);
        final long max = FMUCSettings.MAX_DURATION.toSeconds();

        // Act, Assert: the admin console shows each description on the system properties page.
        assertAll(properties.stream().map(property -> () -> {
            final long min = property == FMUCSettings.RESUMPTION_HOLD ? 0 : FMUCSettings.MIN_DURATION.toSeconds();
            final String description = property.getDescription();
            assertTrue(description != null && description.contains("from " + min + " to " + max + " seconds"),
                property.getKey() + " must say that it takes effect from " + min + " to " + max + " seconds: " + description);
        }));
    }
}
