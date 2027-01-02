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

package org.jivesoftware.openfire.net;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Whether stanzas that peers send are still being processed. When the server stops, plugins and modules (such as those that
 * archive messages) are stopped before the connections are closed. A stanza that would be processed in between can get lost,
 * although it is acknowledged to its sender. Therefore, no stanza is processed any more once the server starts to stop, and
 * the ones that are being processed at that time are waited for.
 *
 * Stanzas that are not processed are not acknowledged either (XEP-0198), as they are not counted.
 */
public final class InboundStanzas
{
    private static final InboundStanzas INSTANCE = new InboundStanzas();

    private int processing = 0;
    private boolean refused = false;

    InboundStanzas() {
    }

    public static InboundStanzas getInstance() {
        return INSTANCE;
    }

    /**
     * To be invoked before a stanza is processed.
     *
     * @return false if the stanza is not to be processed. If true, {@link #leave()} is to be invoked afterwards.
     */
    public synchronized boolean enter() {
        if (refused) {
            return false;
        }
        processing++;
        return true;
    }

    public synchronized void leave() {
        processing--;
        notifyAll();
    }

    /**
     * @return true if no stanza is processed any more, as the server is stopping.
     */
    public synchronized boolean isRefused() {
        return refused;
    }

    /**
     * Allows stanzas to be processed (again).
     */
    public synchronized void accept() {
        refused = false;
    }

    /**
     * Ensures that no other stanza will be processed, and waits for those that are being processed.
     *
     * @param timeout the maximum time to wait.
     * @return false if there still are stanzas being processed.
     * @throws InterruptedException if interrupted while waiting.
     */
    public synchronized boolean refuse(final Duration timeout) throws InterruptedException {
        refused = true;
        final long end = System.nanoTime() + timeout.toNanos();
        while (processing > 0) {
            final long left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime());
            if (left <= 0) {
                return false;
            }
            wait(left);
        }
        return true;
    }
}
