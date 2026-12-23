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
import org.jivesoftware.openfire.RoutingTable;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.handler.PresenceUpdateHandler;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.jivesoftware.openfire.muc.Role;
import org.jivesoftware.openfire.spi.RoutingTableImpl;
import org.jivesoftware.util.cache.Cache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Tests what {@link LocalMUCRoomManager#restoreCacheContentAfterJoin(OccupantManager)} does with occupants that are
 * registered on the local cluster node, but that are not in the local node's copy of their room.
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class LocalMUCRoomManagerUnrestorableOccupantTest
{
    private static final String ROOM_NAME = "test-room";

    private MultiUserChatService service;
    private LocalMUCRoomManager roomManager;
    private PacketRouter packetRouter;
    private XMPPServer xmppServer;

    /**
     * Prepares an Openfire home and configuration that do not need a database.
     */
    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    /**
     * Creates a mocked XMPP server with a mocked MUC service, and a room manager for that service.
     */
    @BeforeEach
    public void setUp() throws Exception
    {
        Fixtures.clearExistingProperties();
        MultiUserChatManager.MASTER_KEY.setValue("unit-test-master-key"); // needed to generate occupant IDs
        service = mock(MultiUserChatService.class);
        lenient().doReturn("conference").when(service).getServiceName();
        lenient().doReturn("conference." + Fixtures.XMPP_DOMAIN).when(service).getServiceDomain();

        xmppServer = Fixtures.mockXMPPServer();
        final MultiUserChatManager mucManager = mock(MultiUserChatManager.class);
        lenient().doReturn(service).when(mucManager).getMultiUserChatService(anyString());
        lenient().doReturn(service).when(mucManager).getMultiUserChatService(any(JID.class));
        lenient().doReturn(mucManager).when(xmppServer).getMultiUserChatManager();
        lenient().doReturn(mock(RoutingTable.class)).when(xmppServer).getRoutingTable();
        lenient().doReturn(mock(PresenceUpdateHandler.class)).when(xmppServer).getPresenceUpdateHandler();
        packetRouter = mock(PacketRouter.class);
        lenient().doReturn(packetRouter).when(xmppServer).getPacketRouter();
        //noinspection deprecation
        XMPPServer.setInstance(xmppServer);

        roomManager = new LocalMUCRoomManager(service);

        // The local cache implementation that unit tests use cannot register the listener for cluster events that
        // joining a cluster registers.
        final Cache<String, MUCRoom> roomCache = spy(roomManager.getROOM_CACHE());
        lenient().doReturn("test-listener").when(roomCache).addClusteredCacheEntryListener(any(), anyBoolean(), anyBoolean());
        final Field roomCacheField = LocalMUCRoomManager.class.getDeclaredField("ROOM_CACHE");
        roomCacheField.setAccessible(true);
        roomCacheField.set(roomManager, roomCache);
    }

    /**
     * Removes the rooms that a test added to the (static) cache.
     */
    @AfterEach
    public void tearDown()
    {
        roomManager.getROOM_CACHE().clear();
        Fixtures.clearExistingProperties();
    }

    /**
     * An occupant that is registered on the local node but missing from the node's copy of a room that the cluster
     * also has, must be removed: it is no longer reported as a local occupant, its registration is removed, it is told
     * that it was removed because of a technical problem (status codes 110 and 333), and so is another occupant of the
     * room on the local node (status code 333).
     */
    @Test
    public void testUnrestorableOccupantIsRemovedAndTold() throws Exception
    {
        // Setup test fixture.
        final JID lostClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        final JID otherLocalClient = new JID("jane", Fixtures.XMPP_DOMAIN, "phone");

        // The local copy of the room lacks the occupant 'John', that the local node still has registered.
        final MUCRoom localRoom = new MUCRoom(service, ROOM_NAME);
        localRoom.occupants.add(occupant(localRoom, "Jane", otherLocalClient));
        roomManager.getLocalRooms().put(ROOM_NAME, localRoom);

        final MUCRoom roomInCluster = new MUCRoom(service, ROOM_NAME);
        roomManager.getROOM_CACHE().put(ROOM_NAME, roomInCluster);

        final OccupantManager occupantManager = occupantManagerMock();
        final OccupantManager.Occupant lostOccupant = new OccupantManager.Occupant(ROOM_NAME, "John", lostClient);
        final OccupantManager.Occupant otherLocalOccupant = new OccupantManager.Occupant(ROOM_NAME, "Jane", otherLocalClient);
        doReturn(Set.of(lostOccupant, otherLocalOccupant)).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        final Set<OccupantManager.Occupant> retained = roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        assertEquals(Set.of(otherLocalOccupant), retained, "Only the occupant that was restored to the room should be reported as a local occupant, so that the other cluster nodes are not told about the lost one.");
        verify(occupantManager, times(1).description("The registration of the occupant that could not be restored should be removed.")).occupantLeft(roomInCluster.getJID(), lostClient, "John");

        final List<Presence> presences = routedPresences();
        final Presence toLost = presenceTo(presences, lostClient);
        assertEquals(Presence.Type.unavailable, toLost.getType(), "The occupant that could not be restored should receive an 'unavailable' presence from the room.");
        assertEquals(new JID(ROOM_NAME, service.getServiceDomain(), "John"), toLost.getFrom(), "The presence to the occupant that could not be restored should come from its own occupant JID.");
        assertEquals(Set.of("110", "333"), statusCodes(toLost), "The occupant that could not be restored should be told the presence is about itself (110), and that it was removed because of a technical problem (333).");

        final Presence toOther = presenceTo(presences, otherLocalClient);
        assertEquals(Presence.Type.unavailable, toOther.getType(), "Another occupant of the room on the local node should be told that the occupant left.");
        assertEquals(new JID(ROOM_NAME, service.getServiceDomain(), "John"), toOther.getFrom(), "The presence to the other occupant should come from the occupant JID of the occupant that was removed.");
        assertEquals(Set.of("333"), statusCodes(toOther), "The other occupant should be told that the occupant was removed because of a technical problem (333).");
    }

    /**
     * An occupant that is registered on the local node but missing from the node's copy of a room that the cluster does
     * not have yet must be removed and told so, too.
     */
    @Test
    public void testUnrestorableOccupantOfRoomUnknownToClusterIsRemovedAndTold() throws Exception
    {
        // Setup test fixture.
        final JID lostClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        final MUCRoom localRoom = new MUCRoom(service, ROOM_NAME);
        roomManager.getLocalRooms().put(ROOM_NAME, localRoom);

        final OccupantManager occupantManager = occupantManagerMock();
        final OccupantManager.Occupant lostOccupant = new OccupantManager.Occupant(ROOM_NAME, "John", lostClient);
        doReturn(Set.of(lostOccupant)).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        final Set<OccupantManager.Occupant> retained = roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        assertTrue(retained.isEmpty(), "The occupant that could not be restored should not be reported as a local occupant.");
        verify(occupantManager, times(1).description("The registration of the occupant that could not be restored should be removed.")).occupantLeft(localRoom.getJID(), lostClient, "John");
        assertEquals(Set.of("110", "333"), statusCodes(presenceTo(routedPresences(), lostClient)), "The occupant that could not be restored should be told that it was removed because of a technical problem.");
    }

    /**
     * When another client of the same user still uses the nickname in the room, the client that could not be restored
     * must still be told it was removed, but the other occupants must not be told that the nickname left the room.
     */
    @Test
    public void testOthersAreNotToldWhenNicknameRemainsInUse() throws Exception
    {
        // Setup test fixture.
        final JID lostClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        final JID remainingClient = new JID("john", Fixtures.XMPP_DOMAIN, "phone");
        final JID otherLocalClient = new JID("jane", Fixtures.XMPP_DOMAIN, "phone");

        final MUCRoom localRoom = new MUCRoom(service, ROOM_NAME);
        localRoom.occupants.add(occupant(localRoom, "Jane", otherLocalClient));
        roomManager.getLocalRooms().put(ROOM_NAME, localRoom);

        // The room as the cluster provides it has another client of the same user, under the same nickname.
        final MUCRoom roomInCluster = new MUCRoom(service, ROOM_NAME);
        roomInCluster.occupants.add(occupant(roomInCluster, "John", remainingClient));
        roomManager.getROOM_CACHE().put(ROOM_NAME, roomInCluster);

        final OccupantManager occupantManager = occupantManagerMock();
        final OccupantManager.Occupant lostOccupant = new OccupantManager.Occupant(ROOM_NAME, "John", lostClient);
        final OccupantManager.Occupant otherLocalOccupant = new OccupantManager.Occupant(ROOM_NAME, "Jane", otherLocalClient);
        doReturn(Set.of(lostOccupant, otherLocalOccupant)).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        final List<Presence> presences = routedPresences();
        assertEquals(Set.of("110", "333"), statusCodes(presenceTo(presences, lostClient)), "The client that could not be restored should be told that it was removed.");
        assertFalse(presences.stream().anyMatch(p -> otherLocalClient.equals(p.getTo())), "The other occupant should not be told that the nickname left, as the nickname is still in use in the room.");
    }

    /**
     * A user of another XMPP domain is registered as an occupant on every cluster node, but a node's copy of a room only
     * holds the changes that this node made. Such a user that joined through another node, and is in the room that the
     * cluster provides, must not be removed when it is missing from the local node's copy.
     */
    @Test
    public void testFederatedOccupantInClusterRoomIsKept() throws Exception
    {
        // Setup test fixture.
        final JID federatedClient = new JID("jane", "example.com", "phone");
        final MUCRoom localRoom = new MUCRoom(service, ROOM_NAME);
        roomManager.getLocalRooms().put(ROOM_NAME, localRoom);

        final MUCRoom roomInCluster = new MUCRoom(service, ROOM_NAME);
        roomInCluster.occupants.add(occupant(roomInCluster, "Jane", federatedClient));
        roomManager.getROOM_CACHE().put(ROOM_NAME, roomInCluster);

        final OccupantManager occupantManager = occupantManagerMock();
        final OccupantManager.Occupant federatedOccupant = new OccupantManager.Occupant(ROOM_NAME, "Jane", federatedClient);
        doReturn(Set.of(federatedOccupant)).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        final Set<OccupantManager.Occupant> retained = roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        assertEquals(Set.of(federatedOccupant), retained, "An occupant that is in the room provided by the cluster should remain registered.");
        verify(occupantManager, never().description("An occupant that is in the room provided by the cluster should not be deregistered.")).occupantLeft(any(), any(), any());
        assertTrue(routedPresences().isEmpty(), "No presence should be sent about an occupant that is in the room provided by the cluster.");
    }

    /**
     * In a room that discloses real JIDs only to moderators, the presence that tells other occupants on the local node
     * that an occupant was removed must carry its real JID only when it is sent to a moderator.
     */
    @Test
    public void testRealJidIsDisclosedOnlyToModeratorsInSemiAnonymousRoom() throws Exception
    {
        // Setup test fixture.
        final JID lostClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        final JID participantClient = new JID("jane", Fixtures.XMPP_DOMAIN, "phone");
        final JID moderatorClient = new JID("mike", Fixtures.XMPP_DOMAIN, "desktop");

        final MUCRoom localRoom = new MUCRoom(service, ROOM_NAME);
        localRoom.setCanAnyoneDiscoverJID(false);
        localRoom.occupants.add(occupant(localRoom, "Jane", participantClient));
        localRoom.occupants.add(new MUCOccupant(localRoom, "Mike", Role.moderator, Affiliation.none, moderatorClient, new Presence()));
        roomManager.getLocalRooms().put(ROOM_NAME, localRoom);

        final MUCRoom roomInCluster = new MUCRoom(service, ROOM_NAME);
        roomInCluster.setCanAnyoneDiscoverJID(false);
        roomManager.getROOM_CACHE().put(ROOM_NAME, roomInCluster);

        final OccupantManager occupantManager = occupantManagerMock();
        doReturn(Set.of(
            new OccupantManager.Occupant(ROOM_NAME, "John", lostClient),
            new OccupantManager.Occupant(ROOM_NAME, "Jane", participantClient),
            new OccupantManager.Occupant(ROOM_NAME, "Mike", moderatorClient)
        )).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        final List<Presence> presences = routedPresences();
        assertNull(itemJid(presenceTo(presences, participantClient)), "A participant of a semi-anonymous room should not learn the real JID of the occupant that was removed.");
        assertEquals(lostClient.toString(), itemJid(presenceTo(presences, moderatorClient)), "A moderator of a semi-anonymous room should learn the real JID of the occupant that was removed.");
    }

    /**
     * When join and leave presences are disabled by configuration, the occupant that could not be restored must still be
     * told that it was removed, but the other occupants must not be told.
     */
    @Test
    public void testOthersAreNotToldWhenJoinPresenceIsDisabled() throws Exception
    {
        // Setup test fixture.
        MUCRoom.JOIN_PRESENCE_ENABLE.setValue(false);
        final JID lostClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        final JID otherLocalClient = new JID("jane", Fixtures.XMPP_DOMAIN, "phone");

        final MUCRoom localRoom = new MUCRoom(service, ROOM_NAME);
        localRoom.occupants.add(occupant(localRoom, "Jane", otherLocalClient));
        roomManager.getLocalRooms().put(ROOM_NAME, localRoom);
        roomManager.getROOM_CACHE().put(ROOM_NAME, new MUCRoom(service, ROOM_NAME));

        final OccupantManager occupantManager = occupantManagerMock();
        doReturn(Set.of(
            new OccupantManager.Occupant(ROOM_NAME, "John", lostClient),
            new OccupantManager.Occupant(ROOM_NAME, "Jane", otherLocalClient)
        )).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        final List<Presence> presences = routedPresences();
        assertEquals(Set.of("110", "333"), statusCodes(presenceTo(presences, lostClient)), "The occupant that could not be restored should be told that it was removed, even when join presences are disabled.");
        assertFalse(presences.stream().anyMatch(p -> otherLocalClient.equals(p.getTo())), "The other occupant should not be told that the occupant left, as join presences are disabled.");
    }

    /**
     * When the room does not broadcast the presence of every role, the role that the occupant had is not known, so the
     * other occupants must not be told that it left. The occupant that could not be restored must still be told.
     */
    @Test
    public void testOthersAreNotToldWhenRoomRestrictsPresenceBroadcast() throws Exception
    {
        // Setup test fixture.
        final JID lostClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        final JID otherLocalClient = new JID("jane", Fixtures.XMPP_DOMAIN, "phone");

        final MUCRoom localRoom = new MUCRoom(service, ROOM_NAME);
        localRoom.occupants.add(occupant(localRoom, "Jane", otherLocalClient));
        roomManager.getLocalRooms().put(ROOM_NAME, localRoom);
        final MUCRoom roomInCluster = new MUCRoom(service, ROOM_NAME);
        roomInCluster.setRolesToBroadcastPresence(List.of(Role.moderator));
        roomManager.getROOM_CACHE().put(ROOM_NAME, roomInCluster);

        final OccupantManager occupantManager = occupantManagerMock();
        doReturn(Set.of(
            new OccupantManager.Occupant(ROOM_NAME, "John", lostClient),
            new OccupantManager.Occupant(ROOM_NAME, "Jane", otherLocalClient)
        )).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        final List<Presence> presences = routedPresences();
        assertEquals(Set.of("110", "333"), statusCodes(presenceTo(presences, lostClient)), "The occupant that could not be restored should be told that it was removed, even when the room restricts presence broadcast.");
        assertFalse(presences.stream().anyMatch(p -> otherLocalClient.equals(p.getTo())), "The other occupant should not be told that the occupant left, as the room does not broadcast the presence of every role.");
    }

    /**
     * Users of another XMPP domain are not told by the local node that an occupant was removed, as the other cluster
     * nodes told them when the local node left the cluster.
     */
    @Test
    public void testFederatedOccupantIsNotToldAboutRemovedOccupant() throws Exception
    {
        // Setup test fixture.
        final JID lostClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        final JID federatedClient = new JID("jane", "example.com", "phone");

        roomManager.getLocalRooms().put(ROOM_NAME, new MUCRoom(service, ROOM_NAME));
        final MUCRoom roomInCluster = new MUCRoom(service, ROOM_NAME);
        roomInCluster.occupants.add(occupant(roomInCluster, "Jane", federatedClient));
        roomManager.getROOM_CACHE().put(ROOM_NAME, roomInCluster);

        final OccupantManager occupantManager = occupantManagerMock();
        doReturn(Set.of(
            new OccupantManager.Occupant(ROOM_NAME, "John", lostClient),
            new OccupantManager.Occupant(ROOM_NAME, "Jane", federatedClient)
        )).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        final List<Presence> presences = routedPresences();
        assertEquals(Set.of("110", "333"), statusCodes(presenceTo(presences, lostClient)), "The occupant that could not be restored should be told that it was removed.");
        assertFalse(presences.stream().anyMatch(p -> federatedClient.equals(p.getTo())), "A user of another domain should not be told by this node that the occupant left.");
    }

    /**
     * An occupant that left the room while the local node joined the cluster is no longer registered. It must not be
     * deregistered again, and nobody must be told that it was removed.
     */
    @Test
    public void testOccupantThatLeftInTheMeantimeIsNotTold() throws Exception
    {
        // Setup test fixture.
        final JID leftClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        final JID otherLocalClient = new JID("jane", Fixtures.XMPP_DOMAIN, "phone");

        final MUCRoom localRoom = new MUCRoom(service, ROOM_NAME);
        localRoom.occupants.add(occupant(localRoom, "Jane", otherLocalClient));
        roomManager.getLocalRooms().put(ROOM_NAME, localRoom);
        roomManager.getROOM_CACHE().put(ROOM_NAME, new MUCRoom(service, ROOM_NAME));

        final OccupantManager occupantManager = occupantManagerMock();
        final OccupantManager.Occupant leftOccupant = new OccupantManager.Occupant(ROOM_NAME, "John", leftClient);
        final OccupantManager.Occupant otherLocalOccupant = new OccupantManager.Occupant(ROOM_NAME, "Jane", otherLocalClient);
        doReturn(Set.of(leftOccupant, otherLocalOccupant)).when(occupantManager).getLocalOccupants();
        doReturn(false).when(occupantManager).exists(leftOccupant);

        // Execute system under test.
        final Set<OccupantManager.Occupant> retained = roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        assertEquals(Set.of(otherLocalOccupant), retained, "An occupant that left in the meantime should not be reported as a local occupant.");
        verify(occupantManager, never().description("An occupant that is no longer registered should not be deregistered again.")).occupantLeft(any(), any(), any());
        assertTrue(routedPresences().isEmpty(), "Nobody should be told about an occupant that left the room in the meantime.");
    }

    /**
     * When several clients that share a nickname (compared ignoring case) could not be restored, each client must be
     * told that it was removed, but the other occupants must be told only once that the nickname left.
     */
    @Test
    public void testOthersAreToldOnceWhenSeveralClientsOfNicknameAreRemoved() throws Exception
    {
        // Setup test fixture.
        final JID lostLaptop = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        final JID lostPhone = new JID("john", Fixtures.XMPP_DOMAIN, "phone");
        final JID otherLocalClient = new JID("jane", Fixtures.XMPP_DOMAIN, "phone");

        final MUCRoom localRoom = new MUCRoom(service, ROOM_NAME);
        localRoom.occupants.add(occupant(localRoom, "Jane", otherLocalClient));
        roomManager.getLocalRooms().put(ROOM_NAME, localRoom);
        roomManager.getROOM_CACHE().put(ROOM_NAME, new MUCRoom(service, ROOM_NAME));

        final OccupantManager occupantManager = occupantManagerMock();
        doReturn(Set.of(
            new OccupantManager.Occupant(ROOM_NAME, "John", lostLaptop),
            new OccupantManager.Occupant(ROOM_NAME, "john", lostPhone),
            new OccupantManager.Occupant(ROOM_NAME, "Jane", otherLocalClient)
        )).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        final List<Presence> presences = routedPresences();
        assertEquals(Set.of("110", "333"), statusCodes(presenceTo(presences, lostLaptop)), "Each client that could not be restored should be told that it was removed.");
        assertEquals(Set.of("110", "333"), statusCodes(presenceTo(presences, lostPhone)), "Each client that could not be restored should be told that it was removed.");
        assertEquals(1, presences.stream().filter(p -> otherLocalClient.equals(p.getTo())).count(), "The other occupant should be told only once that the nickname left.");
    }

    /**
     * Before presences are sent to local users, the client routes of the local node must be restored to the routing
     * table, which may not have done so yet after joining the cluster.
     */
    @Test
    public void testLocalClientRoutesAreRestoredBeforeTelling() throws Exception
    {
        // Setup test fixture.
        final RoutingTableImpl routingTable = mock(RoutingTableImpl.class);
        doReturn(routingTable).when(xmppServer).getRoutingTable();
        final JID lostClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        roomManager.getLocalRooms().put(ROOM_NAME, new MUCRoom(service, ROOM_NAME));

        final OccupantManager occupantManager = occupantManagerMock();
        doReturn(Set.of(new OccupantManager.Occupant(ROOM_NAME, "John", lostClient))).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        final InOrder inOrder = inOrder(routingTable, packetRouter);
        assertDoesNotThrow(() -> inOrder.verify(routingTable).addLocalClientRoutesToCache(), "The client routes of the local node should be restored.");
        assertDoesNotThrow(() -> inOrder.verify(packetRouter).route(any(Presence.class)), "The occupant that could not be restored should be told after the client routes were restored, as routing to it needs its client route.");
    }

    /**
     * An occupant that joins the room again after it was deregistered, but before it was told that it was removed, must
     * not be told that it was removed.
     */
    @Test
    public void testOccupantThatJoinedAgainIsNotTold() throws Exception
    {
        // Setup test fixture.
        final JID lostClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        roomManager.getLocalRooms().put(ROOM_NAME, new MUCRoom(service, ROOM_NAME));
        final MUCRoom roomInCluster = new MUCRoom(service, ROOM_NAME);
        roomManager.getROOM_CACHE().put(ROOM_NAME, roomInCluster);

        final OccupantManager occupantManager = occupantManagerMock();
        doReturn(Set.of(new OccupantManager.Occupant(ROOM_NAME, "John", lostClient))).when(occupantManager).getLocalOccupants();
        // The client joins the room again right after its registration is removed.
        doAnswer(invocation -> {
            roomInCluster.occupants.add(occupant(roomInCluster, "John", lostClient));
            roomManager.getROOM_CACHE().put(ROOM_NAME, roomInCluster);
            return null;
        }).when(occupantManager).occupantLeft(any(), any(), any());

        // Execute system under test.
        roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        assertTrue(routedPresences().isEmpty(), "An occupant that joined the room again should not be told that it was removed.");
    }

    /**
     * When the MUC service cannot be found, no occupant must be deregistered or told that it was removed.
     */
    @Test
    public void testNothingIsRemovedWhenServiceIsUnavailable() throws Exception
    {
        // Setup test fixture.
        final MultiUserChatManager mucManager = xmppServer.getMultiUserChatManager();
        doReturn(null).when(mucManager).getMultiUserChatService(anyString());
        final JID lostClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        roomManager.getLocalRooms().put(ROOM_NAME, new MUCRoom(service, ROOM_NAME));

        final OccupantManager occupantManager = occupantManagerMock();
        doReturn(Set.of(new OccupantManager.Occupant(ROOM_NAME, "John", lostClient))).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        verify(occupantManager, never().description("No occupant should be deregistered when the service is unavailable.")).occupantLeft(any(), any(), any());
        assertTrue(routedPresences().isEmpty(), "Nobody should be told about a removal when the service is unavailable.");
    }

    /**
     * Creates a mocked occupant manager that reports every occupant as registered.
     *
     * @return The occupant manager.
     */
    private static OccupantManager occupantManagerMock()
    {
        final OccupantManager result = mock(OccupantManager.class);
        lenient().doReturn(true).when(result).exists(any(OccupantManager.Occupant.class));
        return result;
    }

    /**
     * Returns the real JID that the MUC item of a presence discloses.
     *
     * @param presence The presence.
     * @return The value of the 'jid' attribute of the item, or null when there is none.
     */
    private static String itemJid(final Presence presence)
    {
        final Element x = presence.getChildElement("x", "http://jabber.org/protocol/muc#user");
        assertTrue(x != null && x.element("item") != null, "The presence should carry a MUC item.");
        return x.element("item").attributeValue("jid");
    }

    /**
     * Returns the presence stanzas that were routed, through either the Packet or the Presence variant of the router.
     *
     * @return The routed presences.
     */
    private List<Presence> routedPresences()
    {
        final ArgumentCaptor<Packet> packets = ArgumentCaptor.forClass(Packet.class);
        verify(packetRouter, atLeast(0)).route(packets.capture());
        final ArgumentCaptor<Presence> presences = ArgumentCaptor.forClass(Presence.class);
        verify(packetRouter, atLeast(0)).route(presences.capture());

        final List<Presence> result = new ArrayList<>(presences.getAllValues());
        packets.getAllValues().stream().filter(p -> p instanceof Presence).map(p -> (Presence) p).forEach(result::add);
        return result;
    }

    /**
     * Returns the one presence that was routed to an address.
     *
     * @param presences The routed presences.
     * @param to The addressee.
     * @return The presence.
     */
    private static Presence presenceTo(final List<Presence> presences, final JID to)
    {
        final List<Presence> matching = presences.stream().filter(p -> to.equals(p.getTo())).collect(Collectors.toList());
        assertEquals(1, matching.size(), "Exactly one presence should have been sent to " + to);
        return matching.get(0);
    }

    /**
     * Returns the MUC status codes of a presence.
     *
     * @param presence The presence.
     * @return The status codes.
     */
    private static Set<String> statusCodes(final Presence presence)
    {
        final Element x = presence.getChildElement("x", "http://jabber.org/protocol/muc#user");
        assertTrue(x != null, "The presence should carry MUC user information.");
        return x.elements("status").stream().map(e -> e.attributeValue("code")).collect(Collectors.toSet());
    }

    /**
     * Creates an occupant of a room.
     *
     * @param room The room.
     * @param nickname The nickname of the occupant.
     * @param userAddress The full JID of the user's client.
     * @return The occupant.
     */
    private static MUCOccupant occupant(final MUCRoom room, final String nickname, final JID userAddress)
    {
        return new MUCOccupant(room, nickname, Role.participant, Affiliation.none, userAddress, new Presence());
    }
}
