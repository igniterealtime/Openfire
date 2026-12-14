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
    private static final JID DEE = new JID("dee@third.example/tab");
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

    /** An occupant of the room asks, as a client does, for a change of the role of the occupant with a nickname. */
    private IQ asksForRole(final JID asker, final String askerNickname, final String nickname, final String role) throws Exception {
        final IQ request = new IQ(IQ.Type.set, "role-" + UUID.randomUUID());
        request.setFrom(asker);
        request.setTo(room.getJID());
        request.setChildElement("query", MUC_ADMIN_NS).addElement("item").addAttribute("nick", nickname).addAttribute("role", role);
        final MUCOccupant actor = room.getOccupants().stream().filter(occupant -> !occupant.isRemoteFmuc() && askerNickname.equals(occupant.getNickname())).findFirst().orElseThrow();
        room.getIQAdminHandler().handleIQ(request, actor);
        return request;
    }

    private List<Presence> kicksSentToWest() {
        return routedTo(WEST, true).stream().filter(Presence.class::isInstance).map(Presence.class::cast)
            .filter(presence -> presence.getType() == Presence.Type.unavailable && statusCodes(presence).contains("307")).collect(Collectors.toList());
    }

    @Test
    @Tag("fmuc-R88")
    public void kickOfTheNicknameOfAUserWhoJoinedDirectlyRemovesThatOccupantAndNotTheOneKnownThroughTheJoiningRoom() throws Exception {
        // Arrange: a user of a third domain is in WEST's room as DeeW, and joins this room directly, from the same client, as Dee.
        westAnnounces("DeeW", DEE.toString(), "participant", "none");
        joins(DEE, "Dee");
        assertTrue(isOccupant("DeeW") && isOccupant("Dee"), "scenario: the user must be in the room both ways: " + room.getOccupants());
        routed.clear();

        // Act
        final IQ request = asksForRole(ADA, "Ada", "Dee", "none");

        // Assert
        Thread.sleep(300); // Long enough for a kick, were one relayed, to be sent to WEST.
        assertAll(
            () -> assertFalse(isOccupant("Dee"), "the occupant that the moderator named, which joined directly, is removed"),
            () -> assertTrue(isOccupant("DeeW"), "the occupant known through WEST, which the moderator did not name, stays"),
            () -> assertTrue(kicksSentToWest().stream().noneMatch(kick -> "DeeW".equals(kick.getFrom().getResource())), "no kick of the other nickname is sent to WEST: " + FMUCTestHarness.describe(routedTo(WEST, true))),
            () -> assertEquals(1, answersTo(request).size(), "the moderator's request is answered at once: " + FMUCTestHarness.describe(routedTo(ADA, false))),
            () -> assertEquals(IQ.Type.result, answersTo(request).get(0).getType(), "with success"));
    }

    @Test
    @Tag("fmuc-R18")
    public void kickOfAUserWhoJoinedDirectlyIsAnnouncedToTheJoiningRoomAsThatUsersLeave() throws Exception {
        // Act: Ada kicks Bea, who joined this room directly.
        asksForRole(ADA, "Ada", "Bea", "none");

        // Assert
        final Presence announced = awaitPresenceToWest(presence -> presence.getType() == Presence.Type.unavailable && "Bea".equals(presence.getFrom().getResource()));
        assertNotNull(announced, "the leave of the kicked user is sent to WEST: " + FMUCTestHarness.describe(routedTo(WEST, true)));
        assertAll(
            () -> assertEquals(BEA.toString(), FMUCTestHarness.fmucAttribute(announced, "from"), "naming the kicked user, not the moderator, as the occupant that left"),
            () -> assertTrue(statusCodes(announced).contains("307"), "as a kick: " + announced.toXML()));
    }

    @Test
    @Tag("fmuc-R18")
    public void banOfAUserWhoJoinedDirectlyIsAnnouncedToTheJoiningRoomAsThatUsersLeave() throws Exception {
        // Act: Ada bans Bea, who joined this room directly.
        final IQ request = new IQ(IQ.Type.set, "ban-" + UUID.randomUUID());
        request.setFrom(ADA);
        request.setTo(room.getJID());
        request.setChildElement("query", MUC_ADMIN_NS).addElement("item").addAttribute("nick", "Bea").addAttribute("affiliation", "outcast");
        room.getIQAdminHandler().handleIQ(request, room.getOccupantByFullJID(ADA));

        // Assert
        final Presence announced = awaitPresenceToWest(presence -> presence.getType() == Presence.Type.unavailable && "Bea".equals(presence.getFrom().getResource()));
        assertNotNull(announced, "the leave of the banned user is sent to WEST, so that it does not go on listing the user: " + FMUCTestHarness.describe(routedTo(WEST, true)));
        assertEquals(BEA.toString(), FMUCTestHarness.fmucAttribute(announced, "from"), "naming the banned user as the occupant that left");
    }

    @Test
    @Tag("fmuc-R88")
    public void kickOfTheNicknameKnownThroughTheJoiningRoomIsRelayedAndLeavesTheSameUsersDirectOccupant() throws Exception {
        // Arrange
        westAnnounces("DeeW", DEE.toString(), "participant", "none");
        joins(DEE, "Dee");
        routed.clear();

        // Act
        final IQ request = asksForRole(ADA, "Ada", "DeeW", "none");

        // Assert
        final Presence relayed = awaitPresenceToWest(presence -> presence.getType() == Presence.Type.unavailable && statusCodes(presence).contains("307"));
        assertNotNull(relayed, "the kick is sent to WEST: " + FMUCTestHarness.describe(routedTo(WEST, true)));
        assertAll(
            () -> assertEquals("DeeW", relayed.getFrom().getResource(), "for the nickname that the moderator named"),
            () -> assertTrue(isOccupant("Dee"), "the occupant with which the same user joined directly, which the moderator did not name, stays"),
            () -> assertTrue(isOccupant("DeeW"), "the occupant known through WEST stays until WEST reports it gone"),
            () -> assertTrue(answersTo(request).isEmpty(), "the moderator's request waits for WEST: " + FMUCTestHarness.describe(routedTo(ADA, false))));
    }

    @Test
    @Tag("fmuc-R40")
    public void roleChangeOfTheNicknameKnownThroughTheJoiningRoomIsRefusedAndLeavesTheSameUsersDirectOccupant() throws Exception {
        // Arrange
        westAnnounces("DeeW", DEE.toString(), "participant", "none");
        joins(DEE, "Dee");
        final MUCOccupant direct = room.getOccupantByFullJID(DEE);

        // Act & Assert
        org.junit.jupiter.api.Assertions.assertThrows(org.jivesoftware.openfire.muc.NotAllowedException.class, () -> asksForRole(ADA, "Ada", "DeeW", "moderator"),
            "a change of the role of an occupant known through another room is refused, also when its user is in the room directly as well");
        assertEquals(Role.participant, direct.getRole(), "the role of the occupant that the moderator did not name is not changed in its place");
    }

    /** Ada, the owner, kicks a user by real address, as a client asks. */
    private IQ adaKicksByAddress(final String address) throws Exception {
        final IQ request = new IQ(IQ.Type.set, "kick-" + UUID.randomUUID());
        request.setFrom(ADA);
        request.setTo(room.getJID());
        request.setChildElement("query", MUC_ADMIN_NS).addElement("item").addAttribute("jid", address).addAttribute("role", "none");
        room.getIQAdminHandler().handleIQ(request, room.getOccupantsByNickname("Ada").get(0));
        return request;
    }

    @Test
    @Tag("fmuc-R40")
    @Tag("fmuc-R88")
    public void kickByBareAddressOfAUserInTheRoomBothWaysRemovesTheDirectOccupantAndRelaysTheOther() throws Exception {
        // Arrange: a user of a third domain is in WEST's room as DeeW, and joins this room directly as Dee.
        westAnnounces("DeeW", DEE.toString(), "participant", "none");
        joins(DEE, "Dee");
        routed.clear();

        // Act
        final IQ request = adaKicksByAddress(DEE.toBareJID());

        // Assert
        final Presence relayed = awaitPresenceToWest(presence -> presence.getType() == Presence.Type.unavailable && statusCodes(presence).contains("307"));
        assertNotNull(relayed, "the kick of the occupant known through WEST is sent to WEST: " + FMUCTestHarness.describe(routedTo(WEST, true)));
        assertAll(
            () -> assertEquals("DeeW", relayed.getFrom().getResource(), "for that occupant"),
            () -> assertFalse(isOccupant("Dee"), "the occupant that joined directly is removed at once"),
            () -> assertTrue(isOccupant("DeeW"), "the occupant known through WEST stays until WEST reports it gone"),
            () -> assertTrue(answersTo(request).isEmpty(), "the moderator's request waits for WEST: " + FMUCTestHarness.describe(routedTo(ADA, false))));

        // Act: WEST carries out the kick.
        fromWest("<presence xmlns='jabber:client' type='unavailable' from='" + WEST + "/DeeW' to='" + room.getJID() + "/DeeW'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + DEE + "' sync_stamp='" + XMPPDateTimeFormat.format(new Date()) + "'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='none'><actor nick='Ada'/></item><status code='307'/></x></presence>");

        // Assert
        FMUCTestHarness.awaitFromAnotherThread(() -> answersTo(request), answers -> !answers.isEmpty());
        assertAll(
            () -> assertFalse(isOccupant("DeeW"), "the occupant known through WEST leaves when WEST reports it"),
            () -> assertEquals(1, answersTo(request).size(), "the moderator's request is answered once: " + FMUCTestHarness.describe(routedTo(ADA, false))),
            () -> assertEquals(IQ.Type.result, answersTo(request).get(0).getType(), "with success, once every occupant of the user has left"));
    }

    @Test
    @Tag("fmuc-R40")
    @Tag("fmuc-R88")
    public void kickByBareAddressOfAUserInTheRoomBothWaysIsRefusedWholeWhenTheOtherRoomCannotBeReached() throws Exception {
        // Arrange: DeeW is known through WEST, whose link then fails, so its occupants stay listed; Dee joins directly.
        westAnnounces("DeeW", DEE.toString(), "participant", "none");
        joins(DEE, "Dee");
        final FMUCHandler handler = service.getFmucCoordinator().handlerFor(room);
        handler.getInboundFederations().stream().filter(federation -> federation.getPeer().equals(WEST)).findFirst().orElseThrow()
            .failure(FMUCCause.PROBE_TIMEOUT, java.time.Instant.now(), FMUCSettings.defaults());
        routed.clear();

        // Act & Assert
        org.junit.jupiter.api.Assertions.assertThrows(org.jivesoftware.openfire.muc.NotAllowedException.class,
            () -> adaKicksByAddress(DEE.toBareJID()),
            "a kick that cannot reach every occupant of the user is refused, so that success is never reported while one stays");
        Thread.sleep(300); // Long enough for a kick, were one relayed, to be sent to WEST.
        assertAll(
            () -> assertTrue(isOccupant("Dee"), "the occupant that joined directly is not removed for part of a refused request"),
            () -> assertTrue(kicksSentToWest().isEmpty(), "no kick is sent: " + FMUCTestHarness.describe(routedTo(WEST, true))));
    }

    @Test
    @Tag("fmuc-R40")
    public void kickByFullAddressOfAUserInTheRoomBothWaysRemovesOnlyTheDirectOccupant() throws Exception {
        // Arrange: WEST announces the same full address that the user joins this room with directly.
        westAnnounces("DeeW", DEE.toString(), "participant", "none");
        joins(DEE, "Dee");
        routed.clear();

        // Act
        final IQ request = adaKicksByAddress(DEE.toString());

        // Assert
        Thread.sleep(300); // Long enough for a kick, were one relayed, to be sent to WEST.
        assertAll(
            () -> assertFalse(isOccupant("Dee"), "the full address names the occupant that joined directly, which is removed"),
            () -> assertTrue(isOccupant("DeeW"), "the occupant known through WEST stays"),
            () -> assertTrue(kicksSentToWest().stream().noneMatch(kick -> "DeeW".equals(kick.getFrom().getResource())), "no kick is sent to WEST: " + FMUCTestHarness.describe(routedTo(WEST, true))),
            () -> assertEquals(IQ.Type.result, answersTo(request).get(0).getType(), "the request is answered at once with success"));
    }

    @Test
    @Tag("fmuc-R40")
    public void serverKickByBareAddressOfAUserInTheRoomBothWaysRemovesOnlyTheDirectOccupant() throws Exception {
        // Arrange
        westAnnounces("DeeW", DEE.toString(), "participant", "none");
        joins(DEE, "Dee");
        routed.clear();

        // Act: the server itself removes the user, as for an idle user, without a moderator.
        room.kickOccupant(DEE.asBareJID(), room.getSelfRepresentation().getAffiliation(), room.getSelfRepresentation().getRole(), null, null, null);

        // Assert
        Thread.sleep(300); // Long enough for a kick, were one relayed, to be sent to WEST.
        assertAll(
            () -> assertFalse(isOccupant("Dee"), "the occupant that joined directly is removed"),
            () -> assertTrue(isOccupant("DeeW"), "the occupant known through WEST, which its own server governs, stays"),
            () -> assertTrue(kicksSentToWest().stream().noneMatch(kick -> "DeeW".equals(kick.getFrom().getResource())), "no kick is sent to WEST: " + FMUCTestHarness.describe(routedTo(WEST, true))));
    }

    @Test
    @Tag("fmuc-R88")
    public void moderatorWhomTheJoiningRoomAlsoAnnouncedCanKickAnOccupantOfThatRoom() throws Exception {
        // Arrange: WEST announces the address of an admin of this room, who then joins directly and is a moderator here.
        westAnnounces("DeeW", DEE.toString(), "participant", "none");
        room.addAdmin(DEE.asBareJID(), Affiliation.owner);
        joins(DEE, "Dee");
        assertEquals(Role.moderator, room.getOccupantByFullJID(DEE).getRole(), "scenario: the user who joined directly must be a moderator");
        routed.clear();

        // Act
        asksForRole(DEE, "Dee", "Cy", "none");

        // Assert
        final Presence relayed = awaitPresenceToWest(presence -> presence.getType() == Presence.Type.unavailable && statusCodes(presence).contains("307"));
        assertNotNull(relayed, "the kick of a moderator who joined directly is relayed, whatever another room announced under the moderator's address: " + FMUCTestHarness.describe(routedTo(WEST, true)));
        final Element actor = FMUCTestHarness.item(relayed).element("actor");
        assertEquals("Dee", actor == null ? null : actor.attributeValue("nick"), "naming the moderator by the nickname it joined with");
    }

    @Test
    @Tag("fmuc-R24")
    public void userCannotJoinUnderANicknameThatTheJoiningRoomAnnouncedForTheSameBareAddress() throws Exception {
        // Arrange: WEST announces a user of a third domain under the nickname Dee.
        westAnnounces("Dee", "dee@third.example/phone", "participant", "none");
        assertTrue(isOccupant("Dee"), "scenario: the occupant that WEST announced must be admitted");

        // Act: the same user joins this room directly, from another client, under that nickname.
        Exception refusal = null;
        try {
            joins(DEE, "Dee");
        } catch (final Exception e) {
            refusal = e;
        }

        // Assert
        final Exception thrown = refusal;
        final List<MUCOccupant> holders = room.getOccupants().stream().filter(occupant -> "Dee".equals(occupant.getNickname())).collect(Collectors.toList());
        assertAll(
            () -> assertTrue(thrown instanceof org.jivesoftware.openfire.user.UserAlreadyExistsException, "the join is refused as a nickname in use: " + thrown),
            () -> assertEquals(1, holders.size(), "a nickname is not shared by a user who joined directly and an occupant known through another room: " + holders),
            () -> assertTrue(holders.get(0).isRemoteFmuc(), "the occupant that WEST announced keeps the nickname"));
    }

    @Test
    @Tag("fmuc-R24")
    public void userCannotChangeToANicknameThatTheJoiningRoomAnnouncedForTheSameBareAddress() throws Exception {
        // Arrange: WEST announces a user of a third domain as DeeW; the same user joins this room directly as Dee.
        westAnnounces("DeeW", "dee@third.example/phone", "participant", "none");
        joins(DEE, "Dee");
        routed.clear();

        // Act: the user asks, from the client that joined directly, for the nickname that WEST announced.
        final Presence change = new Presence();
        change.setFrom(DEE);
        change.setTo(new JID(room.getJID().getNode(), room.getJID().getDomain(), "DeeW"));
        service.processPacket(change);

        // Assert
        final List<Packet> errors = routedTo(DEE, false).stream().filter(packet -> packet.getError() != null).collect(Collectors.toList());
        assertAll(
            () -> assertEquals(1, room.getOccupants().stream().filter(occupant -> "DeeW".equals(occupant.getNickname())).count(), "the nickname is still held by one occupant: " + room.getOccupants()),
            () -> assertTrue(room.getOccupants().stream().anyMatch(occupant -> !occupant.isRemoteFmuc() && "Dee".equals(occupant.getNickname())), "the user keeps the nickname it joined with"),
            () -> assertEquals(1, errors.size(), "the user is told that the change was refused: " + FMUCTestHarness.describe(routedTo(DEE, false))),
            () -> assertEquals(org.xmpp.packet.PacketError.Condition.conflict, errors.get(0).getError().getCondition(), "as a nickname that is taken"));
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

    @Test
    @Tag("fmuc-R88")
    public void kickOfAUserKnownThroughTwoRoomsIsRefusedWhenOneOfThemCannotBeReached() throws Exception {
        // Arrange: Cy is also in EAST's room, from another client; EAST's link then fails, so its occupants stay listed.
        final JID east = new JID("mill@chat.east.example");
        room.setFmucInboundNodes(Set.of(WEST, east));
        service.processPacket(new Presence(DocumentHelper.parseText("<presence xmlns='jabber:client' from='" + east + "/CyE' to='" + room.getJID() + "/CyE'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='cy@west.example/laptop' initial='true' sync_stamp='" + XMPPDateTimeFormat.format(new Date()) + "'/>"
            + "<x xmlns='" + MUC_NS + "'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant'/></x></presence>").getRootElement(), true));
        assertTrue(isOccupant("CyE"), "scenario: EAST must have joined for Cy's other client: " + room.getOccupants());
        final FMUCHandler handler = service.getFmucCoordinator().handlerFor(room);
        handler.getInboundFederations().stream().filter(federation -> federation.getPeer().equals(east)).findFirst().orElseThrow()
            .failure(FMUCCause.PROBE_TIMEOUT, java.time.Instant.now(), FMUCSettings.defaults());
        routed.clear();

        // Act: Ada kicks Cy by bare address.
        final IQ request = new IQ(IQ.Type.set, "kick-" + UUID.randomUUID());
        request.setFrom(ADA);
        request.setTo(room.getJID());
        request.setChildElement("query", MUC_ADMIN_NS).addElement("item").addAttribute("jid", "cy@west.example").addAttribute("role", "none");
        org.junit.jupiter.api.Assertions.assertThrows(org.jivesoftware.openfire.muc.NotAllowedException.class,
            () -> room.getIQAdminHandler().handleIQ(request, room.getOccupantsByNickname("Ada").get(0)),
            "a kick that cannot reach every occupant it selects is refused, so that success is never reported while one stays");

        // Assert
        Thread.sleep(300); // Long enough for a kick, were one relayed, to be sent to WEST.
        assertTrue(kicksSentToWest().isEmpty(), "no kick is sent for part of the request: " + FMUCTestHarness.describe(routedTo(WEST, true)));
    }

    @Test
    @Tag("fmuc-R88")
    public void administratorsKickOfAnOccupantOfTheJoiningRoomIsRefusedAsNotAllowed() throws Exception {
        // The admin console kicks as the room itself, which is no occupant of the joining room, so the kick is refused.
        final MUCOccupant cy = room.getOccupantsByNickname("Cy").get(0);
        org.junit.jupiter.api.Assertions.assertThrows(org.jivesoftware.openfire.muc.NotAllowedException.class,
            () -> room.kickOccupant(cy.getUserAddress(), room.getSelfRepresentation().getAffiliation(), room.getSelfRepresentation().getRole(), new JID("admin@" + Fixtures.XMPP_DOMAIN), null, null, 307),
            "the admin console catches this refusal and shows that the occupant was not kicked");
        assertTrue(isOccupant("Cy"), "the occupant stays");
    }

    /** Ada, the owner, sends a muc#admin request with one item, as a client does. */
    private IQ adaAsks(final IQ.Type type, final java.util.function.Consumer<Element> item) throws Exception {
        final IQ request = new IQ(type, "admin-" + UUID.randomUUID());
        request.setFrom(ADA);
        request.setTo(room.getJID());
        item.accept(request.setChildElement("query", MUC_ADMIN_NS).addElement("item"));
        room.getIQAdminHandler().handleIQ(request, room.getOccupantsByNickname("Ada").get(0));
        return request;
    }

    private String affiliationList(final String affiliation) throws Exception {
        final List<IQ> answers = answersTo(adaAsks(IQ.Type.get, item -> item.addAttribute("affiliation", affiliation)));
        assertEquals(1, answers.size(), "scenario: the list of " + affiliation + "s must be answered");
        return answers.get(0).toXML();
    }

    @Test
    @Tag("fmuc-R38")
    public void banByNicknameOfAnOccupantWhoseAddressIsWithheldIsRefused() throws Exception {
        // Arrange
        assertTrue(room.getOccupantsByNickname("Cy").get(0).isFmucAddressWithheld(), "scenario: WEST withheld the address of Cy");

        // Act
        org.junit.jupiter.api.Assertions.assertThrows(org.jivesoftware.openfire.muc.NotAllowedException.class,
            () -> adaAsks(IQ.Type.set, item -> item.addAttribute("nick", "Cy").addAttribute("affiliation", "outcast")),
            "a ban by the nickname of an occupant whose address is withheld is refused with not-allowed");

        // Assert
        final String outcasts = affiliationList("outcast");
        assertAll(
            () -> assertFalse(outcasts.contains("cy@west.example"), "the outcast list must not reveal the withheld address: " + outcasts),
            () -> assertTrue(isOccupant("Cy"), "Cy stays (R40)"));
    }

    @Test
    @Tag("fmuc-R38")
    public void memberGrantByNicknameOfAnOccupantWhoseAddressIsWithheldIsRefused() throws Exception {
        // Act
        org.junit.jupiter.api.Assertions.assertThrows(org.jivesoftware.openfire.muc.NotAllowedException.class,
            () -> adaAsks(IQ.Type.set, item -> item.addAttribute("nick", "Cy").addAttribute("affiliation", "member")),
            "a member grant by the nickname of an occupant whose address is withheld is refused with not-allowed");

        // Assert
        final String members = affiliationList("member");
        assertFalse(members.contains("cy@west.example"), "the member list must not reveal the withheld address: " + members);
    }

    @Test
    @Tag("fmuc-R38")
    public void affiliationListDoesNotTieAnAddressToAnOccupantWhoseAddressIsWithheld() throws Exception {
        // Arrange: an admin who guesses the address adds it to the outcast list.
        adaAsks(IQ.Type.set, item -> item.addAttribute("jid", "cy@west.example").addAttribute("affiliation", "outcast"));

        // Act
        final String outcasts = affiliationList("outcast");

        // Assert
        assertAll(
            () -> assertTrue(outcasts.contains("cy@west.example"), "scenario: the address that the admin gave is listed: " + outcasts),
            () -> assertFalse(outcasts.contains("nick=\"Cy\""), "the list must not tie the address to the nickname of an occupant whose address is withheld: " + outcasts));
    }

}
