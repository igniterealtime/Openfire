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
package org.jivesoftware.openfire.muc;

import org.dom4j.Element;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Presence;

import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies the presence with which a room shows that an occupant leaves: in particular that a status code given for
 * the leave (333 for an occupant of another FMUC node removed because the link to it failed) is in the 'muc#user'
 * element of the leave that is shown, and that the occupant's own presence is not changed.
 *
 * @author Matthew Vivian
 */
public class MUCRoomLeavePresenceTest
{
    private static final String MUC_USER = "http://jabber.org/protocol/muc#user";

    private MUCOccupant occupant;
    private Presence stored;

    @BeforeEach
    public void createOccupant() {
        stored = new Presence();
        stored.setFrom(new JID("harbour@talk.example.org/Ben"));
        stored.setStatus("In a meeting");
        stored.addChildElement("x", MUC_USER).addElement("item")
            .addAttribute("affiliation", "none").addAttribute("role", "participant").addAttribute("jid", "ben@north.example/desk");
        occupant = mock(MUCOccupant.class);
        when(occupant.getPresence()).thenAnswer(invocation -> stored.createCopy());
    }

    private static List<String> statusCodes(Presence presence) {
        final Element x = presence.getChildElement("x", MUC_USER);
        return x.elements("status").stream().map(status -> status.attributeValue("code")).collect(Collectors.toList());
    }

    @Test
    public void testLeaveCarriesTheGivenStatusCode() {
        // Act
        final Presence leave = MUCRoom.createLeavePresence(occupant, 333);

        // Assert
        assertAll(
            () -> assertEquals(Presence.Type.unavailable, leave.getType(), "a leave is an unavailable presence"),
            () -> assertEquals("none", leave.getChildElement("x", MUC_USER).element("item").attributeValue("role"), "a leave carries role 'none'"),
            () -> assertEquals(List.of("333"), statusCodes(leave), "the status code given for the leave is in its 'muc#user' element, where clients read it"),
            () -> assertNull(leave.getStatus(), "a leave carries no status text"));
    }

    @Test
    public void testLeaveWithoutStatusCodeCarriesNone() {
        final Presence leave = MUCRoom.createLeavePresence(occupant, null);

        assertTrue(statusCodes(leave).isEmpty(), "a leave for which no status code is given carries none, as before");
    }

    @Test
    public void testOccupantsOwnPresenceIsNotChanged() {
        // Act
        MUCRoom.createLeavePresence(occupant, 333);

        // Assert
        assertAll(
            () -> assertNull(stored.getType(), "the occupant's presence stays available"),
            () -> assertTrue(statusCodes(stored).isEmpty(), "the status code is not added to the occupant's own presence"));
    }
}
