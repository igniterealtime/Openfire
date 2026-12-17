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
import org.xmpp.packet.Presence;

import java.util.List;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.fmucAttribute;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.item;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.localUser;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Verifies that a semi-anonymous room never puts the real address of one of its occupants in the 'muc#user' item of a
 * presence that it sends to another node (the wire format; XEP-0289 section 5.1), whether in the answer to a join
 * request, in the catch-up after its own join, or live; and that the 'fmuc' element names it all the same.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomWithheldAddressTest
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

    /**
     * The presences sent to a node that are about the local user with a nickname.
     */
    private List<Presence> presencesOf(String nickname, org.xmpp.packet.JID node) {
        return h.presencesTo(node).stream()
            .filter(presence -> presence.getFrom() != null && nickname.equals(presence.getFrom().getResource()))
            .collect(Collectors.toList());
    }

    private void assertAddressWithheld(List<Presence> presences, String nickname) {
        assertEquals(1, presences.size(), "scenario: one presence of " + nickname + " must be sent: " + describe(presences));
        assertAll(
            () -> assertNull(item(presences.get(0)).attributeValue("jid"), "a semi-anonymous room must not put the real address in the 'muc#user' item: " + describe(presences)),
            () -> assertEquals(localUser(nickname).toString(), fmucAttribute(presences.get(0), "from"), "the 'fmuc' element names the real address, as XEP-0289 requires"));
    }

    @Test
    public void testAnswerToAJoinRequestWithholdsTheAddress() {
        // Arrange
        h.room.semiAnonymous = true;
        h.addLocalOccupant("Bea", "");
        h.room.permittedNodes.add(WEST);

        // Act
        h.receive(h.joinRequest(WEST, "Dee", "dee@west.example/tablet"));

        // Assert
        assertAddressWithheld(presencesOf("Bea", WEST), "Bea");
    }

    @Test
    public void testCatchUpAfterAJoinWithholdsTheAddress() {
        // Arrange
        h.room.semiAnonymous = true;
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");
        h.localJoins("Bea");
        h.forget();

        // Act
        h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

        // Assert
        assertAddressWithheld(presencesOf("Bea", NORTH), "Bea");
    }

    @Test
    public void testLiveJoinWithholdsTheAddress() {
        // Arrange
        h.room.semiAnonymous = true;
        h.federateWithNorth();

        // Act
        h.localJoins("Bea");

        // Assert
        assertAddressWithheld(presencesOf("Bea", NORTH), "Bea");
    }

    @Test
    public void testRoomThatIsNotSemiAnonymousShowsTheAddress() {
        // Arrange
        h.room.semiAnonymous = false;
        h.federateWithNorth();

        // Act
        h.localJoins("Bea");

        // Assert
        final List<Presence> presences = presencesOf("Bea", NORTH);
        assertEquals(1, presences.size(), "scenario: one presence of Bea must be sent: " + describe(presences));
        assertEquals(localUser("Bea").toString(), item(presences.get(0)).attributeValue("jid"), "a room that is not semi-anonymous puts the real address in the 'muc#user' item");
    }

    @Test
    public void testRoomThatBecomesSemiAnonymousWithdrawsTheAddressFromFederatedNodes() {
        // Arrange
        h.room.semiAnonymous = false;
        h.federateWithNorth();
        h.localJoins("Bea");
        h.forget();

        // Act
        h.room.semiAnonymous = true;
        h.handler.disclosureChanged();

        // Assert
        assertAddressWithheld(presencesOf("Bea", NORTH), "Bea");
    }

    @Test
    public void testRoomThatStopsBeingSemiAnonymousGivesTheAddressToFederatedNodes() {
        // Arrange
        h.room.semiAnonymous = true;
        h.federateWithNorth();
        h.localJoins("Bea");
        h.forget();

        // Act
        h.room.semiAnonymous = false;
        h.handler.disclosureChanged();

        // Assert
        final List<Presence> presences = presencesOf("Bea", NORTH);
        assertEquals(1, presences.size(), "the presence of Bea must be sent again: " + describe(presences));
        assertEquals(localUser("Bea").toString(), item(presences.get(0)).attributeValue("jid"), "a room that is no longer semi-anonymous gives the real address to the nodes that hold its occupants");
    }
}
