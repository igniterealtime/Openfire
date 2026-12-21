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
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.util.XMPPDateTimeFormat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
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
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

/**
 * Verifies, on a room of a group chat service with its FMUC coordinator, how the room sends a private message of one
 * of its users to an occupant known through a federated room (XEP-0289) whose user has several sessions under one
 * nickname (R30).
 *
 * The room under test has been joined by 'quay' (WEST) for Cy; Ada is a user of this server who joins the room
 * directly.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomPrivateMessageTest
{
    private static final JID WEST = new JID("quay@chat.west.example");
    private static final JID ADA = new JID("ada@" + Fixtures.XMPP_DOMAIN + "/laptop");
    private static final String FMUC_NS = FMUCTestHarness.FMUC_NS;
    private static final String MUC_NS = FMUCTestHarness.MUC_NS;
    private static final String MUC_USER_NS = FMUCTestHarness.MUC_USER_NS;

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
            + "<fmuc xmlns='" + FMUC_NS + "' from='cy@west.example/phone' initial='true' sync_stamp='" + XMPPDateTimeFormat.format(new Date()) + "'/>"
            + "<x xmlns='" + MUC_NS + "'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant'/></x></presence>");
        assertEquals(List.of("federated"), service.getFmucCoordinator().getFederationStatus(room).stream().map(FederationStatus::getState).collect(Collectors.toList()),
            "scenario: WEST must be federated with the room");

        final Presence join = new Presence();
        join.setFrom(ADA);
        join.setTo(new JID(room.getJID().getNode(), room.getJID().getDomain(), "Ada"));
        join.addChildElement("x", MUC_NS);
        room.joinRoom("Ada", null, null, ADA, join);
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

    private List<Message> messagesToWest() {
        synchronized (routed) {
            return routed.stream().filter(packet -> packet instanceof Message && packet.getTo() != null && WEST.equals(packet.getTo().asBareJID()))
                .map(Message.class::cast).collect(Collectors.toList());
        }
    }

    @Test
    @Tag("fmuc-R30")
    public void privateMessageToAUserWithTwoSessionsInTheJoiningRoomIsSentToThatRoomOnce() throws Exception {
        // Arrange: Cy is in WEST's room with a second client, under the same nickname.
        fromWest("<presence xmlns='jabber:client' from='" + WEST + "/Cy' to='" + room.getJID() + "/Cy'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='cy@west.example/tablet' sync_stamp='" + XMPPDateTimeFormat.format(new Date()) + "'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant'/></x></presence>");
        assertEquals(2, room.getOccupantsByNickname("Cy").size(), "scenario: the room must know two sessions of Cy through WEST");
        final Message message = new Message();
        message.setType(Message.Type.chat);
        message.setID("pm-" + UUID.randomUUID());
        message.setFrom(ADA);
        message.setTo(new JID(room.getJID().getNode(), room.getJID().getDomain(), "Cy"));
        message.setBody("A word in private");

        // Act
        room.sendPrivatePacket(message, room.getOccupantByFullJID(ADA));

        // Assert: WEST delivers the message to each session of its own user, so one copy is sent to it.
        final List<Message> sent = FMUCTestHarness.awaitFromAnotherThread(this::messagesToWest, messages -> !messages.isEmpty());
        Thread.sleep(200); // Long enough for a second copy, were one queued, to be sent as well.
        final List<Message> all = messagesToWest();
        assertAll(
            () -> assertEquals(1, sent.size(), "the private message is sent to the other room: " + FMUCTestHarness.describe(new ArrayList<>(sent))),
            () -> assertEquals(1, all.size(), "once, whatever the number of sessions that its user has there: " + FMUCTestHarness.describe(new ArrayList<>(all))),
            () -> assertEquals(new JID(WEST.getNode(), WEST.getDomain(), "Cy"), all.get(0).getTo(), "to the nickname in that room"));
    }
}
