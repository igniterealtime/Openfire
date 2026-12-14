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
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.xmpp.packet.JID;
import org.xmpp.packet.Presence;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;

/**
 * Verifies that the presence a room shows for an occupant known through another FMUC node carries the occupant's real
 * address only when that node included it (XEP-0289, rule R38 of Openfire's FMUC profile), also after its role or
 * affiliation changes, and that a local occupant is shown as before.
 *
 * @author Matthew Vivian
 */
@ExtendWith(MockitoExtension.class)
public class MUCOccupantWithheldAddressTest
{
    private static final String MUC_USER = "http://jabber.org/protocol/muc#user";
    private static final JID REMOTE_USER = new JID("dee@west.example/laptop");

    @Mock
    private MUCRoom room;

    @BeforeEach
    public void setUp() {
        doReturn(new JID("harbour@talk.example.org")).when(room).getJID();
    }

    private MUCOccupant occupant() {
        return new MUCOccupant(room, "Dee", Role.participant, Affiliation.none, REMOTE_USER, new Presence());
    }

    private static Element item(Presence presence) {
        return presence.getChildElement("x", MUC_USER).element("item");
    }

    @Test
    public void testPresenceOfAnOccupantWhoseAddressWasWithheldCarriesNoAddress() {
        // Arrange
        final MUCOccupant occupant = occupant();
        occupant.setReportedFmucAddress(REMOTE_USER);

        // Act
        occupant.setFmucAddressWithheld(true);

        // Assert
        assertAll(
            () -> assertTrue(occupant.isFmucAddressWithheld(), "the occupant records that its node withheld its address"),
            () -> assertNull(item(occupant.getPresence()).attributeValue("jid"), "the presence the room shows does not carry an address that the node withheld"),
            () -> assertFalse(occupant.getPresence().toXML().contains("dee@west.example"), "the withheld address appears nowhere in the presence the room shows"),
            () -> assertEquals(REMOTE_USER, occupant.getUserAddress(), "the room still knows the address, which is sent between nodes"));
    }

    @Test
    public void testAddressStaysWithheldWhenTheRoleAndAffiliationChange() {
        // Arrange
        final MUCOccupant occupant = occupant();
        occupant.setReportedFmucAddress(REMOTE_USER);
        occupant.setFmucAddressWithheld(true);

        // Act
        occupant.setRole(Role.moderator);
        occupant.setAffiliation(Affiliation.admin);

        // Assert
        assertAll(
            () -> assertNull(item(occupant.getPresence()).attributeValue("jid"), "recalculating the item for a new role or affiliation does not bring the address back"),
            () -> assertEquals("moderator", item(occupant.getPresence()).attributeValue("role"), "the new role is shown"));
    }

    @Test
    public void testAddressIsShownAgainWhenTheNodeIncludesIt() {
        // Arrange
        final MUCOccupant occupant = occupant();
        occupant.setReportedFmucAddress(REMOTE_USER);
        occupant.setFmucAddressWithheld(true);

        // Act
        occupant.setFmucAddressWithheld(false);

        // Assert
        assertEquals(REMOTE_USER.toString(), item(occupant.getPresence()).attributeValue("jid"), "the address is shown once the node includes it");
    }

    @Test
    public void testLocalOccupantIsShownWithItsAddress() {
        // Act
        final MUCOccupant occupant = occupant();

        // Assert
        assertAll(
            () -> assertFalse(occupant.isFmucAddressWithheld(), "an occupant is not marked as withheld unless FMUC marks it"),
            () -> assertEquals(REMOTE_USER.toString(), item(occupant.getPresence()).attributeValue("jid"), "the presence of an occupant carries its address as before"));
    }
}
