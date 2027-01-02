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
package org.jivesoftware.util;

import org.junit.jupiter.api.Test;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests that verify the implementation of {@link DetachedThreadFactory}.
 *
 * @author Guus der Kinderen, guus.der.kinderen@gmail.com
 */
public class DetachedThreadFactoryTest
{
    /**
     * Verifies that a thread created for code with a context class loader of its own, as plugins have, uses the class
     * loader of the factory as its context class loader.
     */
    @Test
    public void testThreadDoesNotUseContextClassLoaderOfCaller() throws Exception
    {
        // Setup test fixture.
        final DetachedThreadFactory factory = new DetachedThreadFactory( Thread::new );
        try ( final URLClassLoader callerClassLoader = new URLClassLoader( new URL[0], DetachedThreadFactoryTest.class.getClassLoader() ) )
        {
            // Execute system under test.
            final Thread result = runOnThreadWithContextClassLoader( callerClassLoader, () -> factory.newThread( () -> {} ) );

            // Verify result.
            assertNotSame( callerClassLoader, result.getContextClassLoader(), "A new thread should not use the context class loader of the code that asked for it." );
            assertSame( DetachedThreadFactory.class.getClassLoader(), result.getContextClassLoader(), "A new thread should use the class loader of the factory as its context class loader." );
        }
    }

    /**
     * Verifies that a thread does not inherit the inheritable thread-local values of the code that asked for it.
     */
    @Test
    public void testThreadDoesNotInheritThreadLocalValuesOfCaller() throws Exception
    {
        // Setup test fixture.
        final DetachedThreadFactory factory = new DetachedThreadFactory( Thread::new );
        final InheritableThreadLocal<String> value = new InheritableThreadLocal<>();
        final AtomicReference<String> valueOnNewThread = new AtomicReference<>( "not set" );
        value.set( "caller" );
        try
        {
            // Execute system under test.
            final Thread result = factory.newThread( () -> valueOnNewThread.set( value.get() ) );
            result.start();
            result.join( 5000 );

            // Verify result.
            assertFalse( result.isAlive(), "The new thread should have finished its task." );
            assertNull( valueOnNewThread.get(), "A new thread should not inherit the inheritable thread-local values of the code that asked for it." );
        }
        finally
        {
            value.remove();
        }
    }

    /**
     * Verifies that a thread is created for code that is interrupted, and that this code keeps its interrupt status.
     */
    @Test
    public void testInterruptedCallerGetsThread() throws Exception
    {
        // Setup test fixture.
        final DetachedThreadFactory factory = new DetachedThreadFactory( Thread::new );
        final AtomicReference<Thread> result = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicBoolean interruptedAfterwards = new AtomicBoolean();
        final Thread caller = new Thread( () -> {
            Thread.currentThread().interrupt();
            try {
                result.set( factory.newThread( () -> {} ) );
            } catch ( Throwable t ) {
                failure.set( t );
            }
            interruptedAfterwards.set( Thread.currentThread().isInterrupted() );
        } );

        // Execute system under test.
        caller.start();
        caller.join( 5000 );

        // Verify result.
        assertFalse( caller.isAlive(), "Creating a thread should return, also when the caller is interrupted." );
        assertNull( failure.get(), "Creating a thread should succeed, also when the caller is interrupted." );
        assertNotNull( result.get(), "A thread should have been created, also when the caller is interrupted." );
        assertTrue( interruptedAfterwards.get(), "The caller should still be interrupted after a thread has been created." );
    }

    /**
     * Verifies that an exception thrown by the delegate reaches the code that asked for a thread.
     */
    @Test
    public void testExceptionOfDelegateReachesCaller()
    {
        // Setup test fixture.
        final IllegalArgumentException expected = new IllegalArgumentException( "Thrown as part of a unit test." );
        final DetachedThreadFactory factory = new DetachedThreadFactory( runnable -> { throw expected; } );

        // Execute system under test.
        final CompletionException result = assertThrows( CompletionException.class, () -> factory.newThread( () -> {} ), "An exception of the delegate should reach the caller." );

        // Verify result.
        assertSame( expected, result.getCause(), "The exception of the delegate should be the cause of the exception that reaches the caller." );
    }

    /**
     * Runs an action on a new thread that has the provided context class loader, and returns its result.
     *
     * @param classLoader The context class loader of the thread that runs the action.
     * @param action The action to run.
     * @param <T> The type of the result.
     * @return The result of the action.
     * @throws Exception when the action throws an exception.
     */
    private static <T> T runOnThreadWithContextClassLoader( final ClassLoader classLoader, final Callable<T> action ) throws Exception
    {
        final AtomicReference<T> result = new AtomicReference<>();
        final AtomicReference<Exception> failure = new AtomicReference<>();
        final Thread thread = new Thread( () -> {
            try {
                result.set( action.call() );
            } catch ( Exception e ) {
                failure.set( e );
            }
        } );
        thread.setContextClassLoader( classLoader );
        thread.start();
        thread.join( 5000 );
        assertFalse( thread.isAlive(), "The action should finish in time." );
        if ( failure.get() != null ) {
            throw failure.get();
        }
        return result.get();
    }
}
