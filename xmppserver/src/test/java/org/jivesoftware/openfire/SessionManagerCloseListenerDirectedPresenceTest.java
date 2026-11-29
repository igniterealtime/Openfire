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
package org.jivesoftware.openfire;

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.handler.PresenceUpdateHandler;
import org.jivesoftware.openfire.session.LocalClientSession;
import org.jivesoftware.openfire.spi.BasicStreamIDFactory;
import org.jivesoftware.openfire.streammanagement.StreamManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Presence;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CompletableFuture;

import static org.mockito.Mockito.*;

/**
 * Verifies that the client {@code ConnectionCloseListener} and {@link SessionManager#terminateDetached(org.jivesoftware.openfire.session.LocalSession)}
 * have the directed presences of a session that ends cleaned up, also when no unavailable presence is routed for it.
 *
 * A session that was available and then became unavailable is not made unavailable again when it ends. Such a session
 * can have sent directed presences after it became unavailable (RFC 6121 § 4.6). The entities that received those are
 * to be sent an unavailable presence when the session ends, and the directed presences are not to be tracked any longer
 * (or they would be tracked until the server is restarted).
 */
public class SessionManagerCloseListenerDirectedPresenceTest
{
    private static final JID FULL_JID = new JID("johndoe", Fixtures.XMPP_DOMAIN, "resourcepart-used-for-testing", true);

    private SessionManager sessionManager;
    private RoutingTable routingTable;
    private PacketRouter packetRouter;
    private PresenceUpdateHandler presenceUpdateHandler;

    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @BeforeEach
    public void setUp()
    {
        routingTable = mock(RoutingTable.class, withSettings().lenient());
        packetRouter = mock(PacketRouter.class, withSettings().lenient());
        presenceUpdateHandler = mock(PresenceUpdateHandler.class, withSettings().lenient());

        final XMPPServer server = Fixtures.mockXMPPServer();
        doReturn(routingTable).when(server).getRoutingTable();
        doReturn(packetRouter).when(server).getPacketRouter();
        doReturn(presenceUpdateHandler).when(server).getPresenceUpdateHandler();

        //noinspection deprecation
        XMPPServer.setInstance(server);

        sessionManager = new SessionManager();
        sessionManager.initialize(server);
    }

    @AfterEach
    public void tearDown()
    {
        Fixtures.clearExistingProperties();
        //noinspection deprecation
        XMPPServer.setInstance(null);
    }

    /**
     * Verifies that the directed presences of a session that was available, and then became unavailable, are cleaned up
     * when its connection closes, without another unavailable presence being routed for that session.
     */
    @Test
    public void directedPresencesAreCleanedUpWhenSessionThatBecameUnavailableCloses() throws Exception
    {
        // Setup test fixture.
        final LocalClientSession session = session("test-stream-id", new Presence(Presence.Type.unavailable), true);
        doReturn(session).when(routingTable).getClientRoute(FULL_JID);
        doReturn(true).when(routingTable).hasClientRoute(FULL_JID);

        // Execute system under test.
        fireConnectionClose(session);

        // Verify result.
        verify(presenceUpdateHandler, times(1).description("The directed presences of a session that closes while it is unavailable must be cleaned up.")).broadcastUnavailableForDirectedPresences(FULL_JID);
        verify(packetRouter, never().description("No unavailable presence must be routed for a session that already became unavailable.")).route(any(Presence.class));
    }

    /**
     * Verifies that an unavailable presence is routed for a session that is available when its connection closes.
     * Processing that presence cleans up the directed presences of the session, which therefore need not be cleaned up
     * separately.
     */
    @Test
    public void unavailablePresenceIsRoutedWhenAvailableSessionCloses() throws Exception
    {
        // Setup test fixture.
        final LocalClientSession session = session("test-stream-id", new Presence(), true);
        doReturn(session).when(routingTable).getClientRoute(FULL_JID);
        doReturn(true).when(routingTable).hasClientRoute(FULL_JID);

        // Execute system under test.
        fireConnectionClose(session);

        // Verify result.
        verify(packetRouter, atLeastOnce().description("An unavailable presence must be routed for a session that closes while it is available.")).route((Presence) argThat(p ->
            p instanceof Presence
                && Presence.Type.unavailable.equals(((Presence) p).getType())
                && FULL_JID.equals(((Presence) p).getFrom())));
        verify(presenceUpdateHandler, never().description("Directed presences need not be cleaned up separately when an unavailable presence is routed for the session.")).broadcastUnavailableForDirectedPresences(any(JID.class));
    }

    /**
     * Verifies that the directed presences that are tracked for a full JID are left alone when a stale session closes
     * that was replaced by another session for the same full JID (OF-3318): they can have been sent by the session that
     * replaced it.
     */
    @Test
    public void directedPresencesAreNotCleanedUpWhenReplacedSessionCloses() throws Exception
    {
        // Setup test fixture.
        final LocalClientSession stale = session("stale-stream-id", new Presence(Presence.Type.unavailable), true);
        final LocalClientSession live = session("live-stream-id", new Presence(Presence.Type.unavailable), true);
        doReturn(live).when(routingTable).getClientRoute(FULL_JID);
        doReturn(true).when(routingTable).hasClientRoute(FULL_JID);

        // Execute system under test.
        fireConnectionClose(stale);

        // Verify result.
        verify(presenceUpdateHandler, never().description("The directed presences of the session that replaced the closing session must not be cleaned up.")).broadcastUnavailableForDirectedPresences(any(JID.class));
    }

    /**
     * Verifies that the directed presences of a detached session that was available, and then became unavailable, are
     * cleaned up when that session is ended without being resumed, without another unavailable presence being routed
     * for that session.
     */
    @Test
    public void directedPresencesAreCleanedUpWhenDetachedSessionThatBecameUnavailableIsEnded() throws Exception
    {
        // Setup test fixture.
        final LocalClientSession session = session("test-stream-id", new Presence(Presence.Type.unavailable), true);
        doReturn(true).when(session).isDetached();
        doReturn(session).when(routingTable).getClientRoute(FULL_JID);
        doReturn(true).when(routingTable).hasClientRoute(FULL_JID);
        sessionManager.addDetached(session);

        // Execute system under test.
        sessionManager.terminateDetached(session);

        // Verify result.
        verify(presenceUpdateHandler, times(1).description("The directed presences of a detached session that is ended while it is unavailable must be cleaned up.")).broadcastUnavailableForDirectedPresences(FULL_JID);
        verify(packetRouter, never().description("No unavailable presence must be routed for a session that already became unavailable.")).route(any(Presence.class));
    }

    /**
     * A mock of a client session for the full JID of the test fixture, that is not detached and that does not have
     * Stream Management resumption enabled, so that the close listener ends the session rather than detaching it.
     *
     * @param streamId The stream ID of the session
     * @param presence The most recent presence of the session
     * @param wasAvailable Whether the session was available at any point
     */
    private static LocalClientSession session(final String streamId, final Presence presence, final boolean wasAvailable)
    {
        final LocalClientSession session = mock(LocalClientSession.class, withSettings().lenient());
        doReturn(BasicStreamIDFactory.createStreamID(streamId)).when(session).getStreamID();
        doReturn(FULL_JID).when(session).getAddress();
        doReturn(presence).when(session).getPresence();
        doReturn(wasAvailable).when(session).wasAvailable();
        doReturn(false).when(session).isDetached();

        final StreamManager streamManager = mock(StreamManager.class, withSettings().lenient());
        doReturn(false).when(streamManager).getResume();
        doReturn(streamManager).when(session).getStreamManager();
        return session;
    }

    /**
     * Reflectively invoke the private client close listener for the given session. Any returned future is joined so that
     * assertions observe a settled state.
     */
    private void fireConnectionClose(final LocalClientSession session) throws Exception
    {
        final Field listenerField = SessionManager.class.getDeclaredField("clientSessionListener");
        listenerField.setAccessible(true);
        final Object listener = listenerField.get(sessionManager);

        final Method method = listener.getClass().getDeclaredMethod("onConnectionClosing", Object.class);
        method.setAccessible(true);

        final Object result = method.invoke(listener, session);
        if (result instanceof CompletableFuture) {
            ((CompletableFuture<?>) result).join();
        }
    }
}
