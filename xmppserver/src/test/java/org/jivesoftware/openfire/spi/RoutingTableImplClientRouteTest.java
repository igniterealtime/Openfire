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
package org.jivesoftware.openfire.spi;

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.Connection;
import org.jivesoftware.openfire.RemotePacketRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.cluster.ClusterManager;
import org.jivesoftware.openfire.cluster.NodeID;
import org.jivesoftware.openfire.session.ClientSession;
import org.jivesoftware.openfire.session.LocalClientSession;
import org.jivesoftware.openfire.session.RemoteSessionLocator;
import org.jivesoftware.util.cache.Cache;
import org.jivesoftware.util.cache.CacheFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.quality.Strictness;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Presence;

import java.time.Duration;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * Tests for the client session that {@link RoutingTableImpl#getClientRoute(JID)} returns when the local routing table
 * holds a closed session for the address.
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class RoutingTableImplClientRouteTest
{
    private static final JID ADDRESS = new JID("johndoe", Fixtures.XMPP_DOMAIN, "Spark", true);
    private static final NodeID THIS_NODE = NodeID.getInstance(new byte[] {1});
    private static final NodeID OTHER_NODE = NodeID.getInstance(new byte[] {2});

    private XMPPServer server;
    private RoutingTableImpl routingTable;
    private RemoteSessionLocator locator;
    private Cache<String, ClientRoute> usersCache;
    private Cache<String, HashSet<String>> usersSessionsCache;

    /**
     * Prepares an Openfire home, without a database, and the caches.
     */
    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        CacheFactory.initialize();
    }

    /**
     * Creates a routing table for a cluster node, with empty caches and a mock locator of sessions on other nodes.
     */
    @BeforeEach
    public void setUp()
    {
        usersCache = CacheFactory.createCache(RoutingTableImpl.C2S_CACHE_NAME);
        usersCache.clear();
        usersSessionsCache = CacheFactory.createCache(RoutingTableImpl.C2S_SESSION_NAME);
        usersSessionsCache.clear();

        locator = mock(RemoteSessionLocator.class, withSettings().strictness(Strictness.LENIENT));
        server = Fixtures.mockXMPPServer();
        doReturn(THIS_NODE).when(server).getNodeID();
        doReturn(locator).when(server).getRemoteSessionLocator();

        routingTable = new RoutingTableImpl();
        routingTable.initialize(server);
    }

    /**
     * Removes the routing table as a cluster listener, and clears the cache and properties that the test used.
     */
    @AfterEach
    public void tearDown()
    {
        ClusterManager.removeListener(routingTable);
        usersCache.clear();
        Fixtures.clearExistingProperties();
    }

    /**
     * Returns a mock of a local session for {@link #ADDRESS} that has a connection, closed or not.
     *
     * @param closed whether the session is closed.
     * @return the session.
     */
    private LocalClientSession localSession(final boolean closed)
    {
        final LocalClientSession session = mock(LocalClientSession.class, withSettings().strictness(Strictness.LENIENT));
        doReturn(ADDRESS).when(session).getAddress();
        doReturn(new Presence()).when(session).getPresence();
        doReturn(closed).when(session).isClosed();
        doReturn(new BasicStreamIDFactory().createStreamID()).when(session).getStreamID();
        doReturn(mock(Connection.class)).when(session).getConnection();
        return session;
    }

    /**
     * Returns a mock of a local session for {@link #ADDRESS} that is detached to be resumed (XEP-0198): it has no
     * connection, and is not closed.
     *
     * @return the session.
     */
    private LocalClientSession detachedSession()
    {
        final LocalClientSession session = localSession(false);
        doReturn(null).when(session).getConnection();
        return session;
    }

    /**
     * A detached session whose route has moved to another cluster node must not be returned: the session that replaced
     * it on that node must be returned instead, and the leftover entry in the local routing table must be removed.
     */
    @Test
    public void detachedSessionReplacedOnOtherNode_routeLeadsToOtherNode()
    {
        // Setup test fixture.
        final LocalClientSession replaced = detachedSession();
        routingTable.addClientRoute(ADDRESS, replaced);
        usersCache.put(ADDRESS.toFullJID(), new ClientRoute(OTHER_NODE, true)); // The replacement on the other node took over the route.
        final ClientSession replacement = mock(ClientSession.class);
        doReturn(replacement).when(locator).getClientSession(OTHER_NODE.toByteArray(), ADDRESS);

        // Execute system under test.
        final ClientSession result = routingTable.getClientRoute(ADDRESS);

        // Verify result.
        assertSame(replacement, result, "The session on the cluster node that now holds the route must be returned, not the detached session that it replaced.");
        assertFalse(routingTable.isLocalRoute(ADDRESS), "The local routing table must no longer hold the detached session that was replaced on another cluster node.");
    }

    /**
     * A detached session that still holds the route must be returned, and must keep its local route, so that stanzas are
     * kept for it and it can be resumed.
     */
    @Test
    public void detachedSessionStillOwningRoute_isReturnedAndKept()
    {
        // Setup test fixture.
        final LocalClientSession detached = detachedSession();
        routingTable.addClientRoute(ADDRESS, detached);

        // Execute system under test.
        final ClientSession result = routingTable.getClientRoute(ADDRESS);

        // Verify result.
        assertSame(detached, result, "A detached session whose route still leads to this cluster node must be returned.");
        assertTrue(routingTable.isLocalRoute(ADDRESS), "The local route of a detached session that still holds the route must be kept.");
    }

    /**
     * A stanza for an address of which the route has moved to another cluster node must be sent to that node, not to the
     * session that the local routing table still holds for the address, such as a detached session that was replaced.
     */
    @Test
    public void stanzaForSessionReplacedOnOtherNode_isSentToOtherNode()
    {
        // Setup test fixture.
        final LocalClientSession replaced = detachedSession();
        routingTable.addClientRoute(ADDRESS, replaced);
        usersCache.put(ADDRESS.toFullJID(), new ClientRoute(OTHER_NODE, true));
        final RemotePacketRouter remotePacketRouter = mock(RemotePacketRouter.class);
        doReturn(true).when(remotePacketRouter).routePacket(any(), any(), any());
        routingTable.setRemotePacketRouter(remotePacketRouter);
        final IQ stanza = new IQ(IQ.Type.get);
        stanza.setTo(ADDRESS);

        // Execute system under test.
        routingTable.routePacket(ADDRESS, stanza);

        // Verify result.
        verify(remotePacketRouter, times(1).description("A stanza for an address of which the route leads to another cluster node must be sent to that node.")).routePacket(OTHER_NODE.toByteArray(), ADDRESS, stanza);
        verify(replaced, never().description("A stanza must not be given to a local session of which the route leads to another cluster node.")).process(any());
    }

    /**
     * A stanza for an address of which the route leads to this cluster node must be given to the local session.
     */
    @Test
    public void stanzaForLocalRoute_isGivenToLocalSession()
    {
        // Setup test fixture.
        final LocalClientSession local = localSession(false);
        routingTable.addClientRoute(ADDRESS, local);
        final RemotePacketRouter remotePacketRouter = mock(RemotePacketRouter.class);
        routingTable.setRemotePacketRouter(remotePacketRouter);
        final IQ stanza = new IQ(IQ.Type.get);
        stanza.setTo(ADDRESS);

        // Execute system under test.
        routingTable.routePacket(ADDRESS, stanza);

        // Verify result.
        verify(local, times(1).description("A stanza for an address of which the route leads to this cluster node must be given to the local session.")).process(stanza);
        verify(remotePacketRouter, never().description("A stanza for a local route must not be sent to another cluster node.")).routePacket(any(), any(), any());
    }

    /**
     * A closed session whose route has moved to another cluster node must not be returned: the session that replaced it
     * on that node must be returned instead, and the leftover entry in the local routing table must be removed.
     */
    @Test
    public void closedSessionReplacedOnOtherNode_routeLeadsToOtherNode()
    {
        // Setup test fixture.
        final LocalClientSession replaced = localSession(true);
        routingTable.addClientRoute(ADDRESS, replaced);
        usersCache.put(ADDRESS.toFullJID(), new ClientRoute(OTHER_NODE, true)); // The replacement on the other node took over the route.
        final ClientSession replacement = mock(ClientSession.class);
        doReturn(replacement).when(locator).getClientSession(OTHER_NODE.toByteArray(), ADDRESS);

        // Execute system under test.
        final ClientSession result = routingTable.getClientRoute(ADDRESS);

        // Verify result.
        assertSame(replacement, result, "The session on the cluster node that now holds the route must be returned, not the closed session that it replaced.");
        assertFalse(routingTable.isLocalRoute(ADDRESS), "The local routing table must no longer hold the closed session that was replaced on another cluster node.");
    }

    /**
     * When two threads look up the same replaced session at once, the one that finds the leftover entry already removed
     * must return the session on the other cluster node too.
     */
    @Test
    public void leftoverRemovedByOtherLookup_routeLeadsToOtherNode()
    {
        // Setup test fixture.
        routingTable.addClientRoute(ADDRESS, localSession(true));
        usersCache.put(ADDRESS.toFullJID(), new ClientRoute(OTHER_NODE, true));
        final ClientSession replacement = mock(ClientSession.class);
        doReturn(replacement).when(locator).getClientSession(OTHER_NODE.toByteArray(), ADDRESS);
        duringLookup(() -> routingTable.getClientRoute(ADDRESS)); // The other lookup, which removes the leftover entry.

        // Execute system under test.
        final ClientSession result = routingTable.getClientRoute(ADDRESS);

        // Verify result.
        assertSame(replacement, result, "The session on the cluster node that holds the route must be returned, also when another lookup removed the leftover local entry first.");
    }

    /**
     * A session that is added on this node while the closed session that it replaces is looked up must be returned, and
     * must keep its local route.
     */
    @Test
    public void sessionAddedDuringLookup_isReturnedAndKept()
    {
        // Setup test fixture.
        routingTable.addClientRoute(ADDRESS, localSession(true));
        usersCache.put(ADDRESS.toFullJID(), new ClientRoute(OTHER_NODE, true));
        final LocalClientSession added = localSession(false);
        duringLookup(() -> routingTable.addClientRoute(ADDRESS, added));

        // Execute system under test.
        final ClientSession result = routingTable.getClientRoute(ADDRESS);

        // Verify result.
        assertSame(added, result, "The session that was added on this cluster node during the lookup must be returned.");
        assertTrue(routingTable.isLocalRoute(ADDRESS), "The local route of a session that was added during the lookup of the session that it replaced must be kept.");
    }

    /**
     * Runs an action once, in the middle of the next lookup of a closed session: after it has read the route from the
     * cluster cache, and before it removes the leftover local entry.
     *
     * @param action the action to run.
     */
    private void duringLookup(final Runnable action)
    {
        final AtomicBoolean done = new AtomicBoolean();
        doAnswer(invocation -> {
            if (!done.getAndSet(true)) {
                action.run();
            }
            return locator;
        }).when(server).getRemoteSessionLocator();
    }

    /**
     * A closed session that still holds the route, such as one that is being torn down, must still be returned.
     */
    @Test
    public void closedSessionStillOwningRoute_isReturned()
    {
        // Setup test fixture.
        final LocalClientSession closing = localSession(true);
        routingTable.addClientRoute(ADDRESS, closing);

        // Execute system under test.
        final ClientSession result = routingTable.getClientRoute(ADDRESS);

        // Verify result.
        assertSame(closing, result, "A closed session whose route still leads to this cluster node must be returned.");
        assertTrue(routingTable.isLocalRoute(ADDRESS), "The local route of a closed session that still holds the route must be kept.");
    }

    /**
     * A closed session must be returned, and kept in the local routing table, when the cluster cache holds no route for
     * its address, as happens while that cache is refilled during a cluster join.
     */
    @Test
    public void closedSessionWithoutRouteInCluster_isReturnedAndKept()
    {
        // Setup test fixture.
        final LocalClientSession closing = localSession(true);
        routingTable.addClientRoute(ADDRESS, closing);
        usersCache.remove(ADDRESS.toFullJID()); // The cluster cache does not hold the route (yet).

        // Execute system under test.
        final ClientSession result = routingTable.getClientRoute(ADDRESS);

        // Verify result.
        assertSame(closing, result, "A closed session must be returned when the cluster cache holds no route for its address.");
        assertTrue(routingTable.isLocalRoute(ADDRESS), "The local route of a closed session must be kept when the cluster cache holds no route for its address.");
    }

    /**
     * A session that is not closed must be returned from the local routing table, as before.
     */
    @Test
    public void openSession_isReturned()
    {
        // Setup test fixture.
        final LocalClientSession open = localSession(false);
        routingTable.addClientRoute(ADDRESS, open);

        // Execute system under test.
        final ClientSession result = routingTable.getClientRoute(ADDRESS);

        // Verify result.
        assertSame(open, result, "A session that is not closed must be returned from the local routing table.");
        verify(locator, never().description("The routes of other cluster nodes must not be consulted for a session that is not closed.")).getClientSession(any(), any());
    }

    /**
     * Looking up a closed session must not wait for the lock of its route: another cluster node can hold that lock while
     * it waits for a task that looks up the session on this node.
     */
    @Test
    public void closedSession_lookupDoesNotWaitForRouteLock() throws Exception
    {
        // Setup test fixture.
        final LocalClientSession closing = localSession(true);
        routingTable.addClientRoute(ADDRESS, closing);
        final CountDownLatch locked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ExecutorService otherThread = Executors.newSingleThreadExecutor();
        otherThread.submit(() -> {
            final Lock lock = usersSessionsCache.getLock(ADDRESS.toBareJID());
            lock.lock();
            try {
                locked.countDown();
                release.await();
            } finally {
                lock.unlock();
            }
            return null;
        });
        try {
            assertTrue(locked.await(5, TimeUnit.SECONDS), "The other thread must obtain the lock of the route before the lookup is made.");

            // Execute system under test.
            final ClientSession result = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> routingTable.getClientRoute(ADDRESS), "Looking up a closed session must not wait for the lock of its route that another thread holds.");

            // Verify result.
            assertSame(closing, result, "A closed session whose route still leads to this cluster node must be returned.");
        } finally {
            release.countDown();
            otherThread.shutdown();
            otherThread.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
