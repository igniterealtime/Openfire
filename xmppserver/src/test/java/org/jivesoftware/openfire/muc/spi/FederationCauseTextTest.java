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

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that every reason a federation records for a change of state is shown by the admin console from a key of
 * openfire_i18n.properties, with its details as parameters, rather than as English text (R71).
 *
 * @author Matthew Vivian
 */
public class FederationCauseTextTest
{
    private static final ResourceBundle BUNDLE = ResourceBundle.getBundle("openfire_i18n", Locale.ENGLISH);
    private static final String OTHER = FMUCCause.KEY_PREFIX + "other";

    private static String shown(String cause) {
        final FMUCCause.Description description = FMUCCause.describe(cause);
        return MessageFormat.format(BUNDLE.getString(description.key()), description.parameters().toArray());
    }

    @Test
    @Tag("fmuc-R71")
    public void testEveryFixedReasonHasAKeyOfItsOwnInTheResourceBundle() throws Exception {
        // Arrange
        final List<String> reasons = new ArrayList<>();
        for (final Field field : FMUCCause.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) && field.getType() == String.class && !field.getName().equals("KEY_PREFIX")) {
                field.setAccessible(true);
                reasons.add((String) field.get(null));
            }
        }
        assertTrue(reasons.size() > 15, "scenario: the reasons must be found: " + reasons);

        // Act, Assert
        for (final String reason : reasons) {
            final FMUCCause.Description description = FMUCCause.describe(reason);
            assertAll(
                () -> assertNotEquals(OTHER, description.key(), "the reason '" + reason + "' has a key of its own"),
                () -> assertTrue(BUNDLE.containsKey(description.key()), "the key " + description.key() + " of the reason '" + reason + "' is in openfire_i18n.properties"),
                () -> assertTrue(description.parameters().isEmpty(), "a fixed reason has no details: " + description.parameters()));
        }
    }

    @Test
    @Tag("fmuc-R71")
    public void testReasonsWithDetailsAreShownWithTheirDetails() {
        assertAll(
            () -> assertEquals("A presence came back with the error 'remote-server-not-found'.", shown(FMUCCause.returnedWithError("presence", "remote-server-not-found")), "an error that came back names what came back and the condition"),
            () -> assertEquals("A probe came back with the error 'remote-server-timeout'.", shown(FMUCCause.returnedWithError("probe", "remote-server-timeout")), "a probe that came back is named as such"),
            () -> assertEquals("The room to federate with was changed to orchard@rooms.north.example.", shown(FMUCCause.outboundPeerChanged("orchard@rooms.north.example")), "a changed outbound peer names the new one"),
            () -> assertEquals("The join request was refused: No entry", shown(FMUCCause.refused("No entry")), "a refusal shows the reason that the other room gave"),
            () -> assertEquals("The join request was refused.", shown(FMUCCause.refused(" ")), "a refusal without a reason says only that"),
            () -> assertEquals("The answer to the join request announced more than 1000 occupants.", shown(FMUCCause.tooManyOccupants(1000)), "the limit of occupants is shown"),
            () -> assertEquals("More than 100 live stanzas arrived during the join.", shown(FMUCCause.tooManyLiveStanzas(100)), "the limit of live stanzas is shown"));
    }

    @Test
    @Tag("fmuc-R71")
    public void testRefusalReasonThatLooksLikeAnotherReasonIsShownAsTheOtherRoomGaveIt() {
        // Arrange: the other room gives, as its reason, the text of one of this server's own reasons.
        final String cause = FMUCCause.refused(FMUCCause.STOPPED_BY_ADMINISTRATOR);

        // Act
        final FMUCCause.Description description = FMUCCause.describe(cause);

        // Assert
        assertAll(
            () -> assertEquals(FMUCCause.KEY_PREFIX + "refused_with_reason", description.key(), "the text is still read as a refusal"),
            () -> assertEquals(List.of(FMUCCause.STOPPED_BY_ADMINISTRATOR), description.parameters(), "the other room's reason is a detail of the refusal"));
    }

    @Test
    @Tag("fmuc-R71")
    public void testUnknownReasonIsShownAsItIs() {
        assertAll(
            () -> assertEquals("something else happened", shown("something else happened"), "a reason that is none of the known ones is shown as it is"),
            () -> assertNull(FMUCCause.describe(null), "no reason has no description"));
    }
}
