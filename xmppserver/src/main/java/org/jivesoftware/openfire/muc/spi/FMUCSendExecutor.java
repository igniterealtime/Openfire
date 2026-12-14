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
package org.jivesoftware.openfire.muc.spi;

import org.jivesoftware.util.NamedThreadFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nonnull;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Runs the tasks that send the queued FMUC stanzas of every room of the server, one at a time, on a thread of its own.
 *
 * A task is never run on the thread that submits it. That thread holds the lock of a room, and a send to a room on the
 * same server needs that room's lock: running the send there could make two rooms wait for each other, or make a room
 * process a stanza in the middle of sending its own. The general task engine runs a task that its pool refuses on the
 * caller's thread, which is why FMUC does not use it for sending.
 *
 * The thread is created when the first task is submitted, and again after {@link #shutdown()} when another task is
 * submitted. A submission that is refused (the executor is shutting down) throws {@link RejectedExecutionException}.
 *
 * @author Matthew Vivian
 */
final class FMUCSendExecutor implements Executor
{
    private static final Logger Log = LoggerFactory.getLogger(FMUCSendExecutor.class);

    /**
     * How long a shutdown waits for the tasks that were already submitted.
     */
    private static final long SHUTDOWN_WAIT_SECONDS = 5;

    private static final FMUCSendExecutor INSTANCE = new FMUCSendExecutor();

    /**
     * The executor, or null when none is running. Guarded by this.
     */
    private ExecutorService executor;

    private FMUCSendExecutor() {
    }

    /**
     * Returns the executor of the server.
     *
     * @return the executor.
     */
    static FMUCSendExecutor getInstance() {
        return INSTANCE;
    }

    @Override
    public void execute(@Nonnull final Runnable task) {
        final ExecutorService current;
        synchronized (this) {
            if (executor == null || executor.isShutdown()) {
                executor = Executors.newSingleThreadExecutor(new NamedThreadFactory("fmuc-send-", true, null, null, null));
            }
            current = executor;
        }
        current.execute(task);
    }

    /**
     * Stops the thread once the tasks that were already submitted have run, waiting a few seconds for them.
     */
    void shutdown() {
        final ExecutorService current;
        synchronized (this) {
            current = executor;
            executor = null;
        }
        if (current == null) {
            return;
        }
        current.shutdown();
        try {
            if (!current.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                Log.warn("FMUC stanzas were still being sent {} seconds after the shutdown began; they are abandoned.", SHUTDOWN_WAIT_SECONDS);
                current.shutdownNow();
            }
        } catch (final InterruptedException e) {
            current.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
