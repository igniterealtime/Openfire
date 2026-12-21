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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.xmpp.packet.JID;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests of {@link RoomFederationForm}: what the Federation page of a room accepts and refuses (R70).
 *
 * @author Matthew Vivian
 */
public class RoomFederationFormTest
{
    private static final JID ROOM = new JID("harbour@conference.example.org");
    private static final String NORTH = "north@conference.elsewhere.example";
    private static final String WEST = "west@rooms.another.example";

    @Test
    public void testPermittedRoomsAreReadInTheOrderEntered()
    {
        final RoomFederationForm form = RoomFederationForm.parse(ROOM, "", WEST + "\r\n\n  " + NORTH + "  \n", null);

        assertTrue(form.isValid(), "two bare room addresses on their own lines are accepted: " + form.getErrors());
        assertEquals(List.of(new JID(WEST), new JID(NORTH)), new ArrayList<>(form.getPermittedRooms()), "the permitted rooms keep the order in which they were entered, and blank lines are skipped");
        assertNull(form.getOutboundPeer(), "a blank outbound peer means none");
    }

    @Test
    public void testAMissingFieldLeavesTheListUnchanged()
    {
        final RoomFederationForm form = RoomFederationForm.parse(ROOM, NORTH, null, null);

        assertTrue(form.isValid(), "a form without the field for the permitted rooms is accepted: " + form.getErrors());
        assertNull(form.getPermittedRooms(), "a form without the field leaves the list unchanged");
        assertEquals(new JID(NORTH), form.getOutboundPeer(), "the outbound peer is read");
    }

    @Test
    public void testAnEmptyFieldPermitsNoRoom()
    {
        final RoomFederationForm form = RoomFederationForm.parse(ROOM, null, "", null);

        assertTrue(form.isValid(), "an empty list is accepted: " + form.getErrors());
        assertNotNull(form.getPermittedRooms(), "an empty field is an empty list, not 'unchanged'");
        assertTrue(form.getPermittedRooms().isEmpty(), "an empty list permits no room");
    }

    @ParameterizedTest
    @ValueSource(strings = {"not an address", "domain-only.example", "room@conference.elsewhere.example/nickname", "@conference.elsewhere.example", "harbour@conference.example.org"})
    public void testAPermittedRoomThatIsNotAnotherBareRoomAddressIsRefused(final String line)
    {
        final RoomFederationForm form = RoomFederationForm.parse(ROOM, null, NORTH + "\n" + line, null);

        assertFalse(form.isValid(), "a list that holds '" + line + "' must be refused");
        assertTrue(form.getErrors().containsValue(line), "the refusal names the line that was refused: " + form.getErrors());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not an address", "domain-only.example", NORTH + "/nickname", "harbour@conference.example.org", "HARBOUR@conference.example.org"})
    public void testAnOutboundPeerThatIsNotAnotherBareRoomAddressIsRefused(final String outbound)
    {
        final RoomFederationForm form = RoomFederationForm.parse(ROOM, outbound, "", null);

        assertFalse(form.isValid(), "the outbound peer '" + outbound + "' must be refused");
        assertNull(form.getOutboundPeer(), "a refused outbound peer is not returned");
    }

    @Test
    public void testAnOutboundPeerThatIsAlsoPermittedIsRefused()
    {
        final RoomFederationForm form = RoomFederationForm.parse(ROOM, NORTH, NORTH + "\n" + WEST, null);

        assertEquals(Set.of(RoomFederationForm.OUTBOUND_PERMITTED), form.getErrors().keySet(), "the room that a room joins cannot also be on its list of rooms that may join it");
    }

    @Test
    public void testAnOutboundPeerIsCheckedAgainstTheCurrentListWhenTheFormLeavesItUnchanged()
    {
        final RoomFederationForm form = RoomFederationForm.parse(ROOM, NORTH, null, Set.of(new JID(NORTH)));

        assertEquals(Set.of(RoomFederationForm.OUTBOUND_PERMITTED), form.getErrors().keySet(), "an outbound peer that is on the list as it stands is refused when the form does not change the list");
    }

    @Test
    public void testAnOutboundPeerAndAListThatDoNotOverlapAreAccepted()
    {
        final RoomFederationForm form = RoomFederationForm.parse(ROOM, " " + NORTH + " ", WEST, Set.of(new JID(NORTH)));

        assertTrue(form.isValid(), "a new list that no longer names the outbound peer is accepted: " + form.getErrors());
        assertEquals(new JID(NORTH), form.getOutboundPeer(), "the outbound peer is read, trimmed");
        assertEquals(Set.of(new JID(WEST)), form.getPermittedRooms(), "the new list is read");
    }
}
