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

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.Role;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.EAST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;

/**
 * Unit tests of {@link FMUCHandler} for what a node may say on behalf of whom, and what the room's own rules still
 * decide for what a node sends: rules R15, R24, R30 and R44 of the FMUC profile
 * (doc/plans/2026-11-28-fmuc-federated-muc-rework.md).
 *
 * The room under test is 'harbour', with the local occupant Ada. 'quay' (WEST) has joined it and contributed Cy;
 * 'mill' (EAST) has joined it and contributed Eve.
 *
 * @author Matthew Vivian
 */
public class FMUCPeerStandingTest
{
    /**
     * A user of this server who is not in the room.
     */
    private static final String ZOE = "zoe@" + Fixtures.XMPP_DOMAIN + "/desk";

    /**
     * A component of this server, and an address on it.
     */
    private static final String COMPONENT_DOMAIN = "bots." + Fixtures.XMPP_DOMAIN;
    private static final String BOT = "helper@" + COMPONENT_DOMAIN + "/one";

    private FMUCTestHarness h;
    private MUCOccupant ada;
    private String cy;

    @BeforeAll
    public static void startServer() throws Exception {
        FMUCTestHarness.startServer();
        // The mocked server hosts one domain; its components are known to it by name, as the real server's are.
        final XMPPServer server = XMPPServer.getInstance();
        doAnswer(invocation -> COMPONENT_DOMAIN.equals(((JID) invocation.getArgument(0)).getDomain())).when(server).matchesComponent(any(JID.class));
    }

    @AfterAll
    public static void stopServer() {
        doReturn(false).when(XMPPServer.getInstance()).matchesComponent(any(JID.class));
        FMUCTestHarness.stopServer();
    }

    @BeforeEach
    public void federate() {
        FMUCTestHarness.setFmucEnabledForServer(true);
        h = new FMUCTestHarness();
        ada = h.localJoins("Ada");
        cy = h.acceptJoinFrom(WEST, "Cy");
        h.acceptJoinFrom(EAST, "Eve");
    }

    // --- R44: a node may not announce a user of this server -----------------------------------------------------------

    @Test
    @Tag("fmuc-R44")
    public void testLiveAnnouncementOfAUserOfThisServerIsNotAdmitted() {
        // Act
        h.receive(h.peerPresence(WEST, "Zoe", ZOE, ""));

        // Assert
        assertAll(
            () -> assertTrue(h.room.admitted.isEmpty(), "a node may not announce a user of a domain this server hosts: " + h.room.events),
            () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "only the node's own occupant is known through it"),
            () -> assertTrue(h.sentTo(EAST).isEmpty(), "the dropped announcement is not passed on: " + describe(h.sentTo(EAST))));
    }

    @Test
    @Tag("fmuc-R44")
    public void testLiveAnnouncementOfAnAddressOnAComponentOfThisServerIsNotAdmitted() {
        // Act
        h.receive(h.peerPresence(WEST, "Helper", BOT, ""));

        // Assert
        assertAll(
            () -> assertTrue(h.room.admitted.isEmpty(), "a node may not announce an address on a component of this server: " + h.room.events),
            () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "only the node's own occupant is known through it"));
    }

    @Test
    @Tag("fmuc-R44")
    public void testAnnouncementOfAUserOfAnotherServerIsAdmitted() {
        // Act
        h.receive(h.peerPresence(WEST, "Dee", "dee@west.example/x", ""));

        // Assert
        assertEquals(List.of("Cy", "Dee"), h.room.nicknamesThrough(WEST), "a node may announce a user of another server: the refusal is of this server's users only");
    }

    @Test
    @Tag("fmuc-R44")
    public void testJoinRequestForAUserOfThisServerDoesNotAdmitThatUser() {
        // Arrange
        final JID pier = new JID("pier@chat.west.example");
        h.room.permittedNodes.add(pier);

        // Act
        h.receive(h.joinRequest(pier, "Zoe", ZOE));

        // Assert
        assertTrue(h.room.nicknamesThrough(pier).isEmpty(), "a join request whose occupant is a user of this server does not admit that user: " + h.room.events);
    }

    @Test
    @Tag("fmuc-R44")
    public void testJoinAnswerThatAnnouncesAUserOfThisServerDoesNotAdmitThatUser() {
        // Arrange
        final FMUCTestHarness joining = new FMUCTestHarness();
        joining.room.outboundPeer = NORTH;

        // Act
        joining.federateWithNorth(joining.peerPresence(NORTH, "Zoe", ZOE, ""), joining.peerPresence(NORTH, "Ben", "ben@north.example/desk", ""));

        // Assert
        assertEquals(List.of("Ben"), joining.room.nicknamesThrough(NORTH), "the joined node's answer may not announce a user of this server; its own occupant is admitted");
    }

    @Test
    @Tag("fmuc-R44")
    @Tag("fmuc-R30")
    public void testPrivateMessageToTheNicknameOfARefusedUserOfThisServerIsNotSentToTheNode() {
        // Arrange
        h.receive(h.peerPresence(WEST, "Zoe", ZOE, ""));
        h.forget();

        // Act
        h.handler.propagate(FMUCTestHarness.message("<message type='chat' id='pm-1' from='" + ada.getOccupantJID() + "' to='" + ROOM + "/Zoe'><body>For Zoe only</body></message>"), ada);

        // Assert
        assertTrue(h.sentTo(WEST).isEmpty(), "a node that announced a user of this server cannot receive the private messages sent to that user's nickname: " + describe(h.sentTo(WEST)));
    }

    // --- R30: the room's rule on private messages applies to a remote sender ------------------------------------------

    private void cyWhispersToAda() {
        h.receive("<message type='chat' id='pm-" + UUID.randomUUID() + "' from='" + WEST + "/Cy' to='" + ROOM + "/Ada'><body>A word</body>" + h.fmucElement(cy) + "</message>");
    }

    @Test
    @Tag("fmuc-R30")
    public void testPrivateMessageFromARemoteOccupantIsDeliveredWhereAnyoneMaySendThem() {
        // Arrange
        h.room.privateMessagePolicy = "anyone";

        // Act
        cyWhispersToAda();

        // Assert
        assertEquals(1, h.room.privateDeliveries.size(), "a room that lets anyone send private messages delivers one from a remote occupant to a local one");
        assertSame(ada, h.room.privateDeliveries.get(0).recipient(), "it is delivered to the local occupant it is addressed to");
    }

    @Test
    @Tag("fmuc-R30")
    public void testPrivateMessageFromARemoteOccupantIsNotDeliveredWhereNobodyMaySendThem() {
        // Arrange
        h.room.privateMessagePolicy = "none";

        // Act
        cyWhispersToAda();

        // Assert
        assertTrue(h.room.privateDeliveries.isEmpty(), "the room's rule on who may send private messages applies to a remote sender before delivery to a local occupant");
    }

    @Test
    @Tag("fmuc-R30")
    @Tag("fmuc-R39")
    public void testAnnouncedModeratorRoleDoesNotLetARemoteOccupantSendPrivateMessagesWhereOnlyModeratorsMay() {
        // Arrange
        h.room.privateMessagePolicy = "moderators";
        h.receive(h.peerPresence(WEST, "Cy", cy, "", "moderator", "owner"));
        assertEquals(Role.moderator, h.room.occupant("Cy").getRole(), "scenario: Cy must be shown as a moderator, as its node announced");

        // Act
        cyWhispersToAda();

        // Assert
        assertTrue(h.room.privateDeliveries.isEmpty(), "the role a node announces counts only for voice and the subject (R39), so it does not satisfy the room's rule on private messages");
    }

    // --- R24: nicknames are compared without regard to case -----------------------------------------------------------

    @Test
    @Tag("fmuc-R24")
    public void testAnnouncedNicknameThatDiffersOnlyInCaseFromALocalOccupantsCollides() {
        // Act
        h.receive(h.peerPresence(WEST, "ADA", "ada@west.example/phone", ""));

        // Assert
        final List<Packet> errors = h.sentTo(WEST).stream().filter(stanza -> stanza instanceof Presence && ((Presence) stanza).getType() == Presence.Type.error).collect(Collectors.toList());
        assertAll(
            () -> assertTrue(h.room.admitted.isEmpty(), "a nickname that differs only in case from one held in the room is held: the occupant is not admitted: " + h.room.events),
            () -> assertEquals(1, errors.size(), "the presence is returned to the announcing node: " + describe(h.sentTo(WEST))),
            () -> assertEquals(PacketError.Condition.conflict, errors.get(0).getError().getCondition(), "it is returned as a collision"),
            () -> assertSame(ada, h.room.occupant("Ada"), "the local occupant keeps the nickname"));
    }

    @Test
    @Tag("fmuc-R24")
    public void testAnnouncedNicknameThatDiffersOnlyInCaseFromAnotherNodesOccupantCollides() {
        // Act
        h.receive(h.peerPresence(WEST, "eve", "eve@west.example/x", ""));

        // Assert
        assertAll(
            () -> assertTrue(h.room.admitted.isEmpty(), "a nickname held through another node collides whatever its case: " + h.room.events),
            () -> assertEquals(1, h.sentTo(WEST).stream().filter(stanza -> stanza.getError() != null && stanza.getError().getCondition() == PacketError.Condition.conflict).count(),
                "the collision is returned to the announcing node: " + describe(h.sentTo(WEST))));
    }

    @Test
    @Tag("fmuc-R24")
    @Tag("fmuc-R20")
    public void testRenameToANicknameThatDiffersOnlyInCaseFromAnotherOccupantsIsNotApplied() {
        // Act
        h.receive(h.peerPresence(WEST, "aDa", cy, "<status>Renamed</status>"));

        // Assert
        assertAll(
            () -> assertTrue(h.room.renamed.isEmpty(), "a remote occupant is not renamed to a nickname another occupant holds in another case: " + h.room.events),
            () -> assertTrue(h.room.updated.isEmpty(), "nor is the presence that names it applied: " + h.room.events),
            () -> assertSame(ada, h.room.occupant("Ada"), "the local occupant keeps the nickname"),
            () -> assertNotNull(h.room.occupant("Cy"), "the remote occupant keeps its own nickname"),
            () -> assertTrue(h.sentTo(EAST).isEmpty(), "nothing is passed on to the other nodes: " + describe(h.sentTo(EAST))));
    }

    // --- R15: the grace of one join timeout is given once for each count ------------------------------------------------

    /**
     * Lets time pass, answering the probes that the room sends to a node, so that no further failure is seen.
     */
    private void elapseAnsweringProbes(JID node, Duration duration) {
        final Instant end = h.now().plus(duration);
        while (h.now().isBefore(end)) {
            h.elapse(Duration.ofSeconds(1));
            for (final IQ probe : h.probesTo(node)) {
                h.answerProbe(probe);
            }
            h.outbox.sent.removeIf(FMUCTestHarness::isProbe);
        }
    }

    @Test
    @Tag("fmuc-R15")
    public void testGraceOfOneJoinTimeoutIsGivenOnlyOnceForACount() {
        // Arrange: WEST knows Dee as well as Cy; a failure interrupts the federation; WEST joins again five seconds before
        // the link timeout since the failure, without announcing Dee again.
        final Duration linkTimeout = h.settings.get().linkTimeout();
        final Duration joinTimeout = h.settings.get().joinTimeout();
        h.receive(h.peerPresence(WEST, "Dee", "dee@west.example/x", ""));
        h.localSays(ada, "m-1", "Hello");
        h.returnUndelivered(h.messagesTo(WEST).get(0), PacketError.Condition.remote_server_not_found);
        assertEquals(FMUCFederation.Phase.INTERRUPTED, h.inbound(WEST).getPhase(), "scenario: the failure must interrupt the federation");
        h.elapse(linkTimeout.minusSeconds(5));
        final Instant firstRequest = h.now();
        h.receive(h.joinRequest(WEST, "Cy", cy));
        elapseAnsweringProbes(WEST, joinTimeout.minusSeconds(10));
        final List<String> withinTheGrace = h.room.nicknamesThrough(WEST);

        // Act: a further request, after which the grace of the first request runs out.
        h.receive(h.joinRequest(WEST, "Cy", cy));
        elapseAnsweringProbes(WEST, Duration.between(h.now(), firstRequest.plus(joinTimeout)).plusSeconds(2));

        // Assert
        assertAll(
            () -> assertEquals(List.of("Cy", "Dee"), withinTheGrace, "an occupant that is not announced again is kept for the join timeout after a request that came just before the link timeout"),
            () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "the grace is given once for the count: a further request does not keep the occupant listed for another join timeout"));
    }
}
