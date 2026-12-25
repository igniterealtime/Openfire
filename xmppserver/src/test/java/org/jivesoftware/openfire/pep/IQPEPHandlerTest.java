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
package org.jivesoftware.openfire.pep;

import org.jivesoftware.Fixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests that verify the thread pool that {@link IQPEPHandler} uses to send PEP notifications.
 *
 * @author Guus der Kinderen, guus.der.kinderen@gmail.com
 */
public class IQPEPHandlerTest
{
    private ThreadPoolExecutor executor;

    /**
     * Makes Openfire's configuration available to the tests, without a database.
     */
    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    /**
     * Starts each test with the default configuration.
     */
    @BeforeEach
    public void setUp()
    {
        Fixtures.clearExistingProperties();
    }

    /**
     * Stops the thread pool that a test created, and removes the configuration that it set.
     */
    @AfterEach
    public void tearDown()
    {
        if ( executor != null )
        {
            executor.shutdownNow();
        }
        Fixtures.clearExistingProperties();
    }

    /**
     * Verifies that tasks that arrive while all threads are busy are queued, not refused.
     */
    @Test
    public void testTasksAreQueuedWhenAllThreadsAreBusy() throws Exception
    {
        // Setup test fixture.
        IQPEPHandler.EXECUTOR_MAX_POOL_SIZE.setValue( 2 );
        executor = IQPEPHandler.createExecutor();
        final CountDownLatch running = new CountDownLatch( 2 );
        final CountDownLatch release = new CountDownLatch( 1 );
        final List<Future<?>> results = new ArrayList<>();

        try
        {
            // Execute system under test.
            for ( int i = 0; i < 3; i++ )
            {
                results.add( executor.submit( () -> {
                    running.countDown();
                    release.await( 1, TimeUnit.MINUTES );
                    return null;
                } ) );
            }

            // Verify result.
            assertTrue( running.await( 10, TimeUnit.SECONDS ), "Two tasks should run at the same time." );
            assertEquals( 2, executor.getPoolSize(), "The pool should not run more threads than its configured maximum." );
            assertEquals( 1, executor.getQueue().size(), "The task that arrived while all threads were busy should wait in the queue." );
        }
        finally
        {
            release.countDown();
        }
        for ( final Future<?> result : results )
        {
            assertNull( result.get( 1, TimeUnit.MINUTES ), "Each task should be run eventually." );
        }
    }

    /**
     * Verifies that the pool runs as many tasks at the same time as the configured maximum number of threads.
     */
    @Test
    public void testPoolUsesConfiguredMaximum() throws Exception
    {
        // Setup test fixture.
        IQPEPHandler.EXECUTOR_MAX_POOL_SIZE.setValue( 3 );
        executor = IQPEPHandler.createExecutor();
        final CountDownLatch running = new CountDownLatch( 3 );
        final CountDownLatch release = new CountDownLatch( 1 );

        try
        {
            // Execute system under test.
            for ( int i = 0; i < 3; i++ )
            {
                executor.submit( () -> {
                    running.countDown();
                    release.await( 1, TimeUnit.MINUTES );
                    return null;
                } );
            }

            // Verify result.
            assertTrue( running.await( 10, TimeUnit.SECONDS ), "As many tasks as the configured maximum should run at the same time." );
        }
        finally
        {
            release.countDown();
        }
    }

    /**
     * Verifies that a thread stops after it has been idle for the configured time.
     */
    @Test
    public void testIdleThreadsStop() throws Exception
    {
        // Setup test fixture.
        IQPEPHandler.EXECUTOR_POOL_KEEP_ALIVE.setValue( Duration.ofSeconds( 1 ) );
        executor = IQPEPHandler.createExecutor();
        executor.submit( () -> {} ).get( 1, TimeUnit.MINUTES );

        // Execute system under test.
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos( 30 );
        while ( executor.getPoolSize() > 0 && System.nanoTime() < deadline )
        {
            Thread.sleep( 50 );
        }

        // Verify result.
        assertEquals( 1, executor.getKeepAliveTime( TimeUnit.SECONDS ), "The pool should use the configured idle time." );
        assertEquals( 0, executor.getPoolSize(), "A thread that has been idle for longer than the configured time should have stopped." );
    }

    /**
     * Verifies that threads do not stop when the configured idle time is zero.
     */
    @Test
    public void testThreadsDoNotStopWhenKeepAliveIsZero()
    {
        // Setup test fixture.
        IQPEPHandler.EXECUTOR_POOL_KEEP_ALIVE.setValue( Duration.ZERO );

        // Execute system under test.
        executor = IQPEPHandler.createExecutor();

        // Verify result.
        assertFalse( executor.allowsCoreThreadTimeOut(), "Threads should not stop when the configured idle time is zero." );
    }
}
