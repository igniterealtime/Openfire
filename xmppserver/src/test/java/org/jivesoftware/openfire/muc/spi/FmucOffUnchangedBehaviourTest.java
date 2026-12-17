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

import org.dom4j.Element;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.cluster.ClusterManager;
import org.jivesoftware.openfire.event.ServerSessionEventDispatcher;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.ForbiddenException;
import org.jivesoftware.openfire.muc.MUCEventDispatcher;
import org.jivesoftware.openfire.muc.MUCEventListener;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.openfire.muc.Role;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

/**
 * Pins the observable behaviour (stanzas sent, state stored, events fired) of the five places in shared group chat
 * code that the FMUC rework restructured, with FMUC off: 1. MUCRoom.changeSubject; 2.
 * MUCRoom.sendLeavePresenceToExistingOccupants; 3. MUCRoom.joinRoom for a new occupant; 4. MUCRoom.joinRoom for an
 * occupant that joins again; 5. MultiUserChatServiceImpl.shutdown.
 *
 * The expectations were set against the code before the rework, where this test passes unchanged, so a failure marks
 * a change in what group chat does with FMUC off. testModeratorChangesSubject pins one behaviour that predates the
 * rework and looks unintended: a delay element supplied by the client and naming the room is kept.
 *
 * @author Matthew Vivian
 */
public class FmucOffUnchangedBehaviourTest
{
    private static final String MUC_NS = "http://jabber.org/protocol/muc";
    private static final String MUC_USER_NS = "http://jabber.org/protocol/muc#user";
    private static final String DELAY_NS = "urn:xmpp:delay";

    private static final JID NORTH = new JID("orchard@rooms.north.example");
    private static final JID WEST = new JID("quay@chat.west.example");

    private static final JID ADA = new JID("ada@" + Fixtures.XMPP_DOMAIN + "/laptop");
    private static final JID BEA = new JID("bea@" + Fixtures.XMPP_DOMAIN + "/laptop");
    private static final JID CY = new JID("cy@" + Fixtures.XMPP_DOMAIN + "/phone");

    /** The two settings that leave FMUC off for a room. */
    enum Off
    {
        SERVER_SWITCH_OFF(false, true),
        ROOM_FEDERATION_OFF(true, false);

        final boolean serverSwitch;
        final boolean roomFederation;

        Off(boolean serverSwitch, boolean roomFederation) {
            this.serverSwitch = serverSwitch;
            this.roomFederation = roomFederation;
        }
    }

    private static XMPPServer server;

    /** What was routed and fired, in order. */
    private static final List<String> log = java.util.Collections.synchronizedList(new ArrayList<>());
    private static final List<Packet> routed = java.util.Collections.synchronizedList(new ArrayList<>());
    private final List<Object[]> events = java.util.Collections.synchronizedList(new ArrayList<>());
    private MUCEventListener listener;

    private MultiUserChatServiceImpl service;
    private MUCRoom room;

    @BeforeAll
    public static void startServer() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        org.jivesoftware.util.cache.CacheFactory.initialize();
        server = Fixtures.mockXMPPServer();
        doReturn(mock(MultiUserChatManager.class, withSettings().lenient())).when(server).getMultiUserChatManager();
        final PacketRouter router = mock(PacketRouter.class, invocation -> {
            for (final Object argument : invocation.getArguments()) {
                if (argument instanceof Packet) {
                    final Packet copy = ((Packet) argument).createCopy();
                    routed.add(copy);
                    log.add("sent " + normalise(copy.toXML()));
                }
            }
            return null;
        });
        doReturn(router).when(server).getPacketRouter();
        doReturn(mock(org.jivesoftware.openfire.disco.IQDiscoItemsHandler.class, withSettings().lenient())).when(server).getIQDiscoItemsHandler();
        doReturn(mock(org.jivesoftware.openfire.disco.IQDiscoInfoHandler.class, withSettings().lenient())).when(server).getIQDiscoInfoHandler();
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

    @AfterEach
    public void tearDown() {
        if (listener != null) {
            MUCEventDispatcher.removeListener(listener);
        }
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
        log.clear();
        routed.clear();
    }

    /** Removes what differs from one run to the next: time stamps. */
    private static String normalise(final String xml) {
        return xml.replaceAll("stamp=\"[^\"]*\"", "stamp=\"*\"");
    }

    private void createRoom(final Off off, final String name) throws Exception {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(off.serverSwitch);
        service = new MultiUserChatServiceImpl(1L, "talk", null, false);
        room = new MUCRoom(service, name);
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

        listener = mock(MUCEventListener.class, invocation -> {
            final Object[] arguments = invocation.getArguments();
            final Object[] entry = new Object[arguments.length + 1];
            entry[0] = invocation.getMethod().getName();
            System.arraycopy(arguments, 0, entry, 1, arguments.length);
            events.add(entry);
            log.add("event " + Arrays.stream(entry).map(String::valueOf).collect(Collectors.joining(" ")));
            return null;
        });
        MUCEventDispatcher.addListener(listener);
    }

    private Presence joinPresence(final JID user, final String nickname, final String status) {
        final Presence presence = new Presence();
        presence.setFrom(user);
        presence.setTo(new JID(room.getJID().getNode(), room.getJID().getDomain(), nickname));
        if (status != null) {
            presence.setStatus(status);
        }
        presence.addChildElement("x", MUC_NS);
        return presence;
    }

    private MUCOccupant join(final JID user, final String nickname) throws Exception {
        return room.joinRoom(nickname, null, null, user, joinPresence(user, nickname, null));
    }

    private void forget() {
        log.clear();
        routed.clear();
        events.clear();
    }

    private List<Packet> routedTo(final JID user) {
        synchronized (routed) {
            return routed.stream().filter(p -> user.equals(p.getTo())).collect(Collectors.toList());
        }
    }

    private List<String> eventNames() {
        synchronized (events) {
            return events.stream().map(e -> (String) e[0]).collect(Collectors.toList());
        }
    }

    private static List<String> statusCodes(final Packet stanza) {
        final Element x = stanza.getElement().element(org.dom4j.QName.get("x", MUC_USER_NS));
        if (x == null) {
            return List.of();
        }
        return x.elements("status").stream().map(s -> s.attributeValue("code")).collect(Collectors.toList());
    }

    // --- 1. MUCRoom.changeSubject -------------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Off.class)
    public void testModeratorChangesSubject(final Off off) throws Exception {
        // Arrange
        createRoom(off, "c1-subject-" + off);
        final MUCOccupant ada = join(ADA, "Ada");
        join(BEA, "Bea");
        forget();
        final Message change = new Message();
        change.setType(Message.Type.groupchat);
        change.setFrom(ADA);
        change.setTo(room.getJID());
        change.setID("subject-1");
        change.setSubject("Plans");
        // The code means to drop a delay element in which the client names the room, but the element is kept, as it was
        // before the FMUC rework: this test pins what the code does.
        change.addChildElement("delay", DELAY_NS).addAttribute("from", room.getJID().toBareJID()).addAttribute("stamp", "2001-01-01T00:00:00Z");
        // A delay element from anyone else is kept.
        change.addChildElement("delay", DELAY_NS).addAttribute("from", "relay.example").addAttribute("stamp", "2002-02-02T00:00:00Z");
        final Instant before = Instant.now().minusSeconds(1);

        // Act
        room.changeSubject(change, ada);
        final Instant after = Instant.now().plusSeconds(1);

        // Assert
        final Message stored = room.getSubjectStanza();
        assertNotNull(stored, "the subject change is stored");
        final List<Element> storedDelays = stored.getElement().elements(org.dom4j.QName.get("delay", DELAY_NS));
        final List<String> storedDelaysSeen = storedDelays.subList(0, storedDelays.size() - 1).stream()
            .map(d -> d.attributeValue("from") + " " + d.attributeValue("stamp")).collect(Collectors.toList());
        final Element roomDelay = storedDelays.get(storedDelays.size() - 1);
        final Instant stampedAt = Instant.parse(roomDelay.attributeValue("stamp"));
        final List<Packet> toAda = routedTo(ADA);
        final List<Packet> toBea = routedTo(BEA);
        assertAll(
            () -> assertEquals("Plans", room.getSubject(), "the room's subject is the new one"),
            () -> assertEquals(ada.getOccupantJID(), stored.getFrom(), "the stored subject is from the actor's address in the room"),
            () -> assertNull(stored.getTo(), "the stored subject has no recipient"),
            () -> assertEquals(List.of(room.getJID().toBareJID() + " 2001-01-01T00:00:00Z", "relay.example 2002-02-02T00:00:00Z"), storedDelaysSeen, "the client's delay elements are kept as they came, in order"),
            () -> assertEquals(room.getJID().toBareJID(), roomDelay.attributeValue("from"), "the room adds its own delay element last"),
            () -> assertTrue(!stampedAt.isBefore(before) && !stampedAt.isAfter(after), "the room stamps the subject with the time of the change: " + stampedAt),
            () -> assertEquals(1, toAda.size(), "Ada is sent the change once: " + toAda),
            () -> assertEquals(1, toBea.size(), "Bea is sent the change once: " + toBea),
            () -> assertEquals("Plans", ((Message) toBea.get(0)).getSubject(), "what is sent carries the new subject"),
            () -> assertEquals(ada.getOccupantJID(), toBea.get(0).getFrom(), "what is sent is from the actor's address in the room"),
            () -> assertEquals(List.of(room.getJID().toBareJID() + " 2001-01-01T00:00:00Z", "relay.example 2002-02-02T00:00:00Z"),
                toBea.get(0).getElement().elements(org.dom4j.QName.get("delay", DELAY_NS)).stream().map(d -> d.attributeValue("from") + " " + d.attributeValue("stamp")).collect(Collectors.toList()),
                "what is sent carries the client's delay elements and not the one the room stored"),
            () -> assertEquals(List.of("roomSubjectChanged"), eventNames(), "one event is fired: the subject changed"),
            () -> assertEquals(room.getJID(), events.get(0)[1], "the event names the room"),
            () -> assertEquals(ADA, events.get(0)[2], "the event names the actor's real address"),
            () -> assertEquals("Plans", events.get(0)[3], "the event carries the new subject"),
            () -> assertTrue(log.get(log.size() - 1).startsWith("event roomSubjectChanged"), "the event is fired after the change is sent: " + log));
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    public void testSubjectChangeIsSavedToTheDatabase(final Off off) throws Exception {
        // Arrange
        createRoom(off, "c1-saved-" + off);
        final MUCOccupant ada = join(ADA, "Ada");
        final Message change = new Message();
        change.setType(Message.Type.groupchat);
        change.setFrom(ADA);
        change.setTo(room.getJID());
        change.setSubject("Plans");

        // Act
        try (final org.mockito.MockedStatic<MUCPersistenceManager> persistence = org.mockito.Mockito.mockStatic(MUCPersistenceManager.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            room.changeSubject(change, ada);

            // Assert
            persistence.verify(() -> MUCPersistenceManager.updateRoomSubject(room), org.mockito.Mockito.times(1).description("the new subject must be handed to the database once"));
        }
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    public void testParticipantIsRefusedASubjectChange(final Off off) throws Exception {
        // Arrange
        createRoom(off, "c1-refused-" + off);
        join(ADA, "Ada");
        final MUCOccupant bea = join(BEA, "Bea");
        room.setCanOccupantsChangeSubject(false);
        final String subjectBefore = room.getSubject();
        forget();
        final Message change = new Message();
        change.setType(Message.Type.groupchat);
        change.setFrom(BEA);
        change.setSubject("Mine");

        // Act and Assert
        assertThrows(ForbiddenException.class, () -> room.changeSubject(change, bea), "a participant may not change the subject when occupants may not");
        assertAll(
            () -> assertEquals(subjectBefore, room.getSubject(), "the subject is unchanged"),
            () -> assertTrue(routed.isEmpty(), "nothing is sent: " + routed),
            () -> assertTrue(events.isEmpty(), "no event is fired: " + log));
    }

    // --- 2. MUCRoom.sendLeavePresenceToExistingOccupants --------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Off.class)
    public void testLeavePresenceIsTheOccupantsPresenceUnavailableWithRoleNone(final Off off) throws Exception {
        // Arrange
        createRoom(off, "c2-leave-" + off);
        join(ADA, "Ada");
        final Presence beaPresence = joinPresence(BEA, "Bea", "brb");
        beaPresence.setShow(Presence.Show.away);
        final MUCOccupant bea = room.joinRoom("Bea", null, null, BEA, beaPresence);
        final String storedBefore = bea.getPresence().toXML();
        forget();

        // Act
        room.sendLeavePresenceToExistingOccupants(bea).get(10, TimeUnit.SECONDS);

        // Assert
        final List<Packet> toAda = routedTo(ADA);
        final List<Packet> toBea = routedTo(BEA);
        assertEquals(1, toAda.size(), "Ada is told once that Bea leaves: " + routed);
        final Presence leave = (Presence) toAda.get(0);
        final Element item = leave.getChildElement("x", MUC_USER_NS).element("item");
        assertAll(
            () -> assertEquals(Presence.Type.unavailable, leave.getType(), "the leave is unavailable"),
            () -> assertNull(leave.getStatus(), "the leave carries no status text"),
            () -> assertEquals(Presence.Show.away, leave.getShow(), "the rest of the occupant's presence is kept"),
            () -> assertEquals("none", item.attributeValue("role"), "the role is none"),
            () -> assertEquals(List.of(), statusCodes(leave), "Ada is given no status code"),
            () -> assertEquals(1, toBea.size(), "Bea is told once that she leaves: " + routed),
            () -> assertEquals(List.of("110"), statusCodes(toBea.get(0)), "Bea's copy is marked as her own presence"),
            () -> assertEquals(storedBefore, bea.getPresence().toXML(), "the occupant's stored presence is unchanged"),
            () -> assertTrue(events.isEmpty(), "no event is fired by the presence alone: " + log));
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    public void testLeavePresenceAddsTheMucUserElementWhenItIsMissing(final Off off) throws Exception {
        // Arrange
        createRoom(off, "c2-bare-" + off);
        join(ADA, "Ada");
        final MUCOccupant bea = join(BEA, "Bea");
        final Presence bare = new Presence();
        bare.setFrom(bea.getOccupantJID());
        bea.setPresence(bare);
        forget();

        // Act
        room.sendLeavePresenceToExistingOccupants(bea).get(10, TimeUnit.SECONDS);

        // Assert
        final List<Packet> toAda = routedTo(ADA);
        assertEquals(1, toAda.size(), "Ada is told once that Bea leaves: " + routed);
        final Element x = toAda.get(0).getElement().element(org.dom4j.QName.get("x", MUC_USER_NS));
        assertAll(
            () -> assertNotNull(x, "a muc#user element is added"),
            () -> assertEquals("none", x.element("item").attributeValue("role"), "with an item of role none"),
            () -> assertEquals(List.of(), statusCodes(toAda.get(0)), "and no status code"));
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    public void testLeaveOfAnOccupantWhosePresenceIsNotBroadcastIsSentOnlyToThatOccupant(final Off off) throws Exception {
        // Arrange
        createRoom(off, "c2-quiet-" + off);
        join(ADA, "Ada");
        final MUCOccupant bea = join(BEA, "Bea");
        room.setRolesToBroadcastPresence(List.of(Role.moderator));
        forget();

        // Act
        room.sendLeavePresenceToExistingOccupants(bea).get(10, TimeUnit.SECONDS);

        // Assert
        assertAll(
            () -> assertTrue(routedTo(ADA).isEmpty(), "Ada is not told: " + routed),
            () -> assertEquals(1, routedTo(BEA).size(), "Bea alone is told: " + routed),
            () -> assertEquals(Presence.Type.unavailable, ((Presence) routedTo(BEA).get(0)).getType(), "Bea is told she left"));
    }

    // --- 3. MUCRoom.joinRoom, new occupant ------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Off.class)
    public void testNewOccupantJoins(final Off off) throws Exception {
        // Arrange
        createRoom(off, "c3-join-" + off);
        join(ADA, "Ada");
        forget();
        final long start = System.nanoTime();

        // Act
        final MUCOccupant bea = join(BEA, "Bea");
        final long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        // Assert
        final List<Packet> toBea = routedTo(BEA);
        final List<Packet> toAda = routedTo(ADA);
        assertAll(
            () -> assertTrue(tookMillis < 5_000, "a join does not wait: " + tookMillis + " ms"),
            () -> assertEquals(2, room.getOccupantsCount(), "Bea is added"),
            () -> assertSame(bea, room.getOccupantByFullJID(BEA), "the occupant returned is the one stored"),
            () -> assertEquals(Role.participant, bea.getRole(), "Bea is a participant"),
            () -> assertEquals(Affiliation.none, bea.getAffiliation(), "Bea has no affiliation"),
            () -> assertEquals(List.of("occupantJoined"), eventNames(), "one event is fired: an occupant joined"),
            () -> assertEquals(1, toAda.size(), "Ada is sent Bea's presence: " + toAda),
            () -> assertEquals(bea.getOccupantJID(), toAda.get(0).getFrom(), "from Bea's address in the room"),
            () -> assertTrue(toBea.stream().anyMatch(p -> p instanceof Presence && p.getFrom().getResource().equals("Ada")), "Bea is sent Ada's presence: " + toBea),
            () -> assertTrue(toBea.stream().anyMatch(p -> p instanceof Presence && statusCodes(p).contains("110")), "Bea is sent her own presence, marked as hers: " + toBea),
            () -> assertTrue(routed.stream().noneMatch(p -> p.getTo() != null && (NORTH.getDomain().equals(p.getTo().getDomain()) || WEST.getDomain().equals(p.getTo().getDomain()))),
                "nothing is sent to another server: " + routed));
    }

    // --- 4. MUCRoom.joinRoom, occupant joining again ----------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Off.class)
    public void testOccupantJoinsAgainWithTheSameNickname(final Off off) throws Exception {
        // Arrange
        createRoom(off, "c4-rejoin-" + off);
        join(ADA, "Ada");
        final MUCOccupant bea = join(BEA, "Bea");
        forget();

        // Act
        final MUCOccupant again = room.joinRoom("Bea", null, null, BEA, joinPresence(BEA, "Bea", "back"));

        // Assert
        final List<Packet> toBea = routedTo(BEA);
        assertAll(
            () -> assertSame(bea, again, "the occupant that was there is returned"),
            () -> assertEquals(2, room.getOccupantsCount(), "no occupant is added"),
            () -> assertEquals("back", bea.getPresence().getStatus(), "the occupant's presence is the latest"),
            () -> assertFalse(eventNames().contains("occupantJoined"), "no join event is fired again: " + log),
            () -> assertTrue(toBea.stream().anyMatch(p -> p instanceof Presence && statusCodes(p).contains("110")), "Bea is sent her own presence again: " + toBea),
            () -> assertTrue(toBea.stream().anyMatch(p -> p instanceof Presence && "Ada".equals(p.getFrom().getResource())), "Bea is sent Ada's presence again: " + toBea));
    }

    // --- 5. MultiUserChatServiceImpl.shutdown ------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Off.class)
    public void testShutdownOfAServiceThatNeverUsedFmuc(final Off off) throws Exception {
        // Arrange
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(off.serverSwitch);
        final int sessionListenersBefore = listenerCount(ServerSessionEventDispatcher.class);
        final int mucListenersBefore = listenerCount(MUCEventDispatcher.class);
        final int clusterListenersBefore = listenerCount(ClusterManager.class);
        final Set<String> threadsBefore = Thread.getAllStackTraces().keySet().stream().map(Thread::getName).collect(Collectors.toSet());
        service = new MultiUserChatServiceImpl(1L, "talk", null, false);
        service.initialize(server);
        forget();
        final long start = System.nanoTime();

        // Act
        service.shutdown();
        final long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        // Assert
        final Set<String> newThreads = Thread.getAllStackTraces().keySet().stream().filter(Thread::isAlive).map(Thread::getName)
            .filter(name -> !threadsBefore.contains(name)).collect(Collectors.toSet());
        assertAll(
            () -> assertTrue(tookMillis < 2_000, "shutdown returns at once: " + tookMillis + " ms"),
            () -> assertFalse(service.isServiceEnabled(), "the service is disabled"),
            () -> assertEquals(sessionListenersBefore, listenerCount(ServerSessionEventDispatcher.class), "no server session listener is left behind"),
            () -> assertEquals(mucListenersBefore, listenerCount(MUCEventDispatcher.class), "no room event listener is left behind"),
            () -> assertEquals(clusterListenersBefore, listenerCount(ClusterManager.class), "no cluster listener is left behind"),
            () -> assertTrue(newThreads.stream().noneMatch(name -> name.toLowerCase().contains("fmuc")), "no FMUC thread is left running: " + newThreads),
            () -> assertTrue(routed.isEmpty(), "nothing is sent: " + routed));
    }

    /** The number of listeners in the first static collection or map of listeners that a class holds. */
    private static int listenerCount(final Class<?> holder) throws Exception {
        for (final Field field : holder.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) && field.getName().toLowerCase().contains("listener")) {
                field.setAccessible(true);
                final Object value = field.get(null);
                if (value instanceof Collection) {
                    return ((Collection<?>) value).size();
                }
                if (value instanceof java.util.Map) {
                    return ((java.util.Map<?, ?>) value).size();
                }
            }
        }
        throw new IllegalStateException("No static collection of listeners found in " + holder);
    }
}
