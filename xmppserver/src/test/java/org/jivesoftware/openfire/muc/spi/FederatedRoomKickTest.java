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
import org.jivesoftware.openfire.muc.Role;
import org.jivesoftware.util.XMPPDateTimeFormat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

/**
 * Verifies, on a room of a group chat service with its FMUC coordinator, the kicks that cross a federation
 * (XEP-0289 section 5.5): a kick that a federated room announces for a local user, by an occupant known there as a
 * moderator, removes the user as a kick does (R87); a local moderator's kick of an occupant of another room is relayed
 * to that room, and the occupant is removed here only when that room reports it gone (R88); and what another room announces of its occupants' affiliations never changes the room's own
 * affiliation lists (R39).
 *
 * The room under test has Ada as its owner and has been joined by 'quay' (WEST) for Cy; Bea is a user of this server
 * who joins the room directly.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomKickTest
{
    private static final JID WEST = new JID("quay@chat.west.example");
    private static final JID ADA = new JID("ada@" + Fixtures.XMPP_DOMAIN + "/laptop");
    private static final JID BEA = new JID("bea@" + Fixtures.XMPP_DOMAIN + "/laptop");
    private static final String CY = "cy@west.example/phone";
    private static final String MO = "mo@west.example/desk";
    private static final String FMUC_NS = FMUCTestHarness.FMUC_NS;
    private static final String MUC_NS = FMUCTestHarness.MUC_NS;
    private static final String MUC_USER_NS = FMUCTestHarness.MUC_USER_NS;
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
        fromWest("<presence xmlns='jabber:client' from='" + WEST + "/Cy' to='" + room.getJID() + "/Cy'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + CY + "' initial='true' sync_stamp='" + XMPPDateTimeFormat.format(new Date()) + "'/>"
            + "<x xmlns='" + MUC_NS + "'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant'/></x></presence>");
        assertEquals(List.of("federated"), service.getFmucCoordinator().getFederationStatus(room).stream().map(FederationStatus::getState).collect(Collectors.toList()),
            "scenario: WEST must be federated with the room");

        // Ada, the owner, and Bea join the room directly.
        joins(ADA, "Ada");
        joins(BEA, "Bea");
        assertEquals(Role.moderator, room.getOccupantsByNickname("Ada").get(0).getRole(), "scenario: Ada, an owner, must be a moderator");
        routed.clear();
    }

    @AfterEach
    public void tearDown() {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
        service.getFmucCoordinator().stop();
        routed.clear();
    }

    private void fromWest(final String xml) throws Exception {
        service.processPacket(new Presence(DocumentHelper.parseText(xml).getRootElement(), true));
    }

    private void joins(final JID user, final String nickname) throws Exception {
        final Presence join = new Presence();
        join.setFrom(user);
        join.setTo(new JID(room.getJID().getNode(), room.getJID().getDomain(), nickname));
        join.addChildElement("x", MUC_NS);
        room.joinRoom(nickname, null, null, user, join);
    }

    /** WEST announces one of its occupants, with a role and an affiliation. */
    private void westAnnounces(final String nickname, final String user, final String role, final String affiliation) throws Exception {
        fromWest("<presence xmlns='jabber:client' from='" + WEST + "/" + nickname + "' to='" + room.getJID() + "/" + nickname + "'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + user + "' sync_stamp='" + XMPPDateTimeFormat.format(new Date()) + "'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='" + affiliation + "' role='" + role + "'/></x></presence>");
    }

    private boolean isOccupant(final String nickname) {
        return room.getOccupants().stream().anyMatch(occupant -> nickname.equals(occupant.getNickname()));
    }

    private List<Packet> routedTo(final JID address, final boolean bare) {
        synchronized (routed) {
            return routed.stream().filter(packet -> packet.getTo() != null && address.equals(bare ? packet.getTo().asBareJID() : packet.getTo())).collect(Collectors.toList());
        }
    }

    /** Waits for a presence that the FMUC send thread sends to WEST, as it sends after the room returns. */
    private Presence awaitPresenceToWest(final Predicate<Presence> matching) throws InterruptedException {
        final long until = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < until) {
            final List<Presence> found = routedTo(WEST, true).stream().filter(Presence.class::isInstance).map(Presence.class::cast).filter(matching).collect(Collectors.toList());
            if (!found.isEmpty()) {
                return found.get(0);
            }
            Thread.sleep(20);
        }
        return null;
    }

    private static List<String> statusCodes(final Presence presence) {
        return FMUCTestHarness.statusCodes(presence);
    }

    @Test
    @Tag("fmuc-R87")
    public void kickAnnouncedByAModeratorOfTheJoiningRoomRemovesTheUserAsAKick() throws Exception {
        // Arrange
        westAnnounces("Mo", MO, "moderator", "owner");

        // Act
        fromWest("<presence xmlns='jabber:client' type='unavailable' from='" + WEST + "/Bea' to='" + room.getJID() + "/Bea'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + BEA + "' sync_stamp='" + XMPPDateTimeFormat.format(new Date()) + "'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='none'><actor nick='Mo'/><reason>Out</reason></item><status code='307'/></x></presence>");

        // Assert
        final List<Presence> toBea = routedTo(BEA, false).stream().filter(Presence.class::isInstance).map(Presence.class::cast)
            .filter(presence -> presence.getType() == Presence.Type.unavailable).collect(Collectors.toList());
        assertFalse(isOccupant("Bea"), "a user kicked by a moderator of an admitted room is removed from the room");
        assertEquals(1, toBea.size(), "the user is sent its own unavailable presence: " + FMUCTestHarness.describe(routedTo(BEA, false)));
        final Element item = FMUCTestHarness.item(toBea.get(0));
        assertAll(
            () -> assertTrue(statusCodes(toBea.get(0)).containsAll(List.of("307", "110")), "as a kick of itself (307 and 110): " + toBea.get(0).toXML()),
            () -> assertEquals("Mo", item.element("actor") == null ? null : item.element("actor").attributeValue("nick"), "naming the moderator who kicked it"),
            () -> assertEquals("Out", item.elementText("reason"), "with the reason given"));
    }

    /** Ada, the owner, kicks Cy, the occupant known through WEST, as a client asks. */
    private IQ adaKicksCy() throws Exception {
        final IQ request = new IQ(IQ.Type.set, "kick-" + UUID.randomUUID());
        request.setFrom(ADA);
        request.setTo(room.getJID());
        request.setChildElement("query", MUC_ADMIN_NS).addElement("item").addAttribute("nick", "Cy").addAttribute("role", "none").addElement("reason").setText("Out");
        room.getIQAdminHandler().handleIQ(request, room.getOccupantsByNickname("Ada").get(0));
        return request;
    }

    private List<IQ> answersTo(final IQ request) {
        return routedTo(ADA, false).stream().filter(IQ.class::isInstance).map(IQ.class::cast)
            .filter(answer -> request.getID().equals(answer.getID())).collect(Collectors.toList());
    }

    private List<String> federationStates() {
        return service.getFmucCoordinator().getFederationStatus(room).stream().map(FederationStatus::getState).collect(Collectors.toList());
    }

    @Test
    @Tag("fmuc-R88")
    public void moderatorsKickOfAnOccupantOfTheJoiningRoomIsRelayedToIt() throws Exception {
        // Act
        final IQ request = adaKicksCy();

        // Assert
        final Presence relayed = awaitPresenceToWest(presence -> presence.getType() == Presence.Type.unavailable && statusCodes(presence).contains("307"));
        final List<IQ> answers = answersTo(request);
        assertNotNull(relayed, "the kick is sent to the room through which the occupant is known: " + FMUCTestHarness.describe(routedTo(WEST, true)));
        final Element actor = FMUCTestHarness.item(relayed).element("actor");
        assertAll(
            () -> assertEquals(CY, FMUCTestHarness.fmucAttribute(relayed, "from"), "naming the kicked user as its author"),
            () -> assertEquals("Ada", actor == null ? null : actor.attributeValue("nick"), "and the moderator who kicked as its actor"),
            () -> assertTrue(isOccupant("Cy"), "the occupant stays here until its room reports it gone"),
            () -> assertEquals(List.of("federated"), federationStates(), "the federation does not end at the moment of the kick"),
            () -> assertTrue(answers.isEmpty(), "the moderator's request is not answered while the occupant is still in the room (XEP-0045 section 8.2): " + FMUCTestHarness.describe(answers)));
    }

    @Test
    @Tag("fmuc-R88")
    public void relayedKickRemovesTheOccupantWhenItsRoomReportsTheKick() throws Exception {
        // Arrange
        final IQ request = adaKicksCy();
        assertNotNull(awaitPresenceToWest(presence -> presence.getType() == Presence.Type.unavailable), "scenario: the kick must be relayed to WEST");
        routed.clear();

        // Act: WEST carries out the kick and announces Cy's leave as a kick.
        fromWest("<presence xmlns='jabber:client' type='unavailable' from='" + WEST + "/Cy' to='" + room.getJID() + "/Cy'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + CY + "' sync_stamp='" + XMPPDateTimeFormat.format(new Date()) + "'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='none'><actor nick='Ada'/><reason>Out</reason></item><status code='307'/></x></presence>");

        // Assert
        final long until = System.currentTimeMillis() + 5_000;
        while (isOccupant("Cy") && System.currentTimeMillis() < until) {
            Thread.sleep(20);
        }
        final List<Presence> leaveShownToAda = routedTo(ADA, false).stream().filter(Presence.class::isInstance).map(Presence.class::cast)
            .filter(presence -> presence.getType() == Presence.Type.unavailable && presence.getFrom() != null && "Cy".equals(presence.getFrom().getResource()))
            .collect(Collectors.toList());
        final List<IQ> answers = answersTo(request);
        assertAll(
            () -> assertEquals(1, answers.size(), "the moderator's request is answered once the occupant has left: " + FMUCTestHarness.describe(routedTo(ADA, false))),
            () -> assertEquals(IQ.Type.result, answers.get(0).getType(), "with success, as for a kick of a local occupant (XEP-0045 section 8.2)"),
            () -> assertFalse(isOccupant("Cy"), "the occupant is removed once its room reports it gone"),
            () -> assertEquals(1, leaveShownToAda.size(), "the moderator is shown the occupant leaving: " + FMUCTestHarness.describe(routedTo(ADA, false))),
            () -> assertTrue(statusCodes(leaveShownToAda.get(0)).contains("307"), "as kicked: " + leaveShownToAda.get(0).toXML()),
            () -> assertFalse(federationStates().contains("federated"), "the federation with the joining room ends with its last occupant, as for any leave: " + federationStates()));
    }

    @Test
    @Tag("fmuc-R88")
    public void moderatorIsToldWhenTheOccupantsRoomRefusesTheKick() throws Exception {
        // Arrange
        final IQ request = adaKicksCy();
        final Presence kick = awaitPresenceToWest(presence -> presence.getType() == Presence.Type.unavailable && statusCodes(presence).contains("307"));
        assertNotNull(kick, "scenario: the kick must be relayed to WEST");
        routed.clear();

        // Act: WEST refuses the kick, as a room does whose settings do not carry out kicks from other rooms.
        service.processPacket(new Presence(DocumentHelper.parseText("<presence xmlns='jabber:client' type='error' id='" + kick.getID() + "' from='" + kick.getTo() + "' to='" + kick.getFrom() + "'>"
            + "<error type='cancel'><not-allowed xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></presence>").getRootElement(), true));

        // Assert
        final List<Message> toAda = routedTo(ADA, false).stream().filter(Message.class::isInstance).map(Message.class::cast).collect(Collectors.toList());
        final List<IQ> answers = answersTo(request);
        assertEquals(1, toAda.size(), "the moderator is sent one message: " + FMUCTestHarness.describe(routedTo(ADA, false)));
        assertAll(
            () -> assertEquals(1, answers.size(), "the moderator's request is answered once: " + FMUCTestHarness.describe(routedTo(ADA, false))),
            () -> assertEquals(org.xmpp.packet.PacketError.Condition.not_allowed, answers.get(0).getError() == null ? null : answers.get(0).getError().getCondition(), "with 'not-allowed', as the kick was not carried out"),
            () -> assertEquals(room.getJID(), toAda.get(0).getFrom(), "from the room"),
            () -> assertEquals(Message.Type.groupchat, toAda.get(0).getType(), "shown in the room"),
            () -> assertTrue(toAda.get(0).getBody() != null && toAda.get(0).getBody().contains("Cy") && toAda.get(0).getBody().contains(WEST.toBareJID()),
                "naming the occupant and the room that did not carry out the kick: " + toAda.get(0).getBody()),
            () -> assertTrue(isOccupant("Cy"), "the occupant stays in the room, as in its own"),
            () -> assertEquals(List.of("federated"), federationStates(), "the federation goes on"));
    }

    @Test
    @Tag("fmuc-R39")
    public void affiliationsAnnouncedByAnotherRoomDoNotChangeTheAffiliationLists() throws Exception {
        // Arrange
        final Set<JID> owners = Set.copyOf(room.getOwners());
        final Set<JID> admins = Set.copyOf(room.getAdmins());
        final Set<JID> members = Set.copyOf(room.getMembers());

        // Act: WEST announces Mo as an owner, then as an admin, then Cy as a member.
        westAnnounces("Mo", MO, "moderator", "owner");
        westAnnounces("Mo", MO, "moderator", "admin");
        westAnnounces("Cy", CY, "participant", "member");

        // Assert
        final MUCOccupant mo = room.getOccupantsByNickname("Mo").get(0);
        assertAll(
            () -> assertEquals(Affiliation.admin, mo.getAffiliation(), "scenario: the announced affiliation must be shown"),
            () -> assertEquals(owners, Set.copyOf(room.getOwners()), "the room's owners are unchanged"),
            () -> assertEquals(admins, Set.copyOf(room.getAdmins()), "the room's admins are unchanged"),
            () -> assertEquals(members, Set.copyOf(room.getMembers()), "the room's members are unchanged"),
            () -> assertEquals(Affiliation.none, room.getAffiliation(new JID(MO)), "the room gives the announced user no affiliation of its own"));
    }

    @Test
    @Tag("fmuc-R87")
    public void userWhoseKickIsNotCarriedOutIsToldByTheRoom() throws Exception {
        // Arrange
        final MUCOccupant bea = room.getOccupantsByNickname("Bea").get(0);

        // Act
        new org.jivesoftware.openfire.muc.MUCRoomFMUCAdapter(room).tellOfRemoteKick(bea, WEST, "Mo");

        // Assert
        final List<Message> toBea = routedTo(BEA, false).stream().filter(Message.class::isInstance).map(Message.class::cast).collect(Collectors.toList());
        assertEquals(1, toBea.size(), "the user is sent one message: " + FMUCTestHarness.describe(routedTo(BEA, false)));
        assertAll(
            () -> assertEquals(room.getJID(), toBea.get(0).getFrom(), "from the room"),
            () -> assertEquals(Message.Type.groupchat, toBea.get(0).getType(), "shown in the room"),
            () -> assertTrue(toBea.get(0).getBody() != null && toBea.get(0).getBody().contains(WEST.toBareJID()) && toBea.get(0).getBody().contains("Mo"),
                "naming the other room and the moderator: " + toBea.get(0).getBody()),
            () -> assertTrue(isOccupant("Bea"), "the user stays in the room"),
            () -> assertNull(toBea.get(0).getChildElement("fmuc", FMUC_NS), "the message carries nothing of the federation"));
    }
}
