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
import org.jivesoftware.util.cache.Cache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.quality.Strictness;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

import static org.jivesoftware.openfire.event.RecordingServerSessionEventListener.created;
import static org.jivesoftware.openfire.event.RecordingServerSessionEventListener.destroyed;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests that verify that {@link SessionManager} reports an incoming server session that it has removed from its
 * local registry as destroyed, also when a cache operation that follows that removal fails. After the removal, no later
 * unregister can find the session to report it.
 */
public class SessionManagerIncomingServerSessionCacheFailureTest
{
    private static final String REMOTE_DOMAIN = "remote.example.org";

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
     * Verifies that unregistering a session by stream ID reports it as destroyed when removing its cached session
     * information fails after the session was removed locally.
     */
    @Test
    void sessionIsReportedDestroyedWhenSessionInfoCacheFailsOnUnregisterByStreamId() throws Exception
    {
        // Setup test fixture.
        final LocalIncomingServerSession session = registeredSession();
        replaceCacheWithFailingCache("incomingServerSessionInfoCache");

        try (final RecordingServerSessionEventListener events = RecordingServerSessionEventListener.register()) {
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_created);

            // Execute system under test.
            assertThrows(IllegalStateException.class, () -> sessionManager.unregisterIncomingServerSession(session.getStreamID()), "Test fixture expects the cache failure to propagate.");

            // Verify result.
            assertEquals(List.of(created(session), destroyed(session)), events.events(), "A session that was removed locally must be reported as destroyed, even when a cache operation fails.");
        }
    }

    /**
     * Verifies that unregistering a session by stream ID reports it as destroyed when updating the sessions of its
     * domain fails after the session was removed locally.
     */
    @Test
    void sessionIsReportedDestroyedWhenDomainCacheFailsOnUnregisterByStreamId() throws Exception
    {
        // Setup test fixture.
        final LocalIncomingServerSession session = registeredSession();
        replaceCacheWithFailingCache("domainSessionsCache");

        try (final RecordingServerSessionEventListener events = RecordingServerSessionEventListener.register()) {
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_created);

            // Execute system under test.
            assertThrows(IllegalStateException.class, () -> sessionManager.unregisterIncomingServerSession(session.getStreamID()), "Test fixture expects the cache failure to propagate.");

            // Verify result.
            assertEquals(List.of(created(session), destroyed(session)), events.events(), "A session that was removed locally must be reported as destroyed, even when a cache operation fails.");
        }
    }

    /**
     * Verifies that unregistering the last validated domain of a session reports the session as destroyed when a cache
     * operation fails after the session was removed locally.
     */
    @Test
    void sessionIsReportedDestroyedWhenCacheFailsOnUnregisterOfLastDomain() throws Exception
    {
        // Setup test fixture.
        final LocalIncomingServerSession session = registeredSession();
        replaceCacheWithFailingCache("incomingServerSessionInfoCache");

        try (final RecordingServerSessionEventListener events = RecordingServerSessionEventListener.register()) {
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_created);

            // Execute system under test.
            assertThrows(IllegalStateException.class, () -> sessionManager.unregisterIncomingServerSession(REMOTE_DOMAIN, session), "Test fixture expects the cache failure to propagate.");

            // Verify result.
            assertEquals(List.of(created(session), destroyed(session)), events.events(), "A session that was removed locally must be reported as destroyed, even when a cache operation fails.");
        }
    }

    /**
     * A mock of an incoming server session with one validated domain, registered with the session manager under test.
     */
    private LocalIncomingServerSession registeredSession()
    {
        final LocalIncomingServerSession session = mock(LocalIncomingServerSession.class, withSettings().strictness(Strictness.LENIENT));
        doReturn(new BasicStreamIDFactory().createStreamID()).when(session).getStreamID();
        doReturn(List.of(REMOTE_DOMAIN)).when(session).getValidatedDomains();
        sessionManager.registerIncomingServerSession(REMOTE_DOMAIN, session);
        assertSame(session, sessionManager.getIncomingServerSession(session.getStreamID()), "Test fixture expects the session to be registered.");
        return session;
    }

    /**
     * Replaces the named cache of the session manager under test with one that provides locks, but of which every other
     * operation fails.
     */
    private void replaceCacheWithFailingCache(final String fieldName) throws Exception
    {
        final Cache<?, ?> cache = mock(Cache.class, invocation -> {
            if (invocation.getMethod().getName().equals("getLock")) {
                return new ReentrantLock();
            }
            throw new IllegalStateException("Simulated cache failure");
        });
        final Field field = SessionManager.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(sessionManager, cache);
    }
}
