/*
 * Copyright (C) 2021-2026 Ignite Realtime Foundation. All rights reserved.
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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;

/**
 * Unit tests that verify the implementation of {@link MUCOccupant}.
 *
 * @author Guus der Kinderen, guus.der.kinderen@gmail.com
 */
@ExtendWith(MockitoExtension.class)
public class MUCOccupantTest
{

    @Mock
    private MUCRoom mockRoom;

    @BeforeEach
    public void setup() throws Exception {
        doReturn(new JID("testroom@conference.example.org")).when(mockRoom).getJID();
    }

    /**
     * Asserts that when a populated instance of MUCOccupant is serialized and the resulting data deserialized again, an
     * instance results that is equal to the original input.
     */
    @Test
    public void testExternalizedEquals() throws Exception
    {
        // Setup test fixture.
        final JID userAddress = new JID("unittest@example.org/Ψ+");
        final String nickname = "nickname for test";
        final Role role = Role.participant;
        final Affiliation affiliation = Affiliation.admin;
        final Presence presence = new Presence();
        presence.setFrom(userAddress);
        presence.setTo(mockRoom.getJID());
        presence.addChildElement("x", "http://jabber.org/protocol/muc");
        presence.addChildElement("x", "http://jivesoftware.org/protocol/muc").addElement("deaf-occupant");
        final MUCOccupant input = new MUCOccupant(mockRoom, nickname, role, affiliation, userAddress, presence); // Set all fields to a non-default value, for a more specific test!

        // Execute system under test.
        final byte[] serialized;
        try (final ByteArrayOutputStream baos = new ByteArrayOutputStream();
             final ObjectOutputStream oos = new ObjectOutputStream(baos) ) {
            oos.writeObject(input);
            serialized = baos.toByteArray();
        }

        final Object result;
        try (final ByteArrayInputStream bais = new ByteArrayInputStream(serialized);
             final ObjectInputStream ois = new ObjectInputStream(bais)) {
            result = ois.readObject();
        }

        // Verify results.
        assertNotNull(result);
        assertTrue(result instanceof MUCOccupant);
        assertEquals(input, result);
        assertEquals(input.getAffiliation(), ((MUCOccupant) result).getAffiliation());
        assertEquals(input.getNickname(), ((MUCOccupant) result).getNickname());
        assertEquals(input.getPresence().toXML(), ((MUCOccupant) result).getPresence().toXML());
        assertEquals(input.getReportedFmucAddress(), ((MUCOccupant) result).getReportedFmucAddress());
        assertEquals(input.getRole(), ((MUCOccupant) result).getRole());
        assertEquals(input.getOccupantJID(), ((MUCOccupant) result).getOccupantJID());
        assertEquals(input.getUserAddress(), ((MUCOccupant) result).getUserAddress());
        assertEquals(input.isRemoteFmuc(), ((MUCOccupant) result).isRemoteFmuc());
        assertEquals(input.isVoiceOnly(), ((MUCOccupant) result).isVoiceOnly());

        final Field extendedInformationField = MUCOccupant.class.getDeclaredField("extendedInformation");
        extendedInformationField.setAccessible(true);
        final Element expectedExtendedInformation = (Element) extendedInformationField.get(input);
        final Element actualExtendedInformation = (Element) extendedInformationField.get(result);
        extendedInformationField.setAccessible(false);

        assertEquals(expectedExtendedInformation.asXML(), actualExtendedInformation.asXML());

        // TODO Worry why the cached sizes differ (it's caused by the presence and extendedInformation element sizes).
        // assertEquals(input.getCachedSize(), ((MUCOccupant) result).getCachedSize());
    }

    /**
     * Verifies that the stored presence of an occupant is addressed to the occupant itself, and does not retain the
     * 'to' address that was chosen by the client that sent the presence update.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3454">OF-3454</a>
     */
    @Test
    public void testSetPresenceReplacesClientChosenTo() throws Exception
    {
        // Setup test fixture.
        final JID userAddress = new JID("unittest@example.org/desktop");
        final Presence join = new Presence();
        join.setFrom(userAddress);
        join.setTo(new JID("testroom", "conference.example.org", "alice"));
        final MUCOccupant occupant = new MUCOccupant(mockRoom, "alice", Role.participant, Affiliation.none, userAddress, join);

        final Presence update = new Presence();
        update.setFrom(userAddress);
        update.setTo(new JID("testroom", "conference.example.org", "bob")); // Addresses a different occupant.

        // Execute system under test.
        occupant.setPresence(update);

        // Verify result.
        final Presence result = occupant.getPresence();
        assertEquals(occupant.getOccupantJID(), result.getFrom(), "The stored presence of an occupant should be from the occupant's own room address.");
        assertEquals(occupant.getOccupantJID(), result.getTo(), "The stored presence of an occupant should be addressed to the occupant's own room address, not to the address chosen by the client.");
    }

    /**
     * Verifies that after a nickname change, the stored presence of an occupant is both from and addressed to the new
     * room address of the occupant.
     */
    @Test
    public void testChangeNicknameUpdatesPresenceAddresses() throws Exception
    {
        // Setup test fixture.
        final JID userAddress = new JID("unittest@example.org/desktop");
        final Presence join = new Presence();
        join.setFrom(userAddress);
        join.setTo(new JID("testroom", "conference.example.org", "alice"));
        final MUCOccupant occupant = new MUCOccupant(mockRoom, "alice", Role.participant, Affiliation.none, userAddress, join);

        // Execute system under test.
        occupant.changeNickname("alicia");

        // Verify result.
        final JID expected = new JID("testroom", "conference.example.org", "alicia");
        final Presence result = occupant.getPresence();
        assertEquals(expected, result.getFrom(), "After a nickname change, the stored presence should be from the new room address of the occupant.");
        assertEquals(expected, result.getTo(), "After a nickname change, the stored presence should be addressed to the new room address of the occupant.");
    }

    /**
     * Verifies that hats (XEP-0317) that an occupant claims in its presence are removed, both when joining and when
     * updating its presence.
     */
    @Test
    public void testHatsInPresenceRemoved() throws Exception
    {
        // Setup test fixture.
        final JID userAddress = new JID("unittest@example.org/desktop");
        final Presence join = new Presence();
        join.setFrom(userAddress);
        join.addChildElement("hats", "urn:xmpp:hats:0").addElement("hat").addAttribute("title", "Admin");
        final Presence update = join.createCopy();
        update.setStatus("Double, double toil and trouble");

        // Execute system under test.
        final MUCOccupant occupant = new MUCOccupant(mockRoom, "alice", Role.participant, Affiliation.none, userAddress, join);
        final Presence joined = occupant.getPresence().createCopy();
        occupant.setPresence(update);
        final Presence updated = occupant.getPresence();

        // Verify result.
        assertNull(joined.getChildElement("hats", "urn:xmpp:hats:0"), "Hats claimed when joining should be removed.");
        assertNull(updated.getChildElement("hats", "urn:xmpp:hats:0"), "Hats claimed in a presence update should be removed.");
        assertEquals("Double, double toil and trouble", updated.getStatus(), "Other presence information should be retained.");
    }
}
