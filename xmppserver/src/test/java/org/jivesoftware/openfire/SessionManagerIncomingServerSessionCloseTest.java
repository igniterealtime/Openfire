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
import org.jivesoftware.openfire.event.RecordingServerSessionEventListener;
import org.jivesoftware.openfire.event.ServerSessionEventDispatcher;
import org.jivesoftware.openfire.session.LocalIncomingServerSession;
import org.jivesoftware.openfire.spi.BasicStreamIDFactory;
import org.jivesoftware.openfire.streammanagement.AnsweringStreamManager;
import org.jivesoftware.util.cache.Cache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.quality.Strictness;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

import static org.jivesoftware.openfire.event.RecordingServerSessionEventListener.created;
import static org.jivesoftware.openfire.event.RecordingServerSessionEventListener.destroyed;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Verifies that {@link SessionManager} removes an incoming server session whose connection closed as a whole, with
 * every domain that it holds, including a domain that the remote server authenticated again in another spelling.
 *
 * @author Matthew Vivian
 */
public class SessionManagerIncomingServerSessionCloseTest
{
    private static final String REMOTE_DOMAIN = "remote.example.org";

    private static final String REMOTE_DOMAIN_OTHER_SPELLING = "REMOTE.example.org";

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
        final XMPPServer server = Fixtures.mockXMPPServer();
        doReturn(mock(RoutingTable.class, withSettings().strictness(Strictness.LENIENT))).when(server).getRoutingTable();
        doReturn(mock(PacketRouter.class, withSettings().strictness(Strictness.LENIENT))).when(server).getPacketRouter();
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
     * Verifies that closing the connection of a session that holds a domain in two spellings removes the session and
     * both spellings, reports it as destroyed, and leaves the lock of its stream free for other threads.
     */
    @Test
    public void testClosedSessionIsRemovedWithADomainHeldInAnotherSpelling() throws Exception
    {
        // Setup test fixture: a session on which the remote server authenticated its domain twice, in two spellings.
        final LocalIncomingServerSession session = mock(LocalIncomingServerSession.class, withSettings().strictness(Strictness.LENIENT));
        final StreamID streamID = new BasicStreamIDFactory().createStreamID();
        doReturn(streamID).when(session).getStreamID();
        doReturn(List.of(REMOTE_DOMAIN, REMOTE_DOMAIN_OTHER_SPELLING)).when(session).getValidatedDomains();
        final Connection closedConnection = mock(Connection.class, withSettings().strictness(Strictness.LENIENT));
        doReturn(true).when(closedConnection).isClosed();
        doReturn(closedConnection).when(session).getConnection();
        doReturn(mock(AnsweringStreamManager.class, withSettings().strictness(Strictness.LENIENT))).when(session).getStreamManager();
        sessionManager.registerIncomingServerSession(REMOTE_DOMAIN, session);
        sessionManager.registerIncomingServerSession(REMOTE_DOMAIN_OTHER_SPELLING, session);

        try (final RecordingServerSessionEventListener events = RecordingServerSessionEventListener.register()) {
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_created);

            // Execute system under test.
            fireIncomingServerConnectionClose(session);

            // Verify result.
            assertNull(sessionManager.getIncomingServerSession(streamID), "the closed session must no longer be registered");
            assertTrue(sessionManager.getIncomingServerSessions(REMOTE_DOMAIN).isEmpty(), "the closed session must no longer be registered for its domain");
            assertTrue(sessionManager.getIncomingServerSessions(REMOTE_DOMAIN_OTHER_SPELLING).isEmpty(), "the closed session must no longer be registered for its domain in the other spelling");
            assertEquals(List.of(created(session), destroyed(session)), events.events(), "the closed session must be reported as destroyed");
            assertTrue(lockIsFreeForAnotherThread(streamID), "the lock of the closed session's stream must be released");
        }
    }

    /**
     * Invokes the private close listener for incoming server sessions for the provided session, and waits for it to
     * complete.
     */
    private void fireIncomingServerConnectionClose(final LocalIncomingServerSession session) throws Exception
    {
        final Field listenerField = SessionManager.class.getDeclaredField("incomingServerListener");
        listenerField.setAccessible(true);
        final Object listener = listenerField.get(sessionManager);
        final Method method = listener.getClass().getDeclaredMethod("onConnectionClosing", Object.class);
        method.setAccessible(true);
        final Object result = method.invoke(listener, session);
        if (result instanceof CompletableFuture) {
            ((CompletableFuture<?>) result).join();
        }
    }

    /**
     * Whether a thread other than the ones that the session manager used can take the lock that guards the session
     * information of the provided stream.
     */
    private boolean lockIsFreeForAnotherThread(final StreamID streamID) throws Exception
    {
        final Field cacheField = SessionManager.class.getDeclaredField("incomingServerSessionInfoCache");
        cacheField.setAccessible(true);
        final Cache<?, ?> cache = (Cache<?, ?>) cacheField.get(sessionManager);
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            final Future<Boolean> taken = executor.submit(() -> {
                @SuppressWarnings("unchecked")
                final Lock lock = ((Cache<StreamID, ?>) cache).getLock(streamID);
                if (lock.tryLock(1, TimeUnit.SECONDS)) {
                    lock.unlock();
                    return true;
                }
                return false;
            });
            return taken.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }
}
