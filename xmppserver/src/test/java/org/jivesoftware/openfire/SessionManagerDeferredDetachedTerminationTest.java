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
import org.jivesoftware.openfire.session.ClientSessionTask;
import org.jivesoftware.openfire.session.RemoteSessionTask;
import org.jivesoftware.openfire.session.LocalClientSession;
import org.jivesoftware.openfire.spi.BasicStreamIDFactory;
import org.jivesoftware.openfire.streammanagement.AnsweringStreamManager;
import org.jivesoftware.openfire.streammanagement.StreamManager;
import org.jivesoftware.util.cache.CacheFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.quality.Strictness;
import org.xmpp.packet.JID;
import org.xmpp.packet.Presence;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.*;

/**
 * Verifies that {@link SessionManager} ends a detached session on another cluster node, which the client of a session
 * tried to resume on this node, only once that session has bound a resource or has closed (OF-2753, OF-3543).
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class SessionManagerDeferredDetachedTerminationTest
{
    private static final JID FULL_JID = new JID("johndoe", Fixtures.XMPP_DOMAIN, "test-resource", true);

    /**
     * The address of the session that the client tried to resume, which differs from the one that the session binds.
     */
    private static final JID TRIED_JID = new JID("johndoe", Fixtures.XMPP_DOMAIN, "tried-resource", true);

    private SessionManager sessionManager;
    private RoutingTable routingTable;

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
        doReturn(new ReentrantLock()).when(routingTable).getClientRouteLock(any(JID.class));
        final PacketRouter packetRouter = mock(PacketRouter.class, withSettings().strictness(Strictness.LENIENT));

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
        //noinspection deprecation
        XMPPServer.setInstance(null);
    }

    /**
     * Verifies that ending a detached session on another cluster node, which the client of a session tried to resume,
     * is requested once, when the session has bound a resource, and not before.
     */
    @Test
    void deferredTerminationIsRequestedOnceAfterBind()
    {
        // Setup test fixture.
        final LocalClientSession session = clientSession();

        try (final MockedStatic<CacheFactory> cacheFactory = mockStatic(CacheFactory.class)) {
            sessionManager.deferTerminationOfDetachedSessions(session, TRIED_JID);
            cacheFactory.verify(() -> CacheFactory.doClusterTask(any(ClientSessionTask.class)), never().description("Ending a detached session on another cluster node must not be requested before the session has bound a resource or closed."));

            // Execute system under test.
            sessionManager.terminateDeferredDetachedSessions(session);
            sessionManager.terminateDeferredDetachedSessions(session);

            // Verify result.
            cacheFactory.verify(() -> CacheFactory.doClusterTask(any(ClientSessionTask.class)), times(1).description("Ending a detached session on another cluster node must be requested once after the session has bound a resource."));
            cacheFactory.verify(() -> CacheFactory.doClusterTask(argThat(task -> isRemoveDetachedFor(task, TRIED_JID))), times(1).description("The request must end the detached session of the address that the client tried to resume, not of the address that it bound."));
        }
    }

    /**
     * Verifies that no cluster task is sent for a session for which ending a detached session elsewhere was not deferred.
     */
    @Test
    void noTerminationIsRequestedWhenNoneWasDeferred()
    {
        // Setup test fixture.
        final LocalClientSession session = clientSession();

        try (final MockedStatic<CacheFactory> cacheFactory = mockStatic(CacheFactory.class)) {
            // Execute system under test.
            sessionManager.terminateDeferredDetachedSessions(session);

            // Verify result.
            cacheFactory.verify(() -> CacheFactory.doClusterTask(any(ClientSessionTask.class)), never().description("No detached session must be ended for a session that did not try to resume one."));
        }
    }

    /**
     * Verifies that a deferred request to end a detached session on another cluster node is sent when the session that
     * deferred it closes without binding a resource.
     */
    @Test
    void deferredTerminationIsRequestedWhenSessionClosesWithoutBind() throws Exception
    {
        // Setup test fixture.
        final LocalClientSession session = clientSession();
        doReturn(null).when(routingTable).getClientRoute(FULL_JID);

        try (final MockedStatic<CacheFactory> cacheFactory = mockStatic(CacheFactory.class)) {
            sessionManager.deferTerminationOfDetachedSessions(session, FULL_JID);

            // Execute system under test.
            fireConnectionClose(session);

            // Verify result.
            cacheFactory.verify(() -> CacheFactory.doClusterTask(any(ClientSessionTask.class)), times(1).description("Ending a detached session on another cluster node must be requested when the session that tried to resume it closes."));
        }
    }

    /**
     * Verifies that a detached client session can be found by its address until it is no longer detached.
     */
    @Test
    void detachedSessionIsFoundByAddressUntilRemoved()
    {
        // Setup test fixture.
        final LocalClientSession session = clientSession();
        sessionManager.addDetached(session);

        // Execute system under test.
        final LocalClientSession whileDetached = sessionManager.getDetachedClientSession(FULL_JID);
        sessionManager.removeDetached(session);
        final LocalClientSession afterRemoval = sessionManager.getDetachedClientSession(FULL_JID);

        // Verify result.
        assertSame(session, whileDetached, "A detached session must be found by its address.");
        assertNull(afterRemoval, "A session that is no longer detached must not be found as a detached session.");
    }

    /**
     * Verifies that removing an older detached session for an address does not hide a newer detached session for the
     * same address.
     */
    @Test
    void removingOlderDetachedSessionKeepsNewerOneFoundByAddress()
    {
        // Setup test fixture.
        final LocalClientSession older = clientSession();
        final LocalClientSession newer = clientSession();
        sessionManager.addDetached(older);
        sessionManager.addDetached(newer);

        // Execute system under test.
        sessionManager.removeDetached(older);

        // Verify result.
        assertSame(newer, sessionManager.getDetachedClientSession(FULL_JID), "The newer detached session must still be found by its address after an older one for that address was removed.");
    }

    /**
     * A mock of a client session for {@link #FULL_JID} that owns the route for that address, is available, cannot be
     * resumed, and keeps its session data.
     */
    private LocalClientSession clientSession()
    {
        final LocalClientSession session = mock(LocalClientSession.class, withSettings().strictness(Strictness.LENIENT));
        doReturn(BasicStreamIDFactory.createStreamID("test-stream-id")).when(session).getStreamID();
        doReturn(FULL_JID).when(session).getAddress();
        doReturn(new Presence()).when(session).getPresence();
        doReturn(session).when(routingTable).getClientRoute(FULL_JID);

        final Map<String, Object> data = new ConcurrentHashMap<>();
        doAnswer(invocation -> data.put(invocation.getArgument(0), invocation.getArgument(1))).when(session).setSessionData(anyString(), any());
        doAnswer(invocation -> data.remove(invocation.<String>getArgument(0))).when(session).removeSessionData(anyString());

        final StreamManager streamManager = mock(AnsweringStreamManager.class, withSettings().strictness(Strictness.LENIENT));
        doReturn(false).when(streamManager).getResume();
        doReturn(streamManager).when(session).getStreamManager();
        return session;
    }

    /**
     * Whether the provided cluster task asks to end a detached client session for the provided address.
     */
    private static boolean isRemoveDetachedFor(final Object task, final JID address)
    {
        if (!(task instanceof ClientSessionTask)) {
            return false;
        }
        try {
            final Field addressField = ClientSessionTask.class.getDeclaredField("address");
            addressField.setAccessible(true);
            final Field operationField = RemoteSessionTask.class.getDeclaredField("operation");
            operationField.setAccessible(true);
            return address.equals(addressField.get(task)) && operationField.get(task) == RemoteSessionTask.Operation.removeDetached;
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Invokes the private close listener for client sessions for the provided session, and waits for it to complete.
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
