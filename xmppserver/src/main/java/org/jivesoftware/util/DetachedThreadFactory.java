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

import javax.annotation.Nonnull;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * A thread factory that creates threads that do not inherit anything from the code that asks for them.
 *
 * A new thread normally inherits from the thread that creates it, for example its context class loader, its
 * inheritable thread-local values and, on Java versions before 24, the protection domains of the code on its stack.
 * A thread pool creates a thread on the thread of the code that hands it work, which can be a plugin. Such a thread
 * would keep the plugin in memory for as long as the thread exists, also after the plugin is unloaded.
 *
 * This factory has its threads created by a delegate factory on one thread that is shared by all instances. That
 * thread is started when this class is first used, which is while Openfire starts. Its context class loader is that
 * of Openfire. It is a daemon thread. What the delegate does not set, such as the daemon status and the priority, the
 * new threads take from that thread. The delegate must not ask a factory of this class for a thread, as it would wait
 * for itself.
 *
 * This implementation is thread safe. The delegate is only ever called on one thread.
 *
 * @author Guus der Kinderen, guus.der.kinderen@gmail.com
 */
public class DetachedThreadFactory implements ThreadFactory
{
    /**
     * The single thread on which all instances of this class create their threads.
     */
    private static final ThreadPoolExecutor LAUNCHER = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), runnable -> {
        final Thread thread = new Thread(null, runnable, "thread-launcher", 0, false);
        thread.setDaemon(true);
        thread.setContextClassLoader(DetachedThreadFactory.class.getClassLoader());
        return thread;
    });

    static {
        // Start the thread now, as starting it on first use would let it inherit from the code that uses it first.
        LAUNCHER.prestartAllCoreThreads();
    }

    private final ThreadFactory delegate;

    /**
     * Constructs a factory that has the threads created by a delegate.
     *
     * @param delegate The factory that creates the threads (cannot be null).
     */
    public DetachedThreadFactory(@Nonnull final ThreadFactory delegate)
    {
        this.delegate = delegate;
    }

    /**
     * Creates a thread, using the delegate of this factory, on a thread that does not refer to the code that calls
     * this method.
     *
     * This method waits for the thread to be created, also when the calling thread is interrupted. In that case, the
     * interrupt status of the calling thread is restored before this method returns.
     *
     * @param runnable The task to be run by the new thread.
     * @return The new thread, or null when the delegate refuses to create it.
     * @throws CompletionException when the delegate throws an exception, which is the cause.
     */
    @Override
    public Thread newThread(@Nonnull final Runnable runnable)
    {
        return CompletableFuture.supplyAsync(() -> delegate.newThread(runnable), LAUNCHER).join();
    }
}
