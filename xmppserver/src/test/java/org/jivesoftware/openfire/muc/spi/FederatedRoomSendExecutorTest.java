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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the executor that sends FMUC stanzas never runs a task on the thread that submits it, runs the tasks
 * of all rooms one at a time in the order submitted, and can be shut down and used again.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomSendExecutorTest
{
    @AfterEach
    public void shutdown() {
        FMUCSendExecutor.getInstance().shutdown();
    }

    @Test
    public void testTaskNeverRunsOnTheSubmittingThread() throws Exception {
        // Arrange
        final AtomicReference<Thread> ranOn = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);

        // Act
        FMUCSendExecutor.getInstance().execute(() -> {
            ranOn.set(Thread.currentThread());
            done.countDown();
        });

        // Assert
        assertTrue(done.await(5, TimeUnit.SECONDS), "the task must run");
        assertNotEquals(Thread.currentThread(), ranOn.get(), "a send task must never run on the thread that submits it, which holds a room's lock");
    }

    @Test
    public void testTasksRunOneAtATimeInTheOrderSubmitted() throws Exception {
        // Arrange
        final List<Integer> order = new CopyOnWriteArrayList<>();
        final CountDownLatch done = new CountDownLatch(20);

        // Act
        for (int i = 0; i < 20; i++) {
            final int n = i;
            FMUCSendExecutor.getInstance().execute(() -> {
                order.add(n);
                done.countDown();
            });
        }

        // Assert
        assertTrue(done.await(5, TimeUnit.SECONDS), "every task must run");
        assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19), order, "tasks run one at a time, in the order submitted");
    }

    @Test
    public void testShutdownRunsWhatWasSubmittedAndTheExecutorCanBeUsedAgain() throws Exception {
        // Arrange
        final CountDownLatch first = new CountDownLatch(1);
        final CountDownLatch second = new CountDownLatch(1);
        FMUCSendExecutor.getInstance().execute(first::countDown);

        // Act
        FMUCSendExecutor.getInstance().shutdown();
        final boolean firstRan = first.getCount() == 0;
        FMUCSendExecutor.getInstance().execute(second::countDown);

        // Assert
        final boolean secondRan = second.await(5, TimeUnit.SECONDS);
        assertAll(
            () -> assertTrue(firstRan, "a shutdown waits for the tasks that were already submitted"),
            () -> assertTrue(secondRan, "a task submitted after a shutdown starts the executor again"));
    }
}
