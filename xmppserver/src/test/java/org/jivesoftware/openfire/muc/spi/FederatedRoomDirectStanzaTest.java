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

import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * Verifies which occupant a stanza sent straight to a room by a user's address speaks for (rule R39 of Openfire's FMUC
 * profile): never an occupant that is known through another node of a federated room, whose announced role and
 * affiliation give it no power in this room, and otherwise the occupant found as before.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomDirectStanzaTest
{
    private static final JID USER = new JID("ben@north.example/desk");

    private static MUCOccupant occupant(final JID address, final boolean remote) {
        final MUCOccupant occupant = mock(MUCOccupant.class);
        lenient().when(occupant.getUserAddress()).thenReturn(address);
        lenient().when(occupant.isRemoteFmuc()).thenReturn(remote);
        return occupant;
    }

    private static MUCRoom room(final MUCOccupant first, final List<MUCOccupant> all) {
        final MUCRoom room = mock(MUCRoom.class);
        lenient().when(room.getOccupantByFullJID(USER)).thenReturn(first);
        lenient().when(room.getOccupants()).thenReturn(all);
        return room;
    }

    @Test
    public void testStanzaFromTheAddressOfARemoteOccupantSpeaksForNoOccupant() {
        // Arrange
        final MUCOccupant remote = occupant(USER, true);
        final MUCRoom room = room(remote, List.of(remote));

        // Act
        final MUCOccupant result = MultiUserChatServiceImpl.occupantForDirectStanza(room, USER);

        // Assert
        assertNull(result, "a stanza sent straight to the room from the address of an occupant known through another node is handled as from a user who is not in the room");
    }

    @Test
    public void testStanzaFromAUserWhoAlsoJoinedDirectlySpeaksForTheDirectOccupant() {
        // Arrange
        final MUCOccupant remote = occupant(USER, true);
        final MUCOccupant local = occupant(USER, false);
        final MUCRoom room = room(remote, List.of(remote, local));

        // Act
        final MUCOccupant result = MultiUserChatServiceImpl.occupantForDirectStanza(room, USER);

        // Assert
        assertSame(local, result, "a stanza from an address that also joined the room directly speaks for the occupant that joined directly");
    }

    @Test
    public void testStanzaFromALocalOccupantSpeaksForItAsBefore() {
        // Arrange
        final MUCOccupant local = occupant(USER, false);
        final MUCRoom room = room(local, List.of(local));

        // Act
        final MUCOccupant result = MultiUserChatServiceImpl.occupantForDirectStanza(room, USER);

        // Assert
        assertSame(local, result, "the occupant of an address that joined directly is found as before");
    }
}
