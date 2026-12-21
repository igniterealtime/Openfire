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
package org.jivesoftware.admin.servlet;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies, in the source of the admin console pages of federated rooms (XEP-0289), what cannot be shown without a
 * running console: a confirmation whose text could break the script that asks it, and an occupant's real address
 * shown where a federated room withheld it.
 *
 * @author Matthew Vivian
 */
public class FederationAdminPagesTest
{
    private static final Path WEBAPP = Path.of("src", "main", "webapp");
    private static final List<String> FEDERATION_PAGES = List.of("muc-room-federation-page.jsp", "muc-service-federation-page.jsp");

    private static String page(final String name) throws IOException {
        return Files.readString(WEBAPP.resolve(name), StandardCharsets.UTF_8);
    }

    @Test
    public void testNoConfirmationEmbedsMessageTextInScript() throws IOException {
        for (final String name : FEDERATION_PAGES) {
            final String source = page(name);
            assertFalse(source.contains("confirm('"), name + " must not put a message inside a script string, where an apostrophe in the text ends the string and the form submits without asking");
        }
    }

    @Test
    public void testEveryConfirmationReadsAnEscapedDataAttribute() throws IOException {
        final Pattern form = Pattern.compile("<form[^>]*onsubmit=\"[^\"]*confirm[^\"]*\"[^>]*>");
        for (final String name : FEDERATION_PAGES) {
            final Matcher matcher = form.matcher(page(name));
            int found = 0;
            while (matcher.find()) {
                found++;
                final String tag = matcher.group();
                assertTrue(tag.contains("onsubmit=\"return confirm(this.dataset.confirm);\""), name + ": the confirmation must read its text from the form's data attribute: " + tag);
                assertTrue(tag.matches("(?s).*data-confirm=\"\\$\\{fn:escapeXml\\([A-Za-z]+\\)}\".*"), name + ": the text must be escaped into the attribute: " + tag);
            }
            assertTrue(found > 0, name + " must have a confirmed form, or this test checks nothing");
        }
    }

    @Test
    public void testOccupantPagesShowWithheldInPlaceOfAWithheldAddress() throws IOException {
        final String occupants = page("muc-room-occupants.jsp");
        assertTrue(occupants.contains("occupant.isFmucAddressWithheld()") && occupants.contains("muc.room.occupants.withheld"),
            "the occupants page must show 'withheld' for an occupant whose federated room withheld its address");
        final String cache = page("muc-room-cache.jsp");
        assertEquals(cache.split("getUserAddress\\(\\)", -1).length - 1, cache.split("isFmucAddressWithheld\\(\\)", -1).length - 1,
            "every occupant address on the room cache page must be checked for a withheld address");
    }
}
