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
import org.jivesoftware.openfire.auth.AuthToken;
import org.jivesoftware.openfire.session.ClientSession;
import org.jivesoftware.openfire.session.LocalClientSession;
import org.jivesoftware.util.JiveGlobals;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.quality.Strictness;
import org.xmpp.packet.JID;
import org.xmpp.packet.StreamError;

import javax.annotation.Nonnull;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * Verifies the OF-3319 fail-closed contract of resource binding in {@link SessionManager}: a bind is refused with
 * {@link SessionManager.BindResult#CONFLICT} (never silently admitted) when the conflict policy forbids kicking
 * ({@link SessionManager#NEVER_KICK} or the conflict limit not yet exceeded), the bare-JID route lock cannot be
 * acquired in time, the acquiring thread is interrupted, or the dedicated executor is saturated. Positive controls
 * confirm the admit paths (no conflict, and conflict over the limit) still bind and install the route.
 *
 * These tests cover the bind <em>decision</em> logic. Cluster-wide uniqueness and deadlock avoidance are argued
 * structurally in OF-3319 (the bind path takes the same bare-JID lock used by all client-route mutation) and are not
 * covered here; the lock is a mock.
 *
 * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3319">OF-3319: IQBindHandler busy-wait replacement</a>
 */
@ExtendWith(MockitoExtension.class)
public class SessionManagerBindResourceFailClosedTest
{
    private static final String USERNAME = "juliet";
    private static final String RESOURCE = "balcony";
    private static final JID DESIRED_JID = new JID(USERNAME, Fixtures.XMPP_DOMAIN, RESOURCE, true);

    private SessionManager sessionManager;
    private XMPPServer server;
    private RoutingTable routingTable;
    private PacketRouter packetRouter;
    private Lock routeLock;
    private AuthToken authToken;
    private LocalClientSession bindingSession;

    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @BeforeEach
    public void setUp() throws Exception
    {
        routingTable = mock(RoutingTable.class, withSettings().strictness(Strictness.LENIENT));
        packetRouter = mock(PacketRouter.class, withSettings().strictness(Strictness.LENIENT));

        server = Fixtures.mockXMPPServer();
        doReturn(routingTable).when(server).getRoutingTable();
        doReturn(packetRouter).when(server).getPacketRouter();

        //noinspection deprecation
        XMPPServer.setInstance(server);

        sessionManager = new SessionManager();
        sessionManager.initialize(server);

        // The bare-JID route lock that the bind path acquires. Default: acquired immediately; individual tests override.
        routeLock = mock(Lock.class, withSettings().strictness(Strictness.LENIENT));
        when(routeLock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(routingTable.getClientRouteLock(any(JID.class))).thenReturn(routeLock);

        authToken = mock(AuthToken.class, withSettings().strictness(Strictness.LENIENT));
        when(authToken.getUsername()).thenReturn(USERNAME);
        when(authToken.isAnonymous()).thenReturn(false);

        bindingSession = mock(LocalClientSession.class, withSettings().strictness(Strictness.LENIENT));
        when(bindingSession.getAddress()).thenReturn(DESIRED_JID);
    }

    @AfterEach
    public void tearDown()
    {
        if (sessionManager != null) {
            sessionManager.stop();
        }
        Fixtures.clearExistingProperties();
    }

    /**
     * Verify policy refusal: NEVER_KICK causes the session attempting to perform a conflicting resource-bind to be rejected.
     */
    @Test
    public void neverKickRejectsBindWhenConflictingRouteExists()
    {
        // Setup test fixture: a live conflicting session owns the route; policy is NEVER_KICK.
        final ClientSession oldSession = mock(ClientSession.class, withSettings().strictness(Strictness.LENIENT));
        when(oldSession.isClosed()).thenReturn(false);
        when(routingTable.getClientRoute(DESIRED_JID)).thenReturn(oldSession);
        sessionManager.setConflictKickLimit(SessionManager.NEVER_KICK);

        // Execute system under test.
        final SessionManager.BindResult result = sessionManager.resolveConflictAndBind(bindingSession, authToken, RESOURCE, DESIRED_JID);

        // Verify result: refused; nothing kicked or installed; conflict count not increased; lock released.
        assertEquals(SessionManager.BindResult.CONFLICT, result, "NEVER_KICK must refuse the bind when a live conflict exists.");
        verify(oldSession, never()).close(any(StreamError.class));
        verify(oldSession, never()).incrementConflictCount();
        verify(bindingSession, never()).setAuthToken(any(AuthToken.class), anyString());
        verify(routeLock).unlock();
    }

    /**
     * Verify policy refusal: A 'conflict count' that has _not_ been reached causes the session attempting to perform a conflicting resource-bind to be rejected.
     */
    @Test
    public void conflictCountAtOrBelowLimitRejectsBind()
    {
        // Setup test fixture: limit 2, this is the 1st conflict (<= limit), so kicking is not yet allowed.
        final ClientSession oldSession = mock(ClientSession.class, withSettings().strictness(Strictness.LENIENT));
        when(oldSession.isClosed()).thenReturn(false);
        when(oldSession.incrementConflictCount()).thenReturn(1);
        when(routingTable.getClientRoute(DESIRED_JID)).thenReturn(oldSession);
        sessionManager.setConflictKickLimit(2);

        // Execute system under test.
        final SessionManager.BindResult result = sessionManager.resolveConflictAndBind(bindingSession, authToken, RESOURCE, DESIRED_JID);

        // Verify result: refused; nothing kicked or installed; conflict count increased; lock released.
        assertEquals(SessionManager.BindResult.CONFLICT, result, "A conflict count at or below the limit must refuse the bind.");
        verify(oldSession, never()).close(any(StreamError.class));
        verify(oldSession).incrementConflictCount();
        verify(bindingSession, never()).setAuthToken(any(AuthToken.class), anyString());
        verify(routeLock).unlock();
    }

    /**
     * Verify lock acquisition timeout handling: a lock timeout causes the session attempting to perform a conflicting resource-bind to be rejected.
     */
    @Test
    public void lockTimeoutRejectsBind() throws Exception
    {
        // Setup test fixture: the route lock cannot be acquired within the budget. A live conflict exists too, to be
        // sure refusal is due to the lock and not the no-conflict path.
        when(routeLock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(false);
        final ClientSession oldSession = mock(ClientSession.class, withSettings().strictness(Strictness.LENIENT));
        when(routingTable.getClientRoute(DESIRED_JID)).thenReturn(oldSession);

        // Execute system under test.
        final SessionManager.BindResult result = sessionManager.resolveConflictAndBind(bindingSession, authToken, RESOURCE, DESIRED_JID);

        // Verify result: refused (NOT bound anyway); never installed; never unlocked (never acquired).
        assertEquals(SessionManager.BindResult.CONFLICT, result, "A lock-acquisition timeout must refuse the bind.");
        verify(bindingSession, never()).setAuthToken(any(AuthToken.class), anyString());
        verify(routeLock, never()).unlock();
    }

    /**
     * Verify lock acquisition interrupt handling: an interrupt causes the session attempting to perform a conflicting resource-bind to be rejected.
     */
    @Test
    public void interruptWhileAcquiringLockRejectsBindAndRestoresInterruptFlag() throws Exception
    {
        // Setup test fixture: tryLock throws InterruptedException (interrupted while waiting for the lock).
        when(routeLock.tryLock(anyLong(), any(TimeUnit.class))).thenThrow(new InterruptedException("simulated"));

        // Execute system under test on a throwaway thread, and capture whether the interrupt flag is set when the
        // method returns (the method must restore it after swallowing the InterruptedException).
        final boolean[] interruptFlagAfter = { false };
        final SessionManager.BindResult[] resultHolder = new SessionManager.BindResult[1];
        final Thread t = new Thread(() -> {
            resultHolder[0] = sessionManager.resolveConflictAndBind(bindingSession, authToken, RESOURCE, DESIRED_JID);
            interruptFlagAfter[0] = Thread.currentThread().isInterrupted();
        });
        t.start();
        t.join(5_000);

        // Verify result: refused; interrupt flag restored; never installed; never unlocked.
        assertFalse(t.isAlive(), "Test thread failed to complete.");
        assertEquals(SessionManager.BindResult.CONFLICT, resultHolder[0], "Interruption while acquiring the lock must refuse the bind.");
        assertTrue(interruptFlagAfter[0], "The interrupt flag must be restored after an InterruptedException from tryLock.");
        verify(bindingSession, never()).setAuthToken(any(AuthToken.class), anyString());
        verify(routeLock, never()).unlock();
    }

    /**
     * Verify executor saturation: a rejected submission causes the session attempting to perform a conflicting resource-bind to be rejected (submission-rejection does not escape, does not block).
     */
    @Test
    public void executorSaturationRejectsBind() throws Exception
    {
        // Setup test fixture: a SessionManager whose bind-task submission always rejects, simulating a saturated pool.
        // Overriding submitBindTask(...) is the supported seam for this (see SessionManager#submitBindTask); it avoids
        // driving the real executor to saturation.
        final SessionManager saturated = new SessionManager() {
            @Override
            protected CompletableFuture<SessionManager.BindResult> submitBindTask(@Nonnull final Supplier<SessionManager.BindResult> task) {
                throw new RejectedExecutionException("simulated saturation");
            }
        };
        try {
            saturated.initialize(server);

            // Execute system under test.
            final CompletableFuture<SessionManager.BindResult> future = saturated.bindResource(bindingSession, authToken, RESOURCE);
            final SessionManager.BindResult result = future.get(5, TimeUnit.SECONDS);

            // Verify result: load-shed to CONFLICT, completed normally (not exceptionally); the route is never installed.
            assertEquals(SessionManager.BindResult.CONFLICT, result, "A saturated executor must refuse the bind, not throw.");
            assertFalse(future.isCompletedExceptionally(), "Saturation must complete the future normally with CONFLICT.");
            verify(bindingSession, never()).setAuthToken(any(AuthToken.class), anyString());
        } finally {
            // Teardown fixture.
            saturated.stop();
        }
    }

    /**
     * Verify fail-closed behavior: unexpected runtime exceptions during binding are converted into CONFLICT and do not escape to the caller.
     */
    @Test
    public void runtimeExceptionDuringBindRejectsBind()
    {
        // Setup test fixture: no conflicting route, but the actual bind operation fails unexpectedly.
        when(routingTable.getClientRoute(DESIRED_JID)).thenReturn(null);

        doThrow(new RuntimeException("simulated"))
            .when(bindingSession)
            .setAuthToken(authToken, RESOURCE);

        // Execute system under test.
        final SessionManager.BindResult result = sessionManager.resolveConflictAndBind(bindingSession, authToken, RESOURCE, DESIRED_JID);

        // Verify result: fail closed, exception swallowed, lock released.
        assertEquals(SessionManager.BindResult.CONFLICT, result, "Unexpected runtime exceptions must fail closed as CONFLICT.");
        verify(bindingSession).setAuthToken(eq(authToken), eq(RESOURCE));
        verify(routeLock).unlock();
    }

    /**
     * Happy-flow: no conflicting route, and the route is installed.
     */
    @Test
    public void noConflictingRouteBindsAndInstalls()
    {
        // Setup test fixture: no conflicting route.
        when(routingTable.getClientRoute(DESIRED_JID)).thenReturn(null);

        // Execute system under test.
        final SessionManager.BindResult result = sessionManager.resolveConflictAndBind(bindingSession, authToken, RESOURCE, DESIRED_JID);

        // Verify result: bound; route installed; lock released.
        assertEquals(SessionManager.BindResult.BOUND, result, "With no conflicting route, the bind must succeed.");
        verify(bindingSession).setAuthToken(eq(authToken), eq(RESOURCE));
        verify(routeLock).unlock();
    }

    /**
     * Happy-flow: conflict count above the configured limit: the old session should be kicked, the new route installed.
     */
    @Test
    public void conflictCountAboveLimitKicksAndBinds()
    {
        // Setup test fixture: limit 2, this is the 3rd conflict (> limit), so the existing session is kicked.
        final ClientSession oldSession = mock(ClientSession.class, withSettings().strictness(Strictness.LENIENT));
        when(oldSession.isClosed()).thenReturn(false);
        when(oldSession.incrementConflictCount()).thenReturn(3);
        when(routingTable.getClientRoute(DESIRED_JID)).thenReturn(oldSession);
        sessionManager.setConflictKickLimit(2);

        // Execute system under test.
        final SessionManager.BindResult result = sessionManager.resolveConflictAndBind(bindingSession, authToken, RESOURCE, DESIRED_JID);

        // Verify result: existing session kicked; new route installed; bound; conflict count incremented; lock released.
        assertEquals(SessionManager.BindResult.BOUND, result, "When the conflict count exceeds the limit, the bind must succeed after kicking.");
        verify(oldSession).close(any(StreamError.class));
        verify(oldSession).incrementConflictCount();
        verify(bindingSession).setAuthToken(eq(authToken), eq(RESOURCE));
        verify(routeLock).unlock();
    }

    /**
     * Verifies that a bind holds the lock of the address while it installs the route, so that a session that is ending
     * for the same address cannot send its unavailable presence in between (OF-3543).
     */
    @Test
    public void bindHoldsAddressLockWhileInstallingRoute()
    {
        // Setup test fixture.
        when(routingTable.getClientRoute(DESIRED_JID)).thenReturn(null);
        final AtomicBoolean addressLockFreeDuringBind = new AtomicBoolean(true);
        doAnswer(invocation -> {
            addressLockFreeDuringBind.set(isAddressLockFree());
            return null;
        }).when(bindingSession).setAuthToken(any(AuthToken.class), anyString());

        // Execute system under test.
        final SessionManager.BindResult result = sessionManager.resolveConflictAndBind(bindingSession, authToken, RESOURCE, DESIRED_JID);

        // Verify result.
        assertEquals(SessionManager.BindResult.BOUND, result, "With no conflicting route, the bind must succeed.");
        assertFalse(addressLockFreeDuringBind.get(), "The lock of the address must be held while the route is installed.");
        assertTrue(isAddressLockFree(), "The lock of the address must be released once the bind is done.");
    }

    /**
     * Verifies that a bind is refused, rather than admitted, when the lock of the address stays held for longer than the
     * lock timeout, as when a session for that address is still ending (OF-3543).
     */
    @Test
    public void addressLockTimeoutRejectsBind() throws Exception
    {
        // Setup test fixture.
        when(routingTable.getClientRoute(DESIRED_JID)).thenReturn(null);
        JiveGlobals.setProperty("xmpp.session.bind.address.lock-timeout", "50");
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = new Thread(() -> {
            final Lock lock = sessionManager.getAddressLock(DESIRED_JID);
            lock.lock();
            try {
                held.countDown();
                release.await(10, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        });
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS), "Test fixture expects another thread to hold the lock of the address.");

        try {
            // Execute system under test.
            final SessionManager.BindResult result = sessionManager.resolveConflictAndBind(bindingSession, authToken, RESOURCE, DESIRED_JID);

            // Verify result.
            assertEquals(SessionManager.BindResult.CONFLICT, result, "A bind must be refused when the lock of the address cannot be taken in time.");
            verify(bindingSession, never().description("No route must be installed when the lock of the address cannot be taken in time.")).setAuthToken(any(AuthToken.class), anyString());
            verify(routeLock, never().description("The lock of the route must not be taken when the lock of the address cannot be.")).tryLock(anyLong(), any(TimeUnit.class));
        } finally {
            release.countDown();
            holder.join(5000);
        }
    }

    /**
     * Verifies that a bind waits for the lock of the address for longer than the lock timeout of the route, so that a
     * session that takes a while to end for the same address does not get the bind refused (OF-3543).
     */
    @Test
    public void bindWaitsForAddressLockLongerThanRouteLockTimeout() throws Exception
    {
        // Setup test fixture.
        when(routingTable.getClientRoute(DESIRED_JID)).thenReturn(null);
        JiveGlobals.setProperty("xmpp.session.bind.conflict.lock-timeout", "50");

        // Execute system under test.
        final SessionManager.BindResult result = bindWhileAddressLockHeldLongerThanRouteLockTimeout();

        // Verify result.
        assertEquals(SessionManager.BindResult.BOUND, result, "A bind must wait for the lock of the address for longer than the lock timeout of the route.");
    }

    /**
     * Verifies that binds wait for the lock of their address only while at most half of the threads of the bind pool do
     * so, so that other binds keep threads to run on, and that a bind that waited or was refused no longer counts
     * (OF-3543).
     */
    @Test
    public void addressLockWaitsAreCappedToHalfOfBindPool() throws Exception
    {
        // Setup test fixture.
        restartWithBindPoolSize(2); // one bind at a time may wait
        when(routingTable.getClientRoute(any(JID.class))).thenReturn(null);
        final JID waiting = new JID(USERNAME, Fixtures.XMPP_DOMAIN, "waiting", true);
        final JID refused = new JID(USERNAME, Fixtures.XMPP_DOMAIN, "refused", true);
        final Lock waitingLock = sessionManager.getAddressLock(waiting);
        final Lock refusedLock = sessionManager.getAddressLock(refused);
        waitingLock.lock();
        refusedLock.lock();
        final CompletableFuture<SessionManager.BindResult> waitingBind;
        final CompletableFuture<SessionManager.BindResult> refusedBind;
        final long refusedMillis;
        try {
            final AtomicReference<Thread> waiter = new AtomicReference<>();
            waitingBind = CompletableFuture.supplyAsync(() -> {
                waiter.set(Thread.currentThread());
                return sessionManager.resolveConflictAndBind(bindingSession, authToken, "waiting", waiting);
            });
            awaitTimedWaiting(waiter);

            // Execute system under test.
            final long start = System.nanoTime();
            refusedBind = CompletableFuture.supplyAsync(() -> sessionManager.resolveConflictAndBind(bindingSession, authToken, "refused", refused));
            assertDoesNotThrow(() -> refusedBind.get(5, TimeUnit.SECONDS), "A bind that may not wait is expected to be refused without waiting for the lock of its address.");
            refusedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        } finally {
            waitingLock.unlock();
            refusedLock.unlock();
        }
        final SessionManager.BindResult later = bindWhileAddressLockHeldLongerThanRouteLockTimeout();

        // Verify result.
        assertEquals(SessionManager.BindResult.CONFLICT, refusedBind.getNow(null), "A bind must be refused when its address is locked and half of the bind pool already waits for address locks.");
        assertTrue(refusedMillis < 5000, "A bind that may not wait must not wait for the lock of its address (took " + refusedMillis + " ms).");
        assertEquals(SessionManager.BindResult.BOUND, assertDoesNotThrow(() -> waitingBind.get(5, TimeUnit.SECONDS), "The waiting bind is expected to complete."), "The bind that was allowed to wait must succeed once the lock of its address is released.");
        assertEquals(SessionManager.BindResult.BOUND, later, "A bind must be able to wait for the lock of its address once earlier binds no longer wait or were refused.");
    }

    /**
     * Verifies that a bind that is interrupted while it waits for the lock of its address is refused, keeps its
     * interrupt, and no longer counts as a waiting bind (OF-3543).
     */
    @Test
    public void interruptedAddressLockWaitIsRefusedAndNoLongerCounts() throws Exception
    {
        // Setup test fixture.
        restartWithBindPoolSize(2); // one bind at a time may wait
        when(routingTable.getClientRoute(DESIRED_JID)).thenReturn(null);
        final Lock addressLock = sessionManager.getAddressLock(DESIRED_JID);
        final AtomicReference<SessionManager.BindResult> interruptedResult = new AtomicReference<>();
        final AtomicBoolean interruptKept = new AtomicBoolean();
        final AtomicReference<Thread> binder = new AtomicReference<>();
        addressLock.lock();
        try {
            final Thread thread = new Thread(() -> {
                interruptedResult.set(sessionManager.resolveConflictAndBind(bindingSession, authToken, RESOURCE, DESIRED_JID));
                interruptKept.set(Thread.currentThread().isInterrupted());
            });
            binder.set(thread);
            thread.start();
            awaitTimedWaiting(binder);

            // Execute system under test.
            thread.interrupt();
            thread.join(5000);
        } finally {
            addressLock.unlock();
        }
        final SessionManager.BindResult later = bindWhileAddressLockHeldLongerThanRouteLockTimeout();

        // Verify result.
        assertEquals(SessionManager.BindResult.CONFLICT, interruptedResult.get(), "A bind that is interrupted while it waits for the lock of its address must be refused.");
        assertTrue(interruptKept.get(), "A bind that is interrupted while it waits for the lock of its address must keep its interrupt.");
        assertEquals(SessionManager.BindResult.BOUND, later, "A bind must be able to wait for the lock of its address after an interrupted wait has ended.");
    }

    /**
     * Replaces the session manager of the test with one whose resource-binding pool has the provided number of threads.
     */
    private void restartWithBindPoolSize(final int size) throws Exception
    {
        sessionManager.stop();
        JiveGlobals.setProperty("xmpp.session.bind.conflict.maximum-pool-size", String.valueOf(size));
        JiveGlobals.setProperty("xmpp.session.bind.conflict.lock-timeout", "50");
        sessionManager = new SessionManager();
        sessionManager.initialize(server);
    }

    /**
     * Waits until the provided thread is set and waits with a timeout, as a bind does while it waits for a lock.
     */
    private static void awaitTimedWaiting(final AtomicReference<Thread> thread) throws InterruptedException
    {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ((thread.get() == null || thread.get().getState() != Thread.State.TIMED_WAITING) && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(Thread.State.TIMED_WAITING, thread.get() == null ? null : thread.get().getState(), "Test fixture expects the bind to wait for the lock of the address.");
    }

    /**
     * Runs a bind for {@link #DESIRED_JID} on another thread while this thread holds the lock of that address, and
     * releases that lock only after the bind has waited for longer than the lock timeout of the route (50 ms in the
     * tests that use this).
     */
    private SessionManager.BindResult bindWhileAddressLockHeldLongerThanRouteLockTimeout() throws Exception
    {
        final Lock addressLock = sessionManager.getAddressLock(DESIRED_JID);
        addressLock.lock();
        final CompletableFuture<SessionManager.BindResult> bind;
        final AtomicReference<Thread> binder = new AtomicReference<>();
        try {
            bind = CompletableFuture.supplyAsync(() -> {
                binder.set(Thread.currentThread());
                return sessionManager.resolveConflictAndBind(bindingSession, authToken, RESOURCE, DESIRED_JID);
            });
            awaitTimedWaiting(binder);
            // Longer than the lock timeout of the route: a bind that waited only that long has given up by now.
            Thread.sleep(250);
        } finally {
            addressLock.unlock();
        }
        return assertDoesNotThrow(() -> bind.get(5, TimeUnit.SECONDS), "The bind is expected to complete once the lock of the address is released.");
    }

    /**
     * Verifies that a bind does not wait for a lock of the cache of session information for its address, as in a
     * cluster such a lock also holds up the writes of that cache by nodes that run an older version (OF-3543).
     */
    @Test
    public void bindDoesNotTakeLockOfSessionInfoCache() throws Exception
    {
        // Setup test fixture.
        when(routingTable.getClientRoute(DESIRED_JID)).thenReturn(null);
        JiveGlobals.setProperty("xmpp.session.bind.address.lock-timeout", "50");
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread holder = new Thread(() -> {
            final Lock lock = sessionManager.getSessionInfoCache().getLock(DESIRED_JID.toString());
            lock.lock();
            try {
                held.countDown();
                release.await(10, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        });
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS), "Test fixture expects another thread to hold the lock of the session information of the address.");

        try {
            // Execute system under test.
            final SessionManager.BindResult result = sessionManager.resolveConflictAndBind(bindingSession, authToken, RESOURCE, DESIRED_JID);

            // Verify result.
            assertEquals(SessionManager.BindResult.BOUND, result, "A bind must not wait for a lock of the cache of session information.");
        } finally {
            release.countDown();
            holder.join(5000);
        }
    }

    /**
     * Whether another thread can take the lock of {@link #DESIRED_JID} that resource binding takes.
     */
    private boolean isAddressLockFree()
    {
        // A thread of its own: a pool thread that waits for the result may run the check itself, and take the lock again.
        final AtomicBoolean acquired = new AtomicBoolean();
        final Thread probe = new Thread(() -> {
            final Lock lock = sessionManager.getAddressLock(DESIRED_JID);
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
}
