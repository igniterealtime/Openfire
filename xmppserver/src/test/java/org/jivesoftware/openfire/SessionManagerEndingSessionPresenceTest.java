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
import org.jivesoftware.openfire.session.ClientSession;
import org.jivesoftware.openfire.session.LocalClientSession;
import org.jivesoftware.openfire.spi.BasicStreamIDFactory;
import org.jivesoftware.openfire.streammanagement.AnsweringStreamManager;
import org.jivesoftware.openfire.streammanagement.StreamManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.quality.Strictness;
import org.xmpp.packet.JID;
import org.xmpp.packet.Presence;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Verifies that {@link SessionManager} sends the unavailable presence of a client session that ends while it holds the
 * lock of the session's address, so that the presence cannot apply to a session that binds the same address at that
 * moment (OF-3543).
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class SessionManagerEndingSessionPresenceTest
{
    private static final JID FULL_JID = new JID("johndoe", Fixtures.XMPP_DOMAIN, "test-resource", true);

    private SessionManager sessionManager;
    private RoutingTable routingTable;
    private PacketRouter packetRouter;
    private ReentrantLock routeLock;

    /**
     * Records, for each unavailable presence routed, whether the lock of the address was held while it was routed.
     */
    private List<Boolean> lockHeldWhileRoutingUnavailable;

    /**
     * The presence of the session of the test, which routing its unavailable presence updates, as the presence handler
     * does.
     */
    private AtomicReference<Presence> sessionPresence;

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
        routeLock = new ReentrantLock();
        doReturn(routeLock).when(routingTable).getClientRouteLock(any(JID.class));
        packetRouter = mock(PacketRouter.class, withSettings().strictness(Strictness.LENIENT));
        lockHeldWhileRoutingUnavailable = new CopyOnWriteArrayList<>();
        sessionPresence = new AtomicReference<>(new Presence());
        doAnswer(invocation -> {
            final Presence presence = invocation.getArgument(0);
            if (presence.getType() == Presence.Type.unavailable) {
                lockHeldWhileRoutingUnavailable.add(!isAddressLockFree());
                sessionPresence.set(presence);
            }
            return null;
        }).when(packetRouter).route(any(Presence.class));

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
     * Verifies that a detached session that still owns its route sends its unavailable presence while it holds the lock
     * of its address, so that a session that binds the same address cannot take the route before that presence is
     * handled.
     */
    @Test
    void detachedSessionOwningRouteSendsUnavailablePresenceUnderAddressLock()
    {
        // Setup test fixture.
        final LocalClientSession session = clientSession(true);
        sessionManager.addDetached(session);

        // Execute system under test.
        sessionManager.terminateDetached(session);

        // Verify result.
        assertEquals(List.of(true), lockHeldWhileRoutingUnavailable, "A detached session that owns its route must send one unavailable presence, while it holds the lock of its address.");
        assertTrue(isAddressLockFree(), "The lock of the address must be released once the session has ended.");
        assertFalse(routeLock.isLocked(), "The lock of the route must be released once the session has ended.");
    }

    /**
     * Verifies that a detached session that another session replaced sends no unavailable presence, as that presence
     * would be taken for one of the session that replaced it.
     */
    @Test
    void detachedSessionReplacedSendsNoUnavailablePresence()
    {
        // Setup test fixture.
        final LocalClientSession session = clientSession(true);
        final ClientSession replacement = mock(ClientSession.class, withSettings().strictness(Strictness.LENIENT));
        doReturn(BasicStreamIDFactory.createStreamID("replacement-stream-id")).when(replacement).getStreamID();
        doReturn(FULL_JID).when(replacement).getAddress();
        doReturn(replacement).when(routingTable).getClientRoute(FULL_JID);
        sessionManager.addDetached(session);

        // Execute system under test.
        sessionManager.terminateDetached(session);

        // Verify result.
        assertTrue(lockHeldWhileRoutingUnavailable.isEmpty(), "A detached session that was replaced must not send unavailable presence.");
        verify(session.getStreamManager(), times(1).description("The unacknowledged stanzas of a replaced detached session must still be handled.")).onClose(any(), any());
    }

    /**
     * Verifies that a session that closes while it owns its route sends its unavailable presence while it holds the
     * lock of its address.
     */
    @Test
    void closingSessionOwningRouteSendsUnavailablePresenceUnderAddressLock() throws Exception
    {
        // Setup test fixture.
        final LocalClientSession session = clientSession(false);

        // Execute system under test.
        fireConnectionClose(session);

        // Verify result.
        assertEquals(List.of(true), lockHeldWhileRoutingUnavailable, "A closing session that owns its route must send one unavailable presence, while it holds the lock of its address.");
        assertTrue(isAddressLockFree(), "The lock of the address must be released once the session has closed.");
        assertFalse(routeLock.isLocked(), "The lock of the route must be released once the session has closed.");
    }

    /**
     * Verifies that a session that owns its route is removed also when routing its unavailable presence fails with an
     * error, rather than with an exception.
     */
    @Test
    void detachedSessionIsRemovedWhenRoutingPresenceFailsWithError()
    {
        // Setup test fixture.
        final LocalClientSession session = clientSession(true);
        sessionManager.addDetached(session);
        doThrow(new Error("test")).when(packetRouter).route(any(Presence.class));

        // Execute system under test.
        assertThrows(Error.class, () -> sessionManager.terminateDetached(session), "The error of routing the presence is expected to reach the caller.");

        // Verify result.
        verify(routingTable, times(1).description("A session that owns its route must be removed even when routing its unavailable presence fails.")).removeClientRoute(FULL_JID);
        assertTrue(isAddressLockFree(), "The lock of the address must be released when routing the presence fails.");
    }

    /**
     * Verifies that a thread that holds the lock of an address can remove a detached session while another thread ends
     * a detached session for that address, as resource binding does when it replaces a session.
     */
    @Test
    void removeDetachedDoesNotWaitForEndingDetachedSession() throws Exception
    {
        // Setup test fixture.
        final LocalClientSession ending = clientSession(true);
        sessionManager.addDetached(ending);
        final LocalClientSession other = mock(LocalClientSession.class, withSettings().strictness(Strictness.LENIENT));
        sessionManager.addDetached(other);
        final Lock addressLock = sessionManager.getAddressLock(FULL_JID);
        addressLock.lock();
        final Thread ender = new Thread(() -> sessionManager.terminateDetached(ending));
        final CompletableFuture<Boolean> removed;
        try {
            ender.start();
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (ender.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(Thread.State.WAITING, ender.getState(), "Test fixture expects the ending session to wait for the lock of its address.");

            // Execute system under test.
            removed = CompletableFuture.supplyAsync(() -> sessionManager.removeDetached(other));

            // Verify result.
            final boolean result = assertDoesNotThrow(() -> removed.get(5, TimeUnit.SECONDS), "Removing a detached session must not wait for a detached session that waits for the lock of its address.");
            assertTrue(result, "The other detached session is expected to be removed.");
        } finally {
            addressLock.unlock();
            ender.join(5000);
        }
    }

    /**
     * A mock of a client session for {@link #FULL_JID} that owns the route for that address, is available, and keeps
     * its session data.
     */
    private LocalClientSession clientSession(final boolean resumable)
    {
        final LocalClientSession session = mock(LocalClientSession.class, withSettings().strictness(Strictness.LENIENT));
        doReturn(BasicStreamIDFactory.createStreamID("test-stream-id")).when(session).getStreamID();
        doReturn(FULL_JID).when(session).getAddress();
        doAnswer(invocation -> sessionPresence.get()).when(session).getPresence();
        doReturn(session).when(routingTable).getClientRoute(FULL_JID);

        final Map<String, Object> data = new ConcurrentHashMap<>();
        doAnswer(invocation -> data.put(invocation.getArgument(0), invocation.getArgument(1))).when(session).setSessionData(anyString(), any());
        doAnswer(invocation -> data.remove(invocation.<String>getArgument(0))).when(session).removeSessionData(anyString());

        final StreamManager streamManager = mock(AnsweringStreamManager.class, withSettings().strictness(Strictness.LENIENT));
        doReturn(resumable).when(streamManager).getResume();
        doReturn(streamManager).when(session).getStreamManager();
        return session;
    }

    /**
     * Whether another thread can take the lock of {@link #FULL_JID} that resource binding takes, which it cannot while
     * a thread holds it.
     */
    private boolean isAddressLockFree()
    {
        // A thread of its own: a pool thread that waits for the result may run the check itself, and take the lock again.
        final AtomicBoolean acquired = new AtomicBoolean();
        final Thread probe = new Thread(() -> {
            final Lock lock = sessionManager.getAddressLock(FULL_JID);
            acquired.set(lock.tryLock());
            if (acquired.get()) {
                lock.unlock();
            }
        });
        probe.start();
        try {
            probe.join(5000);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return acquired.get();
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
