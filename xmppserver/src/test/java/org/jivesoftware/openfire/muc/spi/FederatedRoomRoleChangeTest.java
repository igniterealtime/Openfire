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

import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.util.XMPPDateTimeFormat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

/**
 * Verifies that a change of role or affiliation that the room makes after an occupant joined is sent to the rooms
 * that the room is federated with (XEP-0289). The room sends the presence that announces such a change as itself
 * (its self-representation), not as the occupant whose presence changed, so federation must find the occupant from
 * the presence. A presence about an occupant known through another node is still not sent back to that node.
 *
 * The room under test is a room on this server's MUC service that 'quay' (WEST) has joined; Cy is an occupant known
 * through WEST, and Bea is a user of this server who joins the room directly.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomRoleChangeTest
{
    private static final JID WEST = new JID("quay@chat.west.example");
    private static final JID ADA = new JID("ada@" + Fixtures.XMPP_DOMAIN + "/laptop");
    private static final JID BEA = new JID("bea@" + Fixtures.XMPP_DOMAIN + "/laptop");
    private static final String MUC_NS = "http://jabber.org/protocol/muc";
    private static final String MUC_USER_NS = "http://jabber.org/protocol/muc#user";
    private static final String MUC_ADMIN_NS = "http://jabber.org/protocol/muc#admin";

    private static final List<Packet> routed = Collections.synchronizedList(new ArrayList<>());

    private MultiUserChatServiceImpl service;
    private MUCRoom room;

    @BeforeAll
    public static void startServer() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        org.jivesoftware.util.cache.CacheFactory.initialize();
        final XMPPServer server = Fixtures.mockXMPPServer();
        doReturn(mock(MultiUserChatManager.class, withSettings().lenient())).when(server).getMultiUserChatManager();
        final PacketRouter router = mock(PacketRouter.class, invocation -> {
            for (final Object argument : invocation.getArguments()) {
                if (argument instanceof Packet) {
                    routed.add(((Packet) argument).createCopy());
                }
            }
            return null;
        });
        doReturn(router).when(server).getPacketRouter();
        doReturn(mock(org.jivesoftware.openfire.RoutingTable.class, withSettings().lenient())).when(server).getRoutingTable();
        doReturn(org.jivesoftware.openfire.cluster.NodeID.getInstance(new byte[] {1})).when(server).getNodeID();
        //noinspection deprecation
        XMPPServer.setInstance(server);
        MultiUserChatManager.MASTER_KEY.setValue("a-site-key-for-occupant-ids");
    }

    @AfterAll
    public static void stopServer() {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
        Fixtures.clearExistingProperties();
    }

    @BeforeEach
    public void createFederatedRoom() throws Exception {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(true);
        service = new MultiUserChatServiceImpl(1L, "talk", null, false);
        room = new MUCRoom(service, "harbour-" + UUID.randomUUID());
        room.addFirstOwner(ADA.asBareJID());
        room.unlock(Affiliation.owner);
        room.setFmucEnabled(true);
        room.setFmucInboundNodes(Set.of(WEST));
        final Field manager = MultiUserChatServiceImpl.class.getDeclaredField("localMUCRoomManager");
        manager.setAccessible(true);
        final Object localRooms = manager.get(service);
        final Method add = localRooms.getClass().getDeclaredMethod("add", MUCRoom.class);
        add.setAccessible(true);
        add.invoke(localRooms, room);

        // WEST joins the room on behalf of its occupant Cy, and the room answers it, which federates the two.
        final String joinRequest = "<presence xmlns='jabber:client' from='" + WEST + "/Cy' to='" + room.getJID() + "/Cy'>"
            + "<fmuc xmlns='http://isode.com/protocol/fmuc' from='cy@west.example/phone' initial='true' sync_stamp='"
            + XMPPDateTimeFormat.format(new Date()) + "'/>"
            + "<x xmlns='" + MUC_NS + "'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant'/></x></presence>";
        service.processPacket(new Presence(DocumentHelper.parseText(joinRequest).getRootElement(), true));
        assertEquals(List.of("federated"), service.getFmucCoordinator().getFederationStatus(room).stream().map(FederationStatus::getState).collect(Collectors.toList()),
            "scenario: WEST must be federated with the room");

        // Bea joins the room directly, after the federation; her join is sent to WEST.
        final Presence join = new Presence();
        join.setFrom(BEA);
        join.setTo(new JID(room.getJID().getNode(), room.getJID().getDomain(), "Bea"));
        join.addChildElement("x", MUC_NS);
        room.joinRoom("Bea", null, null, BEA, join);
        assertNotNull(awaitPresenceToWest(about("Bea")), "scenario: Bea's join must be sent to WEST: " + FMUCTestHarness.describe(routedTo(WEST)));
        routed.clear();
    }

    @AfterEach
    public void tearDown() {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
        service.getFmucCoordinator().stop();
        routed.clear();
    }

    /** An owner of the room changes an occupant's role or affiliation, as a client asks for it with XEP-0045's admin use case. */
    private void ownerChanges(final String attribute, final String value, final String targetAttribute, final String target) throws Exception {
        final IQ request = new IQ(IQ.Type.set, "admin-" + UUID.randomUUID());
        request.setFrom(ADA);
        request.setTo(room.getJID());
        request.setChildElement("query", MUC_ADMIN_NS).addElement("item").addAttribute(targetAttribute, target).addAttribute(attribute, value);
        room.getIQAdminHandler().handleIQ(request, null);
    }

    private Predicate<Presence> about(final String nickname) {
        return presence -> new JID(room.getJID().getNode(), room.getJID().getDomain(), nickname).equals(presence.getFrom());
    }

    private static Predicate<Presence> withItem(final String attribute, final String value) {
        return presence -> {
            final Element item = FMUCTestHarness.item(presence);
            return item != null && value.equals(item.attributeValue(attribute));
        };
    }

    private List<Packet> routedTo(final JID address) {
        synchronized (routed) {
            return routed.stream().filter(packet -> packet.getTo() != null && address.equals(packet.getTo().asBareJID())).collect(Collectors.toList());
        }
    }

    private List<Presence> presencesToWest(final Predicate<Presence> matching) {
        return routedTo(WEST).stream().filter(packet -> packet instanceof Presence).map(packet -> (Presence) packet).filter(matching).collect(Collectors.toList());
    }

    /** Waits for a presence that the FMUC send thread sends to WEST, as it sends after the room returns. */
    private Presence awaitPresenceToWest(final Predicate<Presence> matching) throws InterruptedException {
        final long until = System.currentTimeMillis() + 5_000;
        List<Presence> found = presencesToWest(matching);
        while (found.isEmpty() && System.currentTimeMillis() < until) {
            Thread.sleep(20);
            found = presencesToWest(matching);
        }
        return found.isEmpty() ? null : found.get(0);
    }

    @Test
    @Tag("fmuc-R38")
    public void roleChangedAfterTheJoinIsSentToThePeer() throws Exception {
        // Act: the owner makes Bea a moderator; the room sends her new presence as itself.
        ownerChanges("role", "moderator", "nick", "Bea");

        // Assert
        final Presence sent = awaitPresenceToWest(about("Bea").and(withItem("role", "moderator")));
        assertNotNull(sent, "a role change made after the join is sent to the peer: " + FMUCTestHarness.describe(routedTo(WEST)));
        assertEquals(BEA.toString(), FMUCTestHarness.fmucAttribute(sent, "from"), "the presence names the occupant whose role changed as its author, not the room");
    }

    @Test
    @Tag("fmuc-R38")
    public void affiliationChangedAfterTheJoinIsSentToThePeer() throws Exception {
        // Act: the owner makes Bea an admin, which also makes her a moderator.
        ownerChanges("affiliation", "admin", "jid", BEA.toBareJID());

        // Assert
        final Presence sent = awaitPresenceToWest(about("Bea").and(withItem("affiliation", "admin")));
        assertNotNull(sent, "an affiliation change made after the join is sent to the peer: " + FMUCTestHarness.describe(routedTo(WEST)));
        assertEquals(BEA.toString(), FMUCTestHarness.fmucAttribute(sent, "from"), "the presence names the occupant whose affiliation changed as its author, not the room");
    }

    @Test
    @Tag("fmuc-R22")
    public void presenceTheRoomSendsAboutARemoteOccupantIsNotSentBackToItsNode() throws Exception {
        // Arrange
        final MUCOccupant cy = room.getOccupantsByNickname("Cy").get(0);
        assertTrue(cy.isRemoteFmuc(), "scenario: Cy must be known through WEST");

        // Act: the room sends Cy's presence as itself; then, so that there is something to wait for on the same link,
        // the owner changes Bea's role.
        room.send(cy.getPresence(), room.getSelfRepresentation());
        ownerChanges("role", "moderator", "nick", "Bea");

        // Assert
        assertNotNull(awaitPresenceToWest(about("Bea").and(withItem("role", "moderator"))), "scenario: Bea's role change must reach WEST: " + FMUCTestHarness.describe(routedTo(WEST)));
        assertAll(
            () -> assertFalse(presencesToWest(about("Cy")).stream().findAny().isPresent(), "a presence about an occupant known through WEST is not sent back to WEST: " + FMUCTestHarness.describe(routedTo(WEST))),
            () -> assertEquals(1, presencesToWest(about("Bea")).size(), "only Bea's presence is sent to WEST: " + FMUCTestHarness.describe(routedTo(WEST))));
    }
}
