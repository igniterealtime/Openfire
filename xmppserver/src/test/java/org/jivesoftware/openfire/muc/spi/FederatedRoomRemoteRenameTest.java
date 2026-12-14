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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.util.List;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.MUC_USER_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.presence;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@link FMUCHandler} holds a nickname reserved for a member of the room against an occupant of another
 * node that changes its nickname, as it does when that occupant joins, and that a node that stops disclosing an
 * occupant's real address is applied as an update even when nothing else changes.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomRemoteRenameTest
{
    private FMUCTestHarness h;

    @BeforeAll
    public static void startServer() throws Exception {
        FMUCTestHarness.startServer();
    }

    @AfterAll
    public static void stopServer() {
        FMUCTestHarness.stopServer();
    }

    @BeforeEach
    public void createHarness() {
        FMUCTestHarness.setFmucEnabledForServer(true);
        h = new FMUCTestHarness();
    }

    @Test
    public void testRemoteOccupantCannotTakeANicknameReservedForAnotherMember() {
        // Arrange
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        h.room.reservedNicknames.put("Dora", new JID("dora@east.example"));

        // Act
        h.receive(h.peerPresence(WEST, "Dora", cy, ""));

        // Assert
        assertTrue(h.room.renamed.isEmpty(), "an occupant of another node must not take a nickname reserved for another member: " + h.room.events);
    }

    @Test
    public void testRemoteOccupantCanTakeTheNicknameReservedForItsOwnUser() {
        // Arrange
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        h.room.reservedNicknames.put("Cyrus", new JID(cy).asBareJID());

        // Act
        h.receive(h.peerPresence(WEST, "Cyrus", cy, ""));

        // Assert
        assertEquals(1, h.room.renamed.size(), "the member for whom a nickname is reserved can take it through another node: " + h.room.events);
    }

    private String nicknameChange(final String from, final String user, final String newNickname) {
        return "<presence type='unavailable' from='" + WEST + "/" + from + "' to='" + ROOM + "/" + from + "'>" + h.fmucElement(user)
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant' nick='" + newNickname + "'/><status code='303'/></x></presence>";
    }

    @Test
    public void testEverySessionOfARemoteUserTakesTheNewNickname() {
        // Arrange: a user of WEST is in the room with two clients, under one nickname.
        final String phone = h.acceptJoinFrom(WEST, "Dee");
        final String tablet = new JID(phone).toBareJID() + "/tablet";
        h.receive(h.peerPresence(WEST, "Dee", tablet, ""));
        assertEquals(List.of("Dee", "Dee"), h.room.nicknamesThrough(WEST), "scenario: two sessions under one nickname");

        // Act: WEST sends the two presences of a change of nickname for each session.
        h.receive(nicknameChange("Dee", phone, "Dora"));
        h.receive(h.peerPresence(WEST, "Dora", phone, ""));
        h.receive(nicknameChange("Dee", tablet, "Dora"));
        h.receive(h.peerPresence(WEST, "Dora", tablet, ""));

        // Assert
        assertEquals(List.of("Dora", "Dora"), h.room.nicknamesThrough(WEST), "each session of the user takes the new nickname: " + h.room.events);
    }

    @Test
    public void testSecondSessionOfARemoteUserIsRenamedByAnAvailablePresence() {
        // Arrange
        final String phone = h.acceptJoinFrom(WEST, "Dee");
        final String tablet = new JID(phone).toBareJID() + "/tablet";
        h.receive(h.peerPresence(WEST, "Dee", tablet, ""));

        // Act: each session is announced under the new nickname, without the unavailable presence (R20).
        h.receive(h.peerPresence(WEST, "Dora", phone, ""));
        h.receive(h.peerPresence(WEST, "Dora", tablet, ""));

        // Assert
        assertEquals(List.of("Dora", "Dora"), h.room.nicknamesThrough(WEST), "each session of the user takes the new nickname: " + h.room.events);
    }

    @Test
    public void testRemoteOccupantCannotTakeANicknameThatAnotherUserOfItsNodeHolds() {
        // Arrange
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        h.receive(h.peerPresence(WEST, "Dee", "dee@west.example/phone", ""));

        // Act
        h.receive(h.peerPresence(WEST, "Dee", cy, ""));

        // Assert
        assertEquals(List.of("Cy", "Dee"), h.room.nicknamesThrough(WEST), "a nickname is shared only by the sessions of one user: " + h.room.events);
    }

    @Test
    public void testRemoteOccupantCannotTakeANicknameThatItsOwnUserHoldsLocally() {
        // Arrange: a user of a third domain joined this room directly, and is also known through WEST.
        h.acceptJoinFrom(WEST, "Cy");
        h.room.addLocalOccupant("Dee", new JID("dee@third.example/tab"), org.jivesoftware.openfire.muc.Role.participant, org.jivesoftware.openfire.muc.Affiliation.none,
            presence("<presence to='" + ROOM + "/Dee'><x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant'/></x></presence>"));
        h.receive(h.peerPresence(WEST, "DeeW", "dee@third.example/phone", ""));

        // Act
        h.receive(h.peerPresence(WEST, "Dee", "dee@third.example/phone", ""));

        // Assert
        assertEquals(List.of("Cy", "DeeW"), h.room.nicknamesThrough(WEST), "a node does not share a nickname with an occupant that joined directly, whatever its address: " + h.room.events);
    }

    @Test
    public void testRelayedRenameThatStopsDisclosingTheAddressWithholdsItFromTheLeave() {
        // Arrange: the room is not semi-anonymous, joins NORTH, and is joined by WEST, whose Cy disclosed an address.
        h.federateWithNorth();
        final String cy = h.acceptJoinFrom(WEST, "Cy");

        // Act: WEST renames Cy and no longer discloses the address.
        h.receive(h.peerPresence(WEST, "Cyrus", cy, "").replace(" jid='" + cy + "'", ""));

        // Assert
        final List<org.xmpp.packet.Presence> leaves = h.presencesTo(org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH).stream()
            .filter(p -> p.getType() == org.xmpp.packet.Presence.Type.unavailable).collect(java.util.stream.Collectors.toList());
        assertEquals(1, leaves.size(), "scenario: the rename is passed on to NORTH as a 303: " + h.room.events);
        assertTrue(!leaves.get(0).toXML().contains("jid=\"" + cy + "\""), "the relayed 303 must not carry an address that the rename withholds: " + leaves.get(0).toXML());
    }

    @Test
    public void testPresenceThatStopsDisclosingTheAddressIsAnUpdate() {
        // Arrange
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        final String withheld = h.peerPresence(WEST, "Cy", cy, "").replace(" jid='" + cy + "'", "");

        // Act: the same presence arrives twice.
        h.receive(withheld);
        h.receive(withheld);

        // Assert
        assertEquals(1, h.room.updated.size(), "a presence that no longer discloses the real address changes what the room shows, so it is applied, and the same presence again changes nothing: " + h.room.events);
    }
}
