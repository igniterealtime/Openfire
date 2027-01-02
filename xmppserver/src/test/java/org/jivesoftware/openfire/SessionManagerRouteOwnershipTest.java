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
import org.jivesoftware.openfire.cluster.NodeID;
import org.jivesoftware.openfire.event.SessionEventDispatcher;
import org.jivesoftware.openfire.event.SessionEventListener;
import org.jivesoftware.openfire.session.ClientSession;
import org.jivesoftware.openfire.session.LocalClientSession;
import org.jivesoftware.openfire.session.RemoteClientSession;
import org.jivesoftware.openfire.spi.BasicStreamIDFactory;
import org.jivesoftware.openfire.streammanagement.AnsweringStreamManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.quality.Strictness;
import org.xmpp.packet.JID;
import org.xmpp.packet.Presence;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Characterization tests for {@link SessionManager#removeSession(ClientSession, JID, boolean, boolean)} in the presence
 * of two sessions for the same full JID (as happens after a reconnect, or under a conflict-limit that tolerates
 * concurrent sessions).
 *
 * This complements {@code SessionManagerCloseListenerRouteOwnershipTest} (which covers the close-listener path, which
 * also drives removeSession, but not in isolation).
 *
 * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3318">OF-3318: SessionManager teardown ownership</a>
 * @see SessionManagerCloseListenerRouteOwnershipTest
 */
@ExtendWith(MockitoExtension.class)
public class SessionManagerRouteOwnershipTest
{
    private static final JID FULL_JID = new JID("johndoe", Fixtures.XMPP_DOMAIN, "resourcepart-used-for-testing", true);

    private SessionManager sessionManager;
    private RoutingTable routingTable;
    private ReentrantLock routeLock;
    private PacketRouter packetRouter;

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
        packetRouter = mock(PacketRouter.class, withSettings().strictness(Strictness.LENIENT));
        routeLock = new ReentrantLock();
        when(routingTable.getClientRouteLock(any(JID.class))).thenReturn(routeLock);

        // Wire the two collaborators SessionManager.initialize(...) pulls from the server, on top of the standard mock
        // server provided by the test fixtures.
        final XMPPServer server = Fixtures.mockXMPPServer();
        doReturn(routingTable).when(server).getRoutingTable();
        doReturn(packetRouter).when(server).getPacketRouter();

        //noinspection deprecation
        XMPPServer.setInstance(server);

        sessionManager = new SessionManager();
        sessionManager.initialize(server);
    }

    @AfterEach
    public void tearDown()
    {
        Fixtures.clearExistingProperties();
    }

    /**
     * A lenient mock client session that reports the given stream ID, the shared full JID, and an available presence.
     * <p>
     * Note: this is a plain {@link ClientSession} rather than a {@code LocalClientSession}. That is deliberate and
     * harmless here. {@code removeSession} only dereferences {@code localSessionManager} inside a
     * {@code session instanceof LocalClientSession} branch, so a plain {@code ClientSession} mock avoids needing to
     * stub that collaborator while leaving the route- and presence-handling paths under test fully exercised.
     */
    private ClientSession session(final String streamId)
    {
        final ClientSession session = mock(ClientSession.class, withSettings().strictness(Strictness.LENIENT));
        when(session.getStreamID()).thenReturn(BasicStreamIDFactory.createStreamID(streamId));
        when(session.getAddress()).thenReturn(FULL_JID);
        when(session.getPresence()).thenReturn(new Presence()); // default type == available
        return session;
    }

    /**
     * The core bug. Two sessions exist for the same full JID; the live session owns the route. When the stale session
     * is torn down, the live session's route must NOT be removed.
     */
    @Test
    public void tearingDownStaleSession_doesNotRemoveLiveRoute()
    {
        // Setup test fixture: live session owns the route; a stale session also exists for the same full JID.
        final ClientSession live = session("livestreamid");
        final ClientSession stale = session("stalestreamid");
        when(routingTable.getClientRoute(FULL_JID)).thenReturn(live);

        // Execute system under test: the stale session's connection closes and it is removed.
        sessionManager.removeSession(stale, FULL_JID, false, false);

        // Verify result: the live session's route must never be removed by the stale teardown.
        verify(routingTable, never()).removeClientRoute(FULL_JID);
    }

    /**
     * Companion assertion on presence: tearing down the stale session must not route an unavailable presence from the
     * full JID (which would mark the live session offline to its subscribers and server-side).
     */
    @Test
    public void tearingDownStaleSession_doesNotRouteUnavailableForLiveSession()
    {
        // Setup test fixture.
        final ClientSession live = session("livestreamid");
        final ClientSession stale = session("stalestreamid");
        when(routingTable.getClientRoute(FULL_JID)).thenReturn(live);

        // Execute system under test.
        sessionManager.removeSession(stale, FULL_JID, false, false);

        // Verify result: no unavailable presence for the shared full JID was routed.
        final ArgumentCaptor<Presence> routed = ArgumentCaptor.forClass(Presence.class);
        verify(packetRouter, atLeast(0)).route(routed.capture());

        final boolean routedUnavailableForJid = routed.getAllValues().stream()
            .map(p -> (Presence) p)
            .anyMatch(p -> Presence.Type.unavailable.equals(p.getType()) && FULL_JID.equals(p.getFrom()));
        assertFalse(routedUnavailableForJid, "Teardown of the stale session must not route an unavailable presence for the live session's full JID.");
    }

    /**
     * Guard against a no-op regression: tearing down the session that ACTUALLY owns the route must still remove that
     * route.
     */
    @Test
    public void tearingDownOwningSession_stillRemovesRoute()
    {
        // Setup test fixture: a single session that owns the route.
        final ClientSession owner = session("ownerstreamid");
        when(routingTable.getClientRoute(FULL_JID)).thenReturn(owner);
        when(routingTable.removeClientRoute(FULL_JID)).thenReturn(true);

        // Execute system under test
        sessionManager.removeSession(owner, FULL_JID, false, false);

        // Verify result: the owner's own route IS removed.
        verify(routingTable).removeClientRoute(FULL_JID);
    }

    /**
     * A session that replaces the one being torn down installs its route under the route lock. A teardown that waited
     * for that lock must not then remove the route of the replacement.
     */
    @Test
    public void teardownWaitingForRouteLock_doesNotRemoveRouteOfReplacement() throws Exception
    {
        // Setup test fixture.
        final ClientSession stale = session("stalestreamid");
        final ClientSession replacement = session("replacementstreamid");
        when(routingTable.getClientRoute(FULL_JID)).thenReturn(stale);
        when(routingTable.removeClientRoute(FULL_JID)).thenReturn(true);
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        routeLock.lock(); // Held as resource binding holds it while it replaces the stale session.
        try {
            // Execute system under test.
            final Future<?> teardown = executor.submit(() -> sessionManager.removeSession(stale, FULL_JID, false, false));
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!routeLock.hasQueuedThreads() && !teardown.isDone() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(routeLock.hasQueuedThreads(), "Expected the teardown to wait for the route lock that resource binding holds, so that the test checks the situation it means to check.");
            when(routingTable.getClientRoute(FULL_JID)).thenReturn(replacement); // The replacement installs its route.
            routeLock.unlock();
            teardown.get(5, TimeUnit.SECONDS);
        } finally {
            if (routeLock.isHeldByCurrentThread()) {
                routeLock.unlock();
            }
            executor.shutdownNow();
        }

        // Verify result.
        verify(routingTable, never().description("The teardown of a replaced session must not remove the route that its replacement installed while the teardown waited for the route lock.")).removeClientRoute(FULL_JID);
    }

    /**
     * A session that has been replaced for its full JID must not take the route back when it becomes unavailable (which
     * happens when its own unavailable presence is processed during its teardown).
     */
    @Test
    public void replacedSessionBecomingUnavailable_doesNotTakeRouteBack()
    {
        // Setup test fixture.
        final ClientSession replacement = session("replacementstreamid");
        final LocalClientSession replaced = localSession("replacedstreamid");
        when(routingTable.getClientRoute(FULL_JID)).thenReturn(replacement);

        // Execute system under test.
        sessionManager.sessionUnavailable(replaced);

        // Verify result.
        verify(routingTable, never().description("A replaced session that becomes unavailable must not overwrite the route of the session that replaced it.")).addClientRoute(any(JID.class), any(LocalClientSession.class));
    }

    /**
     * Guard against a no-op regression: the session that owns the route still updates it when it becomes unavailable.
     */
    @Test
    public void owningSessionBecomingUnavailable_stillUpdatesRoute()
    {
        // Setup test fixture.
        final LocalClientSession owner = localSession("ownerstreamid");
        when(routingTable.getClientRoute(FULL_JID)).thenReturn(owner);

        // Execute system under test.
        sessionManager.sessionUnavailable(owner);

        // Verify result.
        verify(routingTable, times(1).description("The session that owns the route must update it when it becomes unavailable.")).addClientRoute(FULL_JID, owner);
    }

    /**
     * A session on this node that was replaced by a session on another cluster node must leave the route alone, without
     * asking that other node for the stream ID of its session while the route lock is held.
     */
    @Test
    public void tearingDownLocalSessionReplacedOnOtherNode_doesNotAskOtherNode()
    {
        // Setup test fixture.
        final LocalClientSession replaced = localSession("replacedstreamid");
        when(replaced.getPresence()).thenReturn(new Presence());
        final RemoteClientSession replacement = replacementOnOtherNode();

        // Execute system under test.
        sessionManager.removeSession(replaced, FULL_JID, false, false);

        // Verify result.
        verify(routingTable, never().description("The teardown of a session that was replaced on another cluster node must not remove the route of its replacement.")).removeClientRoute(any());
        verify(replacement, never().description("Whether a session on this node owns the route must be decided without a call to another cluster node.")).getStreamID();
    }

    /**
     * A session on this node that was replaced by a session on another cluster node must not take the route back when it
     * becomes unavailable, and must establish that without asking that other node.
     */
    @Test
    public void localSessionReplacedOnOtherNodeBecomingUnavailable_doesNotAskOtherNode()
    {
        // Setup test fixture.
        final LocalClientSession replaced = localSession("replacedstreamid");
        final RemoteClientSession replacement = replacementOnOtherNode();

        // Execute system under test.
        sessionManager.sessionUnavailable(replaced);

        // Verify result.
        verify(routingTable, never().description("A session that was replaced on another cluster node must not overwrite the route of its replacement when it becomes unavailable.")).addClientRoute(any(), any());
        verify(replacement, never().description("Whether a session on this node that becomes unavailable owns the route must be decided without a call to another cluster node.")).getStreamID();
    }

    /**
     * Ending a detached session, for an address of which the route leads to a session on another cluster node, must not
     * tell contacts that the user went offline, and must establish that without asking that other node.
     */
    @Test
    public void endingDetachedSessionReplacedOnOtherNode_doesNotAskOtherNode()
    {
        // Setup test fixture.
        final LocalClientSession replaced = localSession("replacedstreamid");
        when(replaced.getPresence()).thenReturn(new Presence());
        final AnsweringStreamManager streamManager = mock(AnsweringStreamManager.class);
        when(replaced.getStreamManager()).thenReturn(streamManager);
        when(routingTable.hasClientRoute(FULL_JID)).thenReturn(true);
        final RemoteClientSession replacement = replacementOnOtherNode();
        sessionManager.addDetached(replaced);

        // Execute system under test.
        sessionManager.terminateDetached(replaced);

        // Verify result.
        verify(streamManager, times(1).description("The detached session must be ended, which handles the stanzas that its client did not acknowledge.")).onClose(any(), any());
        verify(packetRouter, never().description("Contacts must not be told that the user went offline when a session that was replaced on another cluster node ends.")).route(any(Presence.class));
        verify(routingTable, never().description("Ending a detached session that was replaced on another cluster node must not remove the route of its replacement.")).removeClientRoute(any());
        verify(replacement, never().description("Whether a detached session owns the route must be decided without a call to another cluster node.")).getStreamID();
    }

    /**
     * A lenient mock session on another cluster node, to which the route of the shared full JID leads.
     */
    private RemoteClientSession replacementOnOtherNode()
    {
        final RemoteClientSession replacement = mock(RemoteClientSession.class, withSettings().strictness(Strictness.LENIENT));
        when(replacement.getAddress()).thenReturn(FULL_JID);
        when(replacement.getNodeID()).thenReturn(NodeID.getInstance("other-node".getBytes(StandardCharsets.UTF_8)));
        when(routingTable.getClientRoute(FULL_JID)).thenReturn(replacement);
        return replacement;
    }

    /**
     * A lenient mock local client session that reports the given stream ID and the shared full JID.
     */
    private LocalClientSession localSession(final String streamId)
    {
        final LocalClientSession session = mock(LocalClientSession.class, withSettings().strictness(Strictness.LENIENT));
        when(session.getStreamID()).thenReturn(BasicStreamIDFactory.createStreamID(streamId));
        when(session.getAddress()).thenReturn(FULL_JID);
        return session;
    }

    /**
     * Sanity: the two sessions are genuinely distinct instances with distinct stream IDs, so the scenario under test is
     * the real two-session overlap and not an artefact of mock reuse.
     */
    @Test
    public void preconditions_sessionsAreDistinct()
    {
        final ClientSession live = session("livestreamid");
        final ClientSession stale = session("stalestreamid");
        assertNotEquals(live, stale, "Sanity check failed: the sessions used for testing are expected to be non-equal instances (but they are equal). This will cause the outcome of other tests in this suite to be unreliable.");
        assertNotEquals(live.getStreamID(), stale.getStreamID(), "Sanity check failed: the stream IDs of the sessions used for testing are expected to be non-equal instances (but they are equal). This will cause the outcome of other tests in this suite to be unreliable.");
    }

    /**
     * Removing a session by its address, when the route points to a session on a cluster node that has left the
     * cluster, must remove that route without asking the departed node for the session's stream ID. Asking for it
     * removes the session again, which recursed until the stack overflowed (OF-3517).
     */
    @Test
    public void removingRemoteSessionOfDepartedNodeByAddress_removesRouteWithoutRecursion()
    {
        // Setup test fixture.
        // The route points to a remote session. Like RemoteSession#doSynchronousClusterTask for a node that left the
        // cluster, asking that session for its stream ID removes the session by its address.
        final RemoteClientSession remote = departedRemoteSession();
        final AtomicBoolean routed = new AtomicBoolean(true);
        when(routingTable.getClientRoute(FULL_JID)).thenAnswer(invocation -> routed.get() ? remote : null);
        when(routingTable.removeClientRoute(FULL_JID)).thenAnswer(invocation -> routed.getAndSet(false));

        // Execute system under test.
        final boolean result = sessionManager.removeSession(null, FULL_JID, false, false);

        // Verify result.
        assertTrue(result, "Expected the session on the departed cluster node to be removed.");
        verify(routingTable, times(1).description("Expected the route to the session on the departed cluster node to be removed once.")).removeClientRoute(FULL_JID);
        verify(remote, never().description("Expected the departed cluster node not to be asked for the stream ID of the session that is removed.")).getStreamID();
    }

    /**
     * Removing the session of a departed cluster node by its address must not change the count of this node's client
     * connections, which never included that session (OF-3517).
     */
    @Test
    public void removingRemoteSessionOfDepartedNodeByAddress_doesNotChangeLocalConnectionCount()
    {
        // Setup test fixture.
        final RemoteClientSession remote = departedRemoteSession();
        when(routingTable.getClientRoute(FULL_JID)).thenReturn(remote);
        when(routingTable.removeClientRoute(FULL_JID)).thenReturn(true);
        final int before = sessionManager.getConnectionsCount(true);

        // Execute system under test.
        final boolean result = sessionManager.removeSession(null, FULL_JID, false, false);

        // Verify result.
        assertTrue(result, "Expected the session on the departed cluster node to be removed.");
        assertEquals(before, sessionManager.getConnectionsCount(true), "Expected the count of this node's client connections not to change when a session of another cluster node is removed.");
    }

    /**
     * Removing a local session that owns its route must lower the count of this node's client connections by one
     * (OF-3517).
     */
    @Test
    public void removingOwningLocalSession_lowersLocalConnectionCount()
    {
        // Setup test fixture.
        final ClientSession local = session("localstreamid");
        when(routingTable.getClientRoute(FULL_JID)).thenReturn(local);
        when(routingTable.removeClientRoute(FULL_JID)).thenReturn(true);
        final int before = sessionManager.getConnectionsCount(true);

        // Execute system under test.
        final boolean result = sessionManager.removeSession(local, FULL_JID, false, false);

        // Verify result.
        assertTrue(result, "Expected the local session that owns the route to be removed.");
        assertEquals(before - 1, sessionManager.getConnectionsCount(true), "Expected the count of this node's client connections to drop by one when a session of this node is removed.");
    }

    /**
     * Removing a session by its address must leave the address alone when the session was looked up as a remote
     * session, but the route points to a local session by the time ownership is checked: the client has bound to this
     * node since. The route stays, no unavailable presence is sent for it, and no session is reported destroyed
     * (OF-3517).
     */
    @Test
    public void removingRemoteSessionByAddress_whenRouteMovedToLocalSession_leavesLocalSessionAlone()
    {
        // Setup test fixture.
        // The lookup by address finds a remote session on a departed node; the next read of the route finds a local one.
        final RemoteClientSession remote = departedRemoteSession();
        final ClientSession local = session("localstreamid");
        when(routingTable.getClientRoute(FULL_JID)).thenReturn(remote, local);
        final SessionEventListener listener = mock(SessionEventListener.class);
        SessionEventDispatcher.addListener(listener);

        // Execute system under test.
        final boolean result;
        try {
            result = sessionManager.removeSession(null, FULL_JID, false, true); // as SessionManager#leftCluster does
        } finally {
            SessionEventDispatcher.removeListener(listener);
        }

        // Verify result.
        assertFalse(result, "Expected nothing to be removed for an address that has been bound to a local session since the lookup.");
        verify(routingTable, never().description("Expected the route of the session that bound to this node not to be removed.")).removeClientRoute(any());
        verify(packetRouter, never().description("Expected no unavailable presence to be sent for the session that bound to this node.")).route(any(Presence.class));
        verify(listener, never().description("Expected no session to be reported destroyed, as that lets listeners ask the departed node for the stream ID.")).sessionDestroyed(any());
        verify(remote, never().description("Expected the departed cluster node not to be asked for the stream ID of the session that is removed.")).getStreamID();
    }

    /**
     * Removing a session by its address must leave the address alone when the session was looked up as a remote
     * session, but the route points to a remote session on another cluster node by the time ownership is checked: the
     * client has bound to that node since. The route stays, and the new session is not asked for its stream ID either
     * (OF-3318, OF-3517).
     */
    @Test
    public void removingRemoteSessionByAddress_whenRouteMovedToOtherNode_leavesThatSessionAlone()
    {
        // Setup test fixture.
        // The lookup by address finds a remote session on a departed node; the next read of the route finds a session
        // that the client has since bound on another cluster node.
        final RemoteClientSession departed = departedRemoteSession();
        final RemoteClientSession rebound = mock(RemoteClientSession.class, withSettings().strictness(Strictness.LENIENT));
        when(rebound.getAddress()).thenReturn(FULL_JID);
        when(rebound.getNodeID()).thenReturn(NodeID.getInstance("other-node".getBytes(StandardCharsets.UTF_8)));
        when(routingTable.getClientRoute(FULL_JID)).thenReturn(departed, rebound);
        when(routingTable.removeClientRoute(FULL_JID)).thenReturn(true);
        final SessionEventListener listener = mock(SessionEventListener.class);
        SessionEventDispatcher.addListener(listener);

        // Execute system under test.
        final boolean result;
        try {
            result = sessionManager.removeSession(null, FULL_JID, false, true); // as SessionManager#leftCluster does
        } finally {
            SessionEventDispatcher.removeListener(listener);
        }

        // Verify result.
        assertFalse(result, "Expected nothing to be removed for an address that has been bound on another cluster node since the lookup.");
        verify(routingTable, never().description("Expected the route of the session that bound on another cluster node not to be removed.")).removeClientRoute(any());
        verify(packetRouter, never().description("Expected no unavailable presence to be sent for the session that bound on another cluster node.")).route(any(Presence.class));
        verify(listener, never().description("Expected no session to be reported destroyed for the session that bound on another cluster node.")).sessionDestroyed(any());
        verify(departed, never().description("Expected the departed cluster node not to be asked for the stream ID of the session that is removed.")).getStreamID();
    }

    /**
     * Removing a session by its address must remove the route when the session that was looked up and the session that
     * the route points to are separate objects for the same departed cluster node, as every lookup of a route creates a
     * new remote session object (OF-3517).
     */
    @Test
    public void removingRemoteSessionByAddress_whenRouteLookedUpAsSeparateSessionOfSameDepartedNode_removesRoute()
    {
        // Setup test fixture.
        // Two lookups of the same route give two separate session objects for the same cluster node.
        final RemoteClientSession first = departedRemoteSession();
        final RemoteClientSession second = departedRemoteSession();
        when(routingTable.getClientRoute(FULL_JID)).thenReturn(first, second);
        when(routingTable.removeClientRoute(FULL_JID)).thenReturn(true);

        // Execute system under test.
        final boolean result = sessionManager.removeSession(null, FULL_JID, false, false);

        // Verify result.
        assertTrue(result, "Expected the session on the departed cluster node to be removed, even though each lookup of its route gave a separate session object.");
        verify(routingTable, times(1).description("Expected the route to the session on the departed cluster node to be removed once.")).removeClientRoute(FULL_JID);
    }

    /**
     * A remote session that a caller passes in, rather than one looked up by address, must still be compared by stream
     * ID: when another session owns the route, that route must not be removed (OF-3318, OF-3517).
     */
    @Test
    public void tearingDownPassedInStaleRemoteSession_doesNotRemoveLiveRoute()
    {
        // Setup test fixture.
        final RemoteClientSession stale = mock(RemoteClientSession.class, withSettings().strictness(Strictness.LENIENT));
        when(stale.getStreamID()).thenReturn(BasicStreamIDFactory.createStreamID("stalestreamid"));
        when(stale.getAddress()).thenReturn(FULL_JID);
        when(stale.getPresence()).thenReturn(new Presence());
        final RemoteClientSession live = mock(RemoteClientSession.class, withSettings().strictness(Strictness.LENIENT));
        when(live.getStreamID()).thenReturn(BasicStreamIDFactory.createStreamID("livestreamid"));
        when(live.getAddress()).thenReturn(FULL_JID);
        when(routingTable.getClientRoute(FULL_JID)).thenReturn(live);

        // Execute system under test.
        sessionManager.removeSession(stale, FULL_JID, false, false);

        // Verify result.
        verify(routingTable, never().description("Expected the route of the live remote session not to be removed when a stale remote session is torn down.")).removeClientRoute(any());
    }

    /**
     * A lenient mock of a remote session on a cluster node that has left the cluster: asking it for its stream ID
     * removes the session by its address, as RemoteSession#doSynchronousClusterTask does for such a node.
     */
    private RemoteClientSession departedRemoteSession()
    {
        final RemoteClientSession remote = mock(RemoteClientSession.class, withSettings().strictness(Strictness.LENIENT));
        when(remote.getAddress()).thenReturn(FULL_JID);
        when(remote.getNodeID()).thenReturn(NodeID.getInstance("departed-node".getBytes(StandardCharsets.UTF_8)));
        when(remote.getPresence()).thenReturn(new Presence(Presence.Type.unavailable));
        when(remote.getStreamID()).thenAnswer(invocation -> {
            sessionManager.removeSession(null, FULL_JID, false, false);
            return null;
        });
        return remote;
    }
}
