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
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * Tests the statistic of {@link LocalMUCRoomManager} that counts non-persistent rooms.
 *
 * @author Matthew Vivian
 */
public class LocalMUCRoomManagerStatisticsTest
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
    public void setUp()
    {
        Fixtures.clearExistingProperties();
        MultiUserChatManager.MASTER_KEY.setValue("unit-test-master-key");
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
     * Removes the rooms that a test added.
     */
    @AfterEach
    public void tearDown()
    {
        roomManager.remove(ROOM_NAME);
        roomManager.getROOM_CACHE().clear();
        roomManager.recomputeNonPersistentRoomCount(); // the statistics cache outlives the manager instance
        Fixtures.clearExistingProperties();
    }

    /**
     * Adding a non-persistent room raises the count of non-persistent rooms by one.
     */
    @Test
    public void testAddingNonPersistentRoomIncreasesCount()
    {
        // Setup test fixture.
        final MUCRoom room = new MUCRoom(service, ROOM_NAME);
        room.setPersistent(false);

        // Execute system under test.
        roomManager.add(room);

        // Verify result.
        assertEquals(1L, roomManager.getNonPersistentRoomCount(), "Adding a non-persistent room should raise the count of non-persistent rooms to one.");
    }

    /**
     * Removing a non-persistent room lowers the count of non-persistent rooms by one.
     */
    @Test
    public void testRemovingNonPersistentRoomDecreasesCount()
    {
        // Setup test fixture.
        final MUCRoom room = new MUCRoom(service, ROOM_NAME);
        room.setPersistent(false);
        roomManager.add(room);

        // Execute system under test.
        roomManager.remove(ROOM_NAME);

        // Verify result.
        assertEquals(0L, roomManager.getNonPersistentRoomCount(), "Removing the only non-persistent room should lower the count of non-persistent rooms to zero.");
    }

    /**
     * A persistent room is not counted as a non-persistent room.
     */
    @Test
    public void testAddingPersistentRoomDoesNotChangeCount()
    {
        // Setup test fixture.
        final MUCRoom room = new MUCRoom(service, ROOM_NAME);
        room.setPersistent(true);

        // Execute system under test.
        roomManager.add(room);

        // Verify result.
        assertEquals(0L, roomManager.getNonPersistentRoomCount(), "Adding a persistent room should not change the count of non-persistent rooms.");
    }
}
