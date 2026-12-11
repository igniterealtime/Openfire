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
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCEventDispatcher;
import org.jivesoftware.openfire.muc.MUCEventListener;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.jivesoftware.openfire.muc.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Presence;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * Tests how {@link LocalMUCRoomManager#restoreCacheContentAfterLeave(Set)} restores the rooms of the local cluster node
 * after it left the cluster.
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class LocalMUCRoomManagerClusterLeaveTest
{
    private static final String ROOM_NAME = "test-room";

    private MultiUserChatService service;
    private LocalMUCRoomManager roomManager;
    private MUCEventListener listener;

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
    public void setUp()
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
        //noinspection deprecation
        XMPPServer.setInstance(xmppServer);

        roomManager = new LocalMUCRoomManager(service);
    }

    /**
     * Removes the listener and the rooms that a test added.
     */
    @AfterEach
    public void tearDown()
    {
        if (listener != null) {
            MUCEventDispatcher.removeListener(listener);
        }
        roomManager.remove(ROOM_NAME);
        roomManager.getROOM_CACHE().clear();
        Fixtures.clearExistingProperties();
    }

    /**
     * When the local node has left the cluster, the occupants that were connected to other nodes are removed from the
     * rooms of the local node. Listeners for MUC events that are notified of such a removal, and that look up the room,
     * must find the room of the local node, with its local occupants. If they do not, the MUC service reloads the room
     * from the database, and the local occupants are lost when the node joins the cluster again.
     */
    @Test
    public void testRoomIsInCacheWhenListenersAreToldOfRemovedOccupants() throws Exception
    {
        // Setup test fixture.
        final JID localClient = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");
        final JID remoteClient = new JID("jane", Fixtures.XMPP_DOMAIN, "phone");

        final MUCRoom room = new MUCRoom(service, ROOM_NAME);
        room.occupants.add(occupant(room, "John", localClient));
        room.occupants.add(occupant(room, "Jane", remoteClient));
        roomManager.add(room);

        // Leaving the cluster replaces the clustered cache with an empty, local one.
        roomManager.getROOM_CACHE().clear();

        // A listener that looks up the room when it is told that an occupant left, as plugins do. When the room is not in
        // the cache, the lookup adds a room loaded from the database, as MultiUserChatService#getChatRoom does.
        final List<MUCRoom> roomsSeenByListener = new ArrayList<>();
        listener = mock(MUCEventListener.class);
        doAnswer(invocation -> {
            final String roomName = ((JID) invocation.getArgument(0)).getNode();
            final MUCRoom found = roomManager.get(roomName);
            roomsSeenByListener.add(found);
            if (found == null) {
                roomManager.add(new MUCRoom(service, roomName));
            }
            return null;
        }).when(listener).occupantLeft(any(), any(), any());
        MUCEventDispatcher.addListener(listener);

        final Set<OccupantManager.Occupant> occupantsOnRemovedNodes = Set.of(new OccupantManager.Occupant(ROOM_NAME, "Jane", remoteClient));

        // Execute system under test.
        roomManager.restoreCacheContentAfterLeave(occupantsOnRemovedNodes);

        // Verify result.
        assertEquals(1, roomsSeenByListener.size(), "The listener should have been told once that an occupant left the room.");
        assertSame(room, roomsSeenByListener.get(0), "While being told that an occupant left, the listener should find the local node's room in the cache.");
        final Set<JID> occupantsAfterLeave = roomManager.get(ROOM_NAME).getOccupants().stream().map(MUCOccupant::getUserAddress).collect(Collectors.toSet());
        assertEquals(Set.of(localClient), occupantsAfterLeave, "After leaving the cluster, only the occupant on the local node should remain in the room.");
        assertSame(roomManager.get(ROOM_NAME), roomManager.getLocalRooms().get(ROOM_NAME), "The local copy of the room should be the room that is in the cache.");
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
