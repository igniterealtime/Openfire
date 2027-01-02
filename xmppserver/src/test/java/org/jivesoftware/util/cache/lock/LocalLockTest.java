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
package org.jivesoftware.util.cache.lock;

import org.jivesoftware.util.cache.Cache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Verifies that {@link LocalLock} forgets a lock once nobody holds it or tries to acquire it, also after attempts to
 * acquire it that failed.
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class LocalLockTest
{
    private Cache<?, ?> cache;
    private String key;
    private Thread holder;
    private CountDownLatch release;
    private AtomicBoolean releasedEarly;

    /**
     * Prepares a cache and a key of its own for each test.
     */
    @BeforeEach
    public void setUp()
    {
        cache = mock(Cache.class);
        doReturn("LocalLockTest").when(cache).getName();
        key = UUID.randomUUID().toString();
        release = new CountDownLatch(1);
    }

    /**
     * Releases the lock that a test had another thread hold, if any.
     */
    @AfterEach
    public void tearDown() throws InterruptedException
    {
        Thread.interrupted(); // A test that interrupts this thread must not leave the interrupt to the tests after it.
        release.countDown();
        if (holder != null) {
            holder.join(5000);
        }
    }

    /**
     * Verifies that a lock that was acquired and released is forgotten.
     */
    @Test
    public void releasedLockIsForgotten()
    {
        // Setup test fixture.
        final Lock lock = LocalLock.getLock(key, cache);

        // Execute system under test.
        lock.lock();
        lock.unlock();

        // Verify result.
        assertFalse(LocalLock.isTracked(key, cache), "A lock that nobody holds or tries to acquire must be forgotten.");
    }

    /**
     * Verifies that an attempt without a timeout that fails, as another thread holds the lock, does not keep the lock
     * from being forgotten once that thread releases it.
     */
    @Test
    public void failedTryLockIsForgotten() throws Exception
    {
        // Setup test fixture.
        holdOnOtherThread();

        // Execute system under test.
        final boolean acquired = LocalLock.getLock(key, cache).tryLock();
        releaseAndAwaitHolder();

        // Verify result.
        assertFalse(acquired, "Test fixture expects the attempt to fail while another thread holds the lock.");
        assertFalse(LocalLock.isTracked(key, cache), "A lock must be forgotten once released, also after an attempt to acquire it failed.");
    }

    /**
     * Verifies that an attempt with a timeout that times out does not keep the lock from being forgotten once the
     * thread that holds it releases it.
     */
    @Test
    public void timedOutTryLockIsForgotten() throws Exception
    {
        // Setup test fixture.
        holdOnOtherThread();

        // Execute system under test.
        final boolean acquired = LocalLock.getLock(key, cache).tryLock(20, TimeUnit.MILLISECONDS);
        releaseAndAwaitHolder();

        // Verify result.
        assertFalse(acquired, "Test fixture expects the attempt to time out while another thread holds the lock.");
        assertFalse(LocalLock.isTracked(key, cache), "A lock must be forgotten once released, also after an attempt to acquire it timed out.");
    }

    /**
     * Verifies that an attempt with a timeout that is interrupted does not keep the lock from being forgotten once the
     * thread that holds it releases it.
     */
    @Test
    public void interruptedTryLockIsForgotten() throws Exception
    {
        // Setup test fixture.
        holdOnOtherThread();
        Thread.currentThread().interrupt();

        // Execute system under test.
        assertThrows(InterruptedException.class, () -> LocalLock.getLock(key, cache).tryLock(5, TimeUnit.SECONDS), "Test fixture expects an interrupted attempt to throw.");
        releaseAndAwaitHolder();

        // Verify result.
        assertFalse(LocalLock.isTracked(key, cache), "A lock must be forgotten once released, also after an attempt to acquire it was interrupted.");
    }

    /**
     * Verifies that an attempt that waits without a timeout and is interrupted does not keep the lock from being
     * forgotten once the thread that holds it releases it.
     */
    @Test
    public void interruptedLockInterruptiblyIsForgotten() throws Exception
    {
        // Setup test fixture.
        holdOnOtherThread();
        Thread.currentThread().interrupt();

        // Execute system under test.
        assertThrows(InterruptedException.class, () -> LocalLock.getLock(key, cache).lockInterruptibly(), "Test fixture expects an interrupted attempt to throw.");
        releaseAndAwaitHolder();

        // Verify result.
        assertFalse(LocalLock.isTracked(key, cache), "A lock must be forgotten once released, also after a wait for it was interrupted.");
    }

    /**
     * Has another thread acquire the lock of the test and hold it until {@link #releaseAndAwaitHolder()}.
     */
    private void holdOnOtherThread() throws InterruptedException
    {
        final CountDownLatch held = new CountDownLatch(1);
        releasedEarly = new AtomicBoolean();
        holder = new Thread(() -> {
            final Lock lock = LocalLock.getLock(key, cache);
            lock.lock();
            try {
                held.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) {
                    releasedEarly.set(true);
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        });
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS), "Test fixture expects another thread to hold the lock.");
    }

    /**
     * Tells the thread of {@link #holdOnOtherThread()} to release the lock, and waits until it has.
     */
    private void releaseAndAwaitHolder() throws InterruptedException
    {
        Thread.interrupted(); // Waiting for the other thread must not be cut short by an interrupt that a test caused.
        assertTrue(LocalLock.isTracked(key, cache), "A lock that another thread holds must still be kept track of after a failed attempt to acquire it.");
        release.countDown();
        holder.join(5000);
        assertFalse(holder.isAlive(), "Test fixture expects the other thread to have released the lock.");
        assertFalse(releasedEarly.get(), "Test fixture expects the other thread to hold the lock until it is told to release it.");
    }
}
