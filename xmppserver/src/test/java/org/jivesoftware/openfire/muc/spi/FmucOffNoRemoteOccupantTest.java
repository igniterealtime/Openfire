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

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.Property;
import org.dom4j.DocumentHelper;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

/**
 * Checks the two facts on which every FMUC guard in the shared group chat code rests, on a real service and a real
 * room: with FMUC off, no occupant ever reports {@link MUCOccupant#isRemoteFmuc()} or
 * {@link MUCOccupant#isFmucAddressWithheld()}. While both are false, each guard is false and the guarded method does
 * what it did before FMUC was reworked.
 *
 * "FMUC off" is each of: the server-wide switch (xmpp.muc.room.fmuc.enabled) false; the switch true and federation off
 * for the room; and either of those while rooms on other servers send the room FMUC stanzas. In every case the room is
 * otherwise configured to federate (it names a room to join and permits another to join it), so only the switch stands
 * between it and federation.
 *
 * Every stanza, a user's or another server's, enters through {@link MultiUserChatServiceImpl#processPacket(Packet)},
 * as it does on a running server. After each step the test asserts the two facts over every occupant, and that the
 * step had the effect it is meant to have, so that a step that silently did nothing cannot pass for one that kept the
 * facts. The service catches and logs any exception a stanza causes, so the test also asserts that the service and the
 * FMUC handler logged nothing at ERROR: a stanza that threw cannot pass for one that was processed.
 *
 * @author Matthew Vivian
 */
public class FmucOffNoRemoteOccupantTest
{
    private static final String MUC_NS = "http://jabber.org/protocol/muc";
    private static final String MUC_USER_NS = "http://jabber.org/protocol/muc#user";
    private static final String MUC_ADMIN_NS = "http://jabber.org/protocol/muc#admin";
    private static final String FMUC_NS = "http://isode.com/protocol/fmuc";

    /** A room on another server that is permitted to join the room under test. */
    private static final JID WEST = new JID("quay@chat.west.example");
    /** A room on another server that the room under test is configured to join. */
    private static final JID NORTH = new JID("orchard@rooms.north.example");

    private static final JID ADA = new JID("ada@" + Fixtures.XMPP_DOMAIN + "/laptop");
    private static final JID BEA = new JID("bea@" + Fixtures.XMPP_DOMAIN + "/laptop");
    private static final JID CY = new JID("cy@" + Fixtures.XMPP_DOMAIN + "/phone");

    enum Off
    {
        SERVER_SWITCH_OFF(false, true, false),
        ROOM_FEDERATION_OFF(true, false, false),
        SERVER_SWITCH_OFF_WHILE_PEERS_SEND(false, true, true),
        ROOM_FEDERATION_OFF_WHILE_PEERS_SEND(true, false, true);

        final boolean serverSwitch;
        final boolean roomFederation;
        final boolean peersSend;

        Off(boolean serverSwitch, boolean roomFederation, boolean peersSend) {
            this.serverSwitch = serverSwitch;
            this.roomFederation = roomFederation;
            this.peersSend = peersSend;
        }
    }

    private static XMPPServer server;

    private MultiUserChatServiceImpl service;
    private MUCRoom room;
    private JID roomAddress;
    private Off off;
    private final List<String> stepsTaken = new ArrayList<>();
    private int peerStanzas;

    /** Every stanza the service hands to the router, in order. */
    private static final List<Packet> ROUTED = java.util.Collections.synchronizedList(new ArrayList<>());

    /**
     * The loggers of the code that catches and logs what a stanza throws: the catch-all of
     * MultiUserChatServiceImpl#processPacket, and the FMUC handler. Errors that the stub database causes elsewhere
     * (loading service properties, reading history) are not about the stanzas and are left out.
     */
    private static final Set<String> STANZA_LOGGERS = Set.of(MultiUserChatServiceImpl.class.getName(), FMUCHandler.class.getName());

    private final List<String> errorsLogged = java.util.Collections.synchronizedList(new ArrayList<>());
    private AbstractAppender errorAppender;

    @BeforeAll
    public static void startServer() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        org.jivesoftware.util.cache.CacheFactory.initialize();
        server = Fixtures.mockXMPPServer();
        doReturn(mock(MultiUserChatManager.class, withSettings().lenient())).when(server).getMultiUserChatManager();
        doReturn(mock(PacketRouter.class, withSettings().lenient().defaultAnswer(invocation -> {
            for (final Object argument : invocation.getArguments()) {
                if (argument instanceof Packet packet) {
                    ROUTED.add(packet);
                }
            }
            return null;
        }))).when(server).getPacketRouter();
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
    public void captureErrors() {
        ROUTED.clear();
        final LoggerContext context = LoggerContext.getContext(false);
        final Configuration config = context.getConfiguration();
        errorAppender = new AbstractAppender("fmuc-off-errors-" + System.nanoTime(), null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(final LogEvent event) {
                if (STANZA_LOGGERS.contains(event.getLoggerName())) {
                    errorsLogged.add(event.getLoggerName() + ": " + event.getMessage().getFormattedMessage() + ": " + event.getThrown());
                }
            }
        };
        errorAppender.start();
        config.addAppender(errorAppender);
        config.getRootLogger().addAppender(errorAppender, Level.ERROR, null);
        context.updateLoggers();
    }

    @AfterEach
    public void restoreSwitch() {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
        final LoggerContext context = LoggerContext.getContext(false);
        final Configuration config = context.getConfiguration();
        config.getRootLogger().removeAppender(errorAppender.getName());
        config.getAppenders().remove(errorAppender.getName());
        errorAppender.stop();
        context.updateLoggers();
    }

    private void createRoom(final Off off) throws Exception {
        this.off = off;
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(off.serverSwitch);
        service = new MultiUserChatServiceImpl(1L, "talk", null, false);
        final String name = "harbour-" + UUID.randomUUID();
        room = new MUCRoom(service, name);
        roomAddress = room.getJID();
        room.addFirstOwner(ADA.asBareJID());
        room.unlock(Affiliation.owner);
        room.setFmucEnabled(off.roomFederation);
        room.setFmucOutboundNode(NORTH);
        room.setFmucInboundNodes(Set.of(WEST));
        new FMUCHandler(room, FMUCServiceCoordinator.of(room.getMUCService())).applyConfigurationChanges();
        final Field manager = MultiUserChatServiceImpl.class.getDeclaredField("localMUCRoomManager");
        manager.setAccessible(true);
        final Object localRooms = manager.get(service);
        final Method add = localRooms.getClass().getDeclaredMethod("add", MUCRoom.class);
        add.setAccessible(true);
        add.invoke(localRooms, room);
    }

    // --- Stanzas of users ------------------------------------------------------------------------------------------------

    private Presence join(final JID user, final String nickname) {
        final Presence presence = new Presence();
        presence.setFrom(user);
        presence.setTo(new JID(roomAddress.getNode(), roomAddress.getDomain(), nickname));
        presence.addChildElement("x", MUC_NS);
        return presence;
    }

    private Presence leave(final JID user, final String nickname) {
        final Presence presence = new Presence(Presence.Type.unavailable);
        presence.setFrom(user);
        presence.setTo(new JID(roomAddress.getNode(), roomAddress.getDomain(), nickname));
        return presence;
    }

    private Message groupchat(final JID user, final String body) {
        final Message message = new Message();
        message.setType(Message.Type.groupchat);
        message.setFrom(user);
        message.setTo(roomAddress);
        message.setID("m-" + UUID.randomUUID());
        message.setBody(body);
        return message;
    }

    private Message privateMessage(final JID user, final String toNickname, final String body) {
        final Message message = new Message();
        message.setType(Message.Type.chat);
        message.setFrom(user);
        message.setTo(new JID(roomAddress.getNode(), roomAddress.getDomain(), toNickname));
        message.setID("pm-" + UUID.randomUUID());
        message.setBody(body);
        message.addChildElement("x", MUC_USER_NS);
        return message;
    }

    private Message subject(final JID user, final String subject) {
        final Message message = new Message();
        message.setType(Message.Type.groupchat);
        message.setFrom(user);
        message.setTo(roomAddress);
        message.setSubject(subject);
        return message;
    }

    private IQ admin(final JID user, final String itemAttributes) throws Exception {
        final IQ iq = new IQ(IQ.Type.set);
        iq.setFrom(user);
        iq.setTo(roomAddress);
        iq.setChildElement(DocumentHelper.parseText("<query xmlns='" + MUC_ADMIN_NS + "'><item " + itemAttributes + "/></query>").getRootElement());
        return iq;
    }

    // --- Stanzas of rooms on other servers ---------------------------------------------------------------------------

    private List<Packet> peerTraffic() throws Exception {
        final String room = roomAddress.toString();
        final String n = String.valueOf(++peerStanzas);
        final String west = "dee" + n + "@west.example/phone";
        final String north = "eve" + n + "@north.example/phone";
        final List<String> xml = List.of(
            // A join request from a permitted room, with the first-join marker.
            "<presence from='" + WEST + "/Dee" + n + "' to='" + room + "/Dee" + n + "'><fmuc xmlns='" + FMUC_NS + "' from='" + west + "' initial='true'/>"
                + "<x xmlns='" + MUC_NS + "'/><x xmlns='" + MUC_USER_NS + "'><item jid='" + west + "' role='participant' affiliation='none'/></x></presence>",
            // The same, as the published XEP shows it.
            "<presence from='" + WEST + "/Dee" + n + "' to='" + room + "/Dee" + n + "'><fmuc xmlns='" + FMUC_NS + "' from='" + west + "'/>"
                + "<x xmlns='" + MUC_NS + "'/></presence>",
            // An occupant of the room that it is configured to join, announced to it.
            "<presence from='" + NORTH + "/Eve" + n + "' to='" + room + "'><fmuc xmlns='" + FMUC_NS + "' from='" + north + "'/>"
                + "<x xmlns='" + MUC_USER_NS + "'><item jid='" + north + "' role='moderator' affiliation='owner'/></x></presence>",
            // An occupant that withholds its real address.
            "<presence from='" + NORTH + "/Fen" + n + "' to='" + room + "'><fmuc xmlns='" + FMUC_NS + "'/>"
                + "<x xmlns='" + MUC_USER_NS + "'><item role='participant' affiliation='none'/></x></presence>",
            // Messages, a subject, a private message, the subject that completes a join, a leave and an end notice.
            "<message type='groupchat' from='" + WEST + "/Dee" + n + "' to='" + room + "'><body>hello " + n + "</body><fmuc xmlns='" + FMUC_NS + "' from='" + west + "'/></message>",
            "<message type='groupchat' from='" + NORTH + "/Eve" + n + "' to='" + room + "'><subject>theirs " + n + "</subject><fmuc xmlns='" + FMUC_NS + "' from='" + north + "'/></message>",
            "<message type='chat' from='" + NORTH + "/Eve" + n + "' to='" + room + "/Ada'><body>psst</body><fmuc xmlns='" + FMUC_NS + "' from='" + north + "'/></message>",
            "<message type='groupchat' from='" + NORTH + "' to='" + room + "'><subject>joined</subject><fmuc xmlns='" + FMUC_NS + "' from='" + NORTH + "'/></message>",
            "<presence type='unavailable' from='" + WEST + "/Dee" + n + "' to='" + room + "/Dee" + n + "'><fmuc xmlns='" + FMUC_NS + "' from='" + west + "'/></presence>",
            "<presence from='" + WEST + "' to='" + room + "'><fmuc xmlns='" + FMUC_NS + "'><left/></fmuc></presence>",
            // A ping from the bare address of a room (a probe), an IQ with FMUC payload, and an error without it.
            "<iq type='get' id='p-" + n + "' from='" + WEST + "' to='" + room + "'><ping xmlns='urn:xmpp:ping'/></iq>",
            "<iq type='get' id='q-" + n + "' from='" + WEST + "/Dee" + n + "' to='" + room + "/Ada'><query xmlns='jabber:iq:version'/><fmuc xmlns='" + FMUC_NS + "' from='" + west + "'/></iq>",
            "<message type='error' from='" + NORTH + "' to='" + room + "'><error type='cancel'><remote-server-not-found xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></message>");
        final List<Packet> stanzas = new ArrayList<>();
        for (final String s : xml) {
            final org.dom4j.Element element = DocumentHelper.parseText(s).getRootElement();
            switch (element.getName()) {
                case "presence": stanzas.add(new Presence(element, true)); break;
                case "message": stanzas.add(new Message(element, true)); break;
                default: stanzas.add(new IQ(element, true)); break;
            }
        }
        return stanzas;
    }

    // --- Steps and the facts -------------------------------------------------------------------------------------------

    private void step(final String description, final Packet stanza) throws Exception {
        if (off.peersSend) {
            for (final Packet peer : peerTraffic()) {
                service.processPacket(peer);
                assertFacts("a stanza from another server before '" + description + "': " + peer.toXML());
            }
        }
        service.processPacket(stanza);
        stepsTaken.add(description);
        assertFacts(description);
    }

    private void assertFacts(final String after) {
        final List<String> remote = room.getOccupants().stream().filter(MUCOccupant::isRemoteFmuc)
            .map(MUCOccupant::getNickname).collect(Collectors.toList());
        final List<String> withheld = room.getOccupants().stream().filter(MUCOccupant::isFmucAddressWithheld)
            .map(MUCOccupant::getNickname).collect(Collectors.toList());
        if (!remote.isEmpty() || !withheld.isEmpty()) {
            fail("With FMUC off (" + off + "), after " + after + ": occupants reporting isRemoteFmuc(): " + remote
                + "; reporting isFmucAddressWithheld(): " + withheld + ". Steps taken: " + stepsTaken);
        }
        if (!errorsLogged.isEmpty()) {
            fail("With FMUC off (" + off + "), after " + after + ": the service logged an error, so a stanza was not "
                + "processed: " + errorsLogged + ". Steps taken: " + stepsTaken);
        }
    }

    private List<String> nicknames() {
        return room.getOccupants().stream().map(MUCOccupant::getNickname).sorted().collect(Collectors.toList());
    }

    private MUCOccupant occupant(final String nickname) throws Exception {
        return room.getOccupantsByNickname(nickname).get(0);
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    public void testNoOccupantIsEverRemoteOrWithheldWithFmucOff(final Off off) throws Exception {
        createRoom(off);

        step("Ada joins", join(ADA, "Ada"));
        assertEquals(List.of("Ada"), nicknames(), "Ada is in the room");

        step("Bea joins", join(BEA, "Bea"));
        assertEquals(List.of("Ada", "Bea"), nicknames(), "Bea is in the room");

        final MUCOccupant beaBefore = occupant("Bea");
        final Presence rejoin = join(BEA, "Bea");
        rejoin.setStatus("back");
        step("Bea joins again with the same nickname", rejoin);
        assertEquals(List.of("Ada", "Bea"), nicknames(), "a rejoin adds no occupant");
        assertSame(beaBefore, occupant("Bea"), "a rejoin keeps the occupant that was there");
        assertEquals("back", occupant("Bea").getPresence().getStatus(), "a rejoin updates that occupant's presence");

        step("Ada says something", groupchat(ADA, "Hello"));
        final List<String> bodies = new ArrayList<>();
        room.getRoomHistory().getMessageHistory().forEachRemaining(message -> bodies.add(message.getBody()));
        assertEquals(List.of("Hello"), bodies, "the message is in the history");

        ROUTED.clear();
        step("Bea sends Ada a private message", privateMessage(BEA, "Ada", "Hi Ada"));
        final List<Message> toAda = ROUTED.stream().filter(Message.class::isInstance).map(Message.class::cast)
            .filter(message -> ADA.equals(message.getTo()) && "Hi Ada".equals(message.getBody()))
            .collect(Collectors.toList());
        assertEquals(1, toAda.size(), "the private message is delivered to Ada once");
        assertEquals(new JID(roomAddress.getNode(), roomAddress.getDomain(), "Bea"), toAda.get(0).getFrom(),
            "Ada sees the private message as coming from Bea in the room");

        step("Ada changes the subject", subject(ADA, "Plans"));
        assertEquals("Plans", room.getSubject(), "the subject changed");

        step("Ada makes Bea a moderator", admin(ADA, "nick='Bea' role='moderator'"));
        assertEquals(org.jivesoftware.openfire.muc.Role.moderator, occupant("Bea").getRole(), "Bea is a moderator");

        step("Ada makes Bea a member", admin(ADA, "jid='" + BEA.toBareJID() + "' affiliation='member'"));
        assertEquals(Affiliation.member, occupant("Bea").getAffiliation(), "Bea is a member");

        step("Bea changes her nickname to Bee", join(BEA, "Bee"));
        assertEquals(List.of("Ada", "Bee"), nicknames(), "Bea is now Bee");

        step("Cy joins", join(CY, "Cy"));
        assertEquals(List.of("Ada", "Bee", "Cy"), nicknames(), "Cy is in the room");

        step("Ada kicks Cy", admin(ADA, "nick='Cy' role='none'"));
        assertEquals(List.of("Ada", "Bee"), nicknames(), "Cy was kicked");

        step("Bee leaves", leave(BEA, "Bee"));
        assertEquals(List.of("Ada"), nicknames(), "Bee left");
    }
}
