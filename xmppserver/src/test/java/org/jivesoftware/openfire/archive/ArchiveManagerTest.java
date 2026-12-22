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
package org.jivesoftware.openfire.archive;

import org.jivesoftware.Fixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URL;
import java.net.URLClassLoader;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests that verify the implementation of {@link ArchiveManager}.
 *
 * @author Guus der Kinderen, guus.der.kinderen@gmail.com
 */
public class ArchiveManagerTest
{
    private ArchiveManager archiveManager;

    /**
     * Points Openfire's configuration to the test resources.
     */
    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
    }

    /**
     * Creates and initialises the manager under test.
     */
    @BeforeEach
    public void setUp()
    {
        archiveManager = new ArchiveManager();
        archiveManager.initialize( null );
    }

    /**
     * Shuts down the manager under test.
     */
    @AfterEach
    public void tearDown()
    {
        archiveManager.destroy();
    }

    /**
     * Verifies that a task added by code with a context class loader of its own, as plugins have, runs on a thread
     * that uses the class loader of ArchiveManager instead.
     */
    @Test
    public void testTaskThreadDoesNotUseContextClassLoaderOfCaller() throws Exception
    {
        // Setup test fixture.
        final ThreadRecordingArchiver archiver = new ThreadRecordingArchiver( "test" );
        final AtomicReference<Throwable> addFailure = new AtomicReference<>();
        try ( final URLClassLoader callerClassLoader = new URLClassLoader( new URL[0], ArchiveManagerTest.class.getClassLoader() ) )
        {
            final Thread caller = new Thread( () -> {
                try {
                    archiveManager.add( archiver );
                } catch ( Throwable t ) {
                    addFailure.set( t );
                }
            } );
            caller.setContextClassLoader( callerClassLoader );

            try
            {
                // Execute system under test.
                caller.start();
                caller.join( 5000 );

                // Verify result.
                assertFalse( caller.isAlive(), "Adding the task should return once the task has been started." );
                assertNull( addFailure.get(), "Adding the task should succeed." );
                final Thread taskThread = archiver.thread.get( 5, TimeUnit.SECONDS );
                assertNotSame( callerClassLoader, taskThread.getContextClassLoader(), "The thread that runs a task should not use the context class loader of the code that added the task." );
                assertSame( ArchiveManager.class.getClassLoader(), taskThread.getContextClassLoader(), "The thread that runs a task should use the class loader of ArchiveManager as its context class loader." );
                assertFalse( taskThread.isDaemon(), "The thread that runs a task should not be a daemon thread." );
            }
            finally
            {
                archiveManager.remove( archiver );
            }
        }
    }

    /**
     * Verifies that a task cannot be added when a task with the same ID was already added.
     */
    @Test
    public void testAddingTaskWithDuplicateIdFails()
    {
        // Setup test fixture.
        final ThreadRecordingArchiver first = new ThreadRecordingArchiver( "duplicate" );
        final ThreadRecordingArchiver second = new ThreadRecordingArchiver( "duplicate" );
        archiveManager.add( first );

        try
        {
            // Execute system under test.
            final Throwable result = assertThrows( IllegalStateException.class, () -> archiveManager.add( second ), "Adding a task with an ID that is already in use should fail." );

            // Verify result.
            assertTrue( result.getMessage().contains( "duplicate" ), "The failure should name the ID that is already in use." );
        }
        finally
        {
            archiveManager.remove( first );
        }
    }

    /**
     * An archiver that stores nothing, and records the thread that it runs on.
     */
    private static class ThreadRecordingArchiver extends Archiver<Integer>
    {
        /**
         * Completes with the thread that this archiver runs on, once it starts running.
         */
        private final CompletableFuture<Thread> thread = new CompletableFuture<>();

        /**
         * Creates an archiver with the given ID.
         *
         * @param id the ID of the archiver.
         */
        ThreadRecordingArchiver( final String id )
        {
            super( id, 10, Duration.ofMillis( 100 ), Duration.ofMillis( 10 ) );
        }

        /**
         * Records the current thread, then runs the archiver.
         */
        @Override
        public void run()
        {
            thread.complete( Thread.currentThread() );
            super.run();
        }

        /**
         * Stores nothing.
         *
         * @param batch the batch that is ignored.
         */
        @Override
        protected void store( final List<Integer> batch )
        {
        }
    }
}
