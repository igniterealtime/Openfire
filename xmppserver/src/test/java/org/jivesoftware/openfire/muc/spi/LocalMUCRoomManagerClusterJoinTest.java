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
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.RoutingTable;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.jivesoftware.openfire.muc.Role;
import org.jivesoftware.util.cache.Cache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Presence;

import java.lang.reflect.Field;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Tests how {@link LocalMUCRoomManager#restoreCacheContentAfterJoin(OccupantManager)} merges the occupants of the local
 * cluster node into the rooms that the cluster provides.
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class LocalMUCRoomManagerClusterJoinTest
{
    private static final String ROOM_NAME = "test-room";

    private MultiUserChatService service;
    private LocalMUCRoomManager roomManager;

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

        final XMPPServer xmppServer = Fixtures.mockXMPPServer();
        final MultiUserChatManager mucManager = mock(MultiUserChatManager.class);
        lenient().doReturn(service).when(mucManager).getMultiUserChatService(anyString());
        lenient().doReturn(service).when(mucManager).getMultiUserChatService(any(JID.class));
        lenient().doReturn(mucManager).when(xmppServer).getMultiUserChatManager();
        lenient().doReturn(mock(RoutingTable.class)).when(xmppServer).getRoutingTable();
        lenient().doReturn(mock(PacketRouter.class)).when(xmppServer).getPacketRouter();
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
     * A user that is in a room with one client on the local cluster node and another client on another node, using
     * the same nickname for both, must not be removed from the room when the local node joins the cluster: the nickname
     * is not used by a different user.
     */
    @Test
    public void testSameUserWithSameNicknameOnTwoNodesIsNotKicked() throws Exception
    {
        // Setup test fixture.
        final JID localClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        final JID remoteClient = new JID("john", Fixtures.XMPP_DOMAIN, "phone");
        final String nickname = "John";

        // The local node's own copy of the room has the local client.
        final MUCRoom localRoom = new MUCRoom(service, ROOM_NAME);
        localRoom.occupants.add(occupant(localRoom, nickname, localClient));
        roomManager.getLocalRooms().put(ROOM_NAME, localRoom);

        // The room as the cluster provides it has the other client, that is connected to another node.
        final MUCRoom roomInCluster = new MUCRoom(service, ROOM_NAME);
        roomInCluster.occupants.add(occupant(roomInCluster, nickname, remoteClient));
        roomManager.getROOM_CACHE().put(ROOM_NAME, roomInCluster);

        final OccupantManager occupantManager = mock(OccupantManager.class);
        final OccupantManager.Occupant localOccupant = new OccupantManager.Occupant(ROOM_NAME, nickname, localClient);
        doReturn(Set.of(localOccupant)).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        final Set<OccupantManager.Occupant> retained = roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        final Set<JID> occupantsAfterMerge = roomManager.get(ROOM_NAME).getOccupants().stream().map(MUCOccupant::getUserAddress).collect(Collectors.toSet());
        assertEquals(Set.of(localClient, remoteClient), occupantsAfterMerge, "Both clients of the user should be occupants of the merged room, as a user may use the same nickname from more than one client.");
        assertTrue(retained.contains(localOccupant), "The local client should remain registered as a local occupant after the merge.");
        verify(occupantManager, never().description("No occupant should be reported as kicked because of a nickname clash with a client of the same user.")).occupantNickKicked(any(), any());
    }

    /**
     * Two different users that use the same nickname in a room, one on the local cluster node and one on another node,
     * must still both be removed from the room when the local node joins the cluster (OF-2165).
     */
    @Test
    public void testDifferentUsersWithSameNicknameOnTwoNodesAreKicked() throws Exception
    {
        // Setup test fixture.
        final JID localClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        final JID remoteClient = new JID("jane", Fixtures.XMPP_DOMAIN, "phone");
        final String nickname = "J";

        final MUCRoom localRoom = new MUCRoom(service, ROOM_NAME);
        localRoom.occupants.add(occupant(localRoom, nickname, localClient));
        roomManager.getLocalRooms().put(ROOM_NAME, localRoom);

        final MUCRoom roomInCluster = new MUCRoom(service, ROOM_NAME);
        roomInCluster.occupants.add(occupant(roomInCluster, nickname, remoteClient));
        roomManager.getROOM_CACHE().put(ROOM_NAME, roomInCluster);

        final OccupantManager occupantManager = mock(OccupantManager.class);
        final OccupantManager.Occupant localOccupant = new OccupantManager.Occupant(ROOM_NAME, nickname, localClient);
        doReturn(Set.of(localOccupant)).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        final Set<OccupantManager.Occupant> retained = roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        assertTrue(roomManager.get(ROOM_NAME).getOccupants().isEmpty(), "Both users should have been removed from the merged room, as they used the same nickname.");
        assertTrue(retained.isEmpty(), "The local client should no longer be registered as a local occupant after it was kicked.");
        verify(occupantManager, times(1).description("The nickname clash should be reported once, so that other cluster nodes update their registrations.")).occupantNickKicked(any(), any());
    }

    /**
     * A user of another XMPP domain that is in a room with two clients under one nickname is registered as a local
     * occupant on every cluster node, and stays in the room when a node leaves. When that node joins the cluster again,
     * both clients must remain in the room, each once.
     */
    @Test
    public void testFederatedUserAlreadyInClusterRoomIsKeptOnce() throws Exception
    {
        // Setup test fixture.
        final JID firstClient = new JID("jane", "example.com", "laptop");
        final JID secondClient = new JID("jane", "example.com", "phone");
        final String nickname = "Jane";

        final MUCRoom localRoom = new MUCRoom(service, ROOM_NAME);
        localRoom.occupants.add(occupant(localRoom, nickname, firstClient));
        localRoom.occupants.add(occupant(localRoom, nickname, secondClient));
        roomManager.getLocalRooms().put(ROOM_NAME, localRoom);

        final MUCRoom roomInCluster = new MUCRoom(service, ROOM_NAME);
        roomInCluster.occupants.add(occupant(roomInCluster, nickname, firstClient));
        roomInCluster.occupants.add(occupant(roomInCluster, nickname, secondClient));
        roomManager.getROOM_CACHE().put(ROOM_NAME, roomInCluster);

        final OccupantManager occupantManager = mock(OccupantManager.class);
        final OccupantManager.Occupant firstOccupant = new OccupantManager.Occupant(ROOM_NAME, nickname, firstClient);
        final OccupantManager.Occupant secondOccupant = new OccupantManager.Occupant(ROOM_NAME, nickname, secondClient);
        doReturn(Set.of(firstOccupant, secondOccupant)).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        final Set<OccupantManager.Occupant> retained = roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        final List<JID> occupantsAfterMerge = roomManager.get(ROOM_NAME).getOccupants().stream().map(MUCOccupant::getUserAddress).sorted(Comparator.comparing(JID::toString)).collect(Collectors.toList());
        assertEquals(List.of(firstClient, secondClient), occupantsAfterMerge, "Each client of the user should be an occupant of the merged room exactly once.");
        assertEquals(Set.of(firstOccupant, secondOccupant), retained, "Both clients should remain registered as occupants after the merge.");
        verify(occupantManager, never().description("No occupant should be reported as kicked because of a nickname clash with a client of the same user.")).occupantNickKicked(any(), any());
    }

    /**
     * A client that the room in the cluster already holds under another nickname (for example after a nickname change
     * while the local node was not part of the cluster) must not be added a second time when the local node joins the
     * cluster: the room keeps the client once, under the nickname that the cluster has.
     */
    @Test
    public void testClientAlreadyInClusterRoomUnderOtherNicknameIsKeptOnce() throws Exception
    {
        // Setup test fixture.
        final JID client = new JID("jane", "example.com", "laptop");

        final MUCRoom localRoom = new MUCRoom(service, ROOM_NAME);
        localRoom.occupants.add(occupant(localRoom, "Jane", client));
        roomManager.getLocalRooms().put(ROOM_NAME, localRoom);

        final MUCRoom roomInCluster = new MUCRoom(service, ROOM_NAME);
        roomInCluster.occupants.add(occupant(roomInCluster, "Janet", client));
        roomManager.getROOM_CACHE().put(ROOM_NAME, roomInCluster);

        final OccupantManager occupantManager = mock(OccupantManager.class);
        doReturn(Set.of(new OccupantManager.Occupant(ROOM_NAME, "Jane", client))).when(occupantManager).getLocalOccupants();

        // Execute system under test.
        roomManager.restoreCacheContentAfterJoin(occupantManager);

        // Verify result.
        final List<MUCOccupant> occupantsAfterMerge = roomManager.get(ROOM_NAME).getOccupants().stream().toList();
        assertEquals(1, occupantsAfterMerge.size(), "The client should be an occupant of the merged room exactly once, not once per nickname.");
        assertEquals(client, occupantsAfterMerge.get(0).getUserAddress(), "The occupant of the merged room should be the client.");
        assertEquals("Janet", occupantsAfterMerge.get(0).getNickname(), "The client should keep the nickname that the room in the cluster has.");
        verify(occupantManager, never().description("No occupant should be reported as kicked, as no other user uses either nickname.")).occupantNickKicked(any(), any());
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
