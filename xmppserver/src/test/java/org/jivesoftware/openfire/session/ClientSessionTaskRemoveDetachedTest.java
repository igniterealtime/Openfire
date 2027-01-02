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
package org.jivesoftware.openfire.session;

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.RoutingTable;
import org.jivesoftware.openfire.SessionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.quality.Strictness;
import org.xmpp.packet.JID;

import static org.mockito.Mockito.*;

/**
 * Verifies that a request from another cluster node to end a detached client session ends the detached session of this
 * node for that address, also when the route of that address leads to a session on another cluster node (OF-3543).
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class ClientSessionTaskRemoveDetachedTest
{
    private static final JID FULL_JID = new JID("johndoe", Fixtures.XMPP_DOMAIN, "test-resource", true);

    private RoutingTable routingTable;
    private SessionManager sessionManager;

    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @BeforeEach
    public void setUp()
    {
        routingTable = mock(RoutingTable.class, withSettings().strictness(Strictness.LENIENT));
        sessionManager = mock(SessionManager.class, withSettings().strictness(Strictness.LENIENT));
        final XMPPServer server = Fixtures.mockXMPPServer();
        doReturn(routingTable).when(server).getRoutingTable();
        doReturn(sessionManager).when(server).getSessionManager();
        //noinspection deprecation
        XMPPServer.setInstance(server);
    }

    @AfterEach
    public void tearDown()
    {
        Fixtures.clearExistingProperties();
        //noinspection deprecation
        XMPPServer.setInstance(null);
    }

    /**
     * Verifies that the detached session of this node is ended when the route of its address leads to a session on
     * another cluster node, as after the client bound the same resource there.
     */
    @Test
    void detachedSessionIsEndedWhenRouteLeadsToOtherNode()
    {
        // Setup test fixture.
        final LocalClientSession detached = mock(LocalClientSession.class, withSettings().strictness(Strictness.LENIENT));
        doReturn(FULL_JID).when(detached).getAddress();
        doReturn(detached).when(sessionManager).getDetachedClientSession(FULL_JID);
        doReturn(mock(RemoteClientSession.class)).when(routingTable).getClientRoute(FULL_JID);

        // Execute system under test.
        new ClientSessionTask(FULL_JID, RemoteSessionTask.Operation.removeDetached).run();

        // Verify result.
        verify(sessionManager, times(1).description("The detached session of this node must be ended, also when the route of its address leads to another cluster node.")).terminateDetached(detached);
    }

    /**
     * Verifies that nothing is ended when this node has no detached session for the address, even when the routing
     * table holds a session for it.
     */
    @Test
    void nothingIsEndedWithoutDetachedSession()
    {
        // Setup test fixture.
        doReturn(null).when(sessionManager).getDetachedClientSession(FULL_JID);
        doReturn(mock(LocalClientSession.class)).when(routingTable).getClientRoute(FULL_JID);

        // Execute system under test.
        new ClientSessionTask(FULL_JID, RemoteSessionTask.Operation.removeDetached).run();

        // Verify result.
        verify(sessionManager, never().description("No session must be ended when this node has no detached session for the address.")).terminateDetached(any());
    }
}
