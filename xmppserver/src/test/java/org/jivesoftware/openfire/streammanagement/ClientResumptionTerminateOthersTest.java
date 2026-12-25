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
package org.jivesoftware.openfire.streammanagement;

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.RoutingTable;
import org.jivesoftware.openfire.SessionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.auth.AuthToken;
import org.jivesoftware.openfire.session.ClientSession;
import org.jivesoftware.openfire.session.LocalClientSession;
import org.jivesoftware.util.cache.CacheFactory;
import org.jivesoftware.util.cache.ClusterTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.quality.Strictness;
import org.xmpp.packet.JID;
import org.xmpp.packet.PacketError;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.*;

/**
 * Verifies that a client that tries to resume, on this cluster node, a session that lives on another cluster node gets
 * that session ended only once it has bound a resource or closed (OF-2753, OF-3543).
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class ClientResumptionTerminateOthersTest
{
    private static final JID FULL_JID = new JID("johndoe", Fixtures.XMPP_DOMAIN, "test-resource", true);
    private static final String PREVID = Base64.getEncoder().encodeToString("test-resource\0test-stream-id".getBytes(StandardCharsets.UTF_8));

    private RoutingTable routingTable;
    private SessionManager sessionManager;
    private LocalClientSession session;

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

        final AuthToken authToken = mock(AuthToken.class, withSettings().strictness(Strictness.LENIENT));
        doReturn(FULL_JID.getNode()).when(authToken).getUsername();
        doReturn(false).when(authToken).isAnonymous();
        session = mock(LocalClientSession.class, withSettings().strictness(Strictness.LENIENT));
        doReturn(authToken).when(session).getAuthToken();
        doReturn(Fixtures.XMPP_DOMAIN).when(session).getServerName();
    }

    @AfterEach
    public void tearDown()
    {
        Fixtures.clearExistingProperties();
        //noinspection deprecation
        XMPPServer.setInstance(null);
    }

    /**
     * Verifies that a resume request for a session on another cluster node is refused, and that ending that session is
     * deferred rather than requested at once, so that a session that the client binds next is not given its presence.
     */
    @Test
    void sessionOnOtherNodeIsEndedOnlyAfterBind()
    {
        // Setup test fixture.
        doReturn(mock(ClientSession.class)).when(routingTable).getClientRoute(FULL_JID);

        try (final MockedStatic<CacheFactory> cacheFactory = mockStatic(CacheFactory.class)) {
            // Execute system under test.
            final ResumeRequestValidationResult<LocalClientSession> result = new ClientResumption(session).locate(PREVID);

            // Verify result.
            assertFalse(result.isSuccess(), "A session on another cluster node must not be resumed on this node.");
            assertEquals(PacketError.Condition.unexpected_request, result.getFailureCondition(), "The condition for a session on another cluster node is expected to be 'unexpected-request'.");
            verify(sessionManager, times(1).description("Ending the session on the other cluster node must be deferred until the client has bound a resource or closed.")).deferTerminationOfDetachedSessions(session, FULL_JID);
            cacheFactory.verify(() -> CacheFactory.doClusterTask(any(ClusterTask.class)), never().description("Ending the session on the other cluster node must not be requested before the client has bound a resource or closed."));
        }
    }

    /**
     * Verifies that a resume request for a session that has no route is refused, and that ending a detached session for
     * that address elsewhere in the cluster is deferred rather than requested at once.
     */
    @Test
    void sessionWithoutRouteIsEndedElsewhereOnlyAfterBind()
    {
        // Setup test fixture.
        doReturn(null).when(routingTable).getClientRoute(FULL_JID);

        try (final MockedStatic<CacheFactory> cacheFactory = mockStatic(CacheFactory.class)) {
            // Execute system under test.
            final ResumeRequestValidationResult<LocalClientSession> result = new ClientResumption(session).locate(PREVID);

            // Verify result.
            assertFalse(result.isSuccess(), "A session without a route must not be resumed.");
            assertEquals(PacketError.Condition.item_not_found, result.getFailureCondition(), "The condition for a session without a route is expected to be 'item-not-found'.");
            verify(sessionManager, times(1).description("Ending a detached session elsewhere in the cluster must be deferred until the client has bound a resource or closed.")).deferTerminationOfDetachedSessions(session, FULL_JID);
            cacheFactory.verify(() -> CacheFactory.doClusterTask(any(ClusterTask.class)), never().description("Ending a detached session elsewhere in the cluster must not be requested before the client has bound a resource or closed."));
        }
    }
}
