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
package org.jivesoftware.openfire.nio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link NegotiationProgress}, which extends the wait for an outbound server-to-server session while
 * its negotiation progresses (OF-3515).
 *
 * @author Matthew Vivian
 */
public class NegotiationProgressTest
{
    private ScheduledExecutorService scheduler;

    @BeforeEach
    public void setUp()
    {
        scheduler = Executors.newScheduledThreadPool(2);
    }

    @AfterEach
    public void tearDown()
    {
        scheduler.shutdownNow();
    }

    /**
     * Reports a completed step every interval, until the wait ends.
     */
    private void reportStepsEvery(final NegotiationProgress progress, final Duration interval)
    {
        scheduler.scheduleAtFixedRate(progress::stepCompleted, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * Completes the future with the given value after the given delay.
     */
    private void completeAfter(final CompletableFuture<String> future, final Duration delay, final String value)
    {
        scheduler.schedule(() -> future.complete(value), delay.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Test
    public void testSteadyProgressExtendsTheWaitBeyondTheNoProgressLimit() throws Exception
    {
        // Setup test fixture: a step every 100 ms, and a result after 900 ms, three times the time allowed without progress.
        final NegotiationProgress progress = new NegotiationProgress();
        final CompletableFuture<String> future = new CompletableFuture<>();
        reportStepsEvery(progress, Duration.ofMillis(100));
        completeAfter(future, Duration.ofMillis(900), "session");

        // Execute system under test.
        final String result = progress.await(future, Duration.ofMillis(300), Duration.ofSeconds(10));

        // Verify results.
        assertEquals("session", result, "a negotiation that keeps progressing must not be ended by the time allowed without progress");
    }

    @Test
    public void testWaitEndsWhenNoStepCompletesWithinTheNoProgressLimit()
    {
        // Setup test fixture: no step completes, and no result arrives.
        final NegotiationProgress progress = new NegotiationProgress();
        final CompletableFuture<String> future = new CompletableFuture<>();
        final long start = System.nanoTime();

        // Execute system under test.
        final NegotiationProgress.NegotiationTimeoutException e = assertThrows(NegotiationProgress.NegotiationTimeoutException.class,
            () -> progress.await(future, Duration.ofMillis(200), Duration.ofSeconds(10)));

        // Verify results.
        final Duration waited = Duration.ofNanos(System.nanoTime() - start);
        assertFalse(e.isMaximumDurationReached(), "a negotiation without progress must be reported as stalled, not as too long");
        assertEquals(Duration.ofMillis(200), e.getLimit(), "the limit reported must be the time allowed without progress");
        assertTrue(waited.compareTo(Duration.ofMillis(200)) >= 0, "the wait must last at least the time allowed without progress, but lasted " + waited);
        assertTrue(waited.compareTo(Duration.ofSeconds(5)) < 0, "the wait must end when the time without progress passed, long before the maximum duration, but lasted " + waited);
    }

    @Test
    public void testWaitEndsWhenProgressStopsPartWay()
    {
        // Setup test fixture: one step completes after 150 ms, then nothing.
        final NegotiationProgress progress = new NegotiationProgress();
        final CompletableFuture<String> future = new CompletableFuture<>();
        scheduler.schedule(() -> progress.stepCompleted(), 150, TimeUnit.MILLISECONDS);
        final long start = System.nanoTime();

        // Execute system under test.
        final NegotiationProgress.NegotiationTimeoutException e = assertThrows(NegotiationProgress.NegotiationTimeoutException.class,
            () -> progress.await(future, Duration.ofMillis(300), Duration.ofSeconds(10)));

        // Verify results.
        final Duration waited = Duration.ofNanos(System.nanoTime() - start);
        assertFalse(e.isMaximumDurationReached(), "a negotiation that stopped progressing must be reported as stalled");
        assertTrue(waited.compareTo(Duration.ofMillis(450)) >= 0, "the time without progress must count from the last completed step, but the wait lasted " + waited);
    }

    @Test
    public void testMaximumDurationEndsAWaitThatKeepsProgressing()
    {
        // Setup test fixture: a step every 100 ms, and no result.
        final NegotiationProgress progress = new NegotiationProgress();
        final CompletableFuture<String> future = new CompletableFuture<>();
        reportStepsEvery(progress, Duration.ofMillis(100));
        final long start = System.nanoTime();

        // Execute system under test.
        final NegotiationProgress.NegotiationTimeoutException e = assertThrows(NegotiationProgress.NegotiationTimeoutException.class,
            () -> progress.await(future, Duration.ofMillis(300), Duration.ofMillis(800)));

        // Verify results.
        final Duration waited = Duration.ofNanos(System.nanoTime() - start);
        assertTrue(e.isMaximumDurationReached(), "a negotiation that keeps progressing must be ended by the maximum duration");
        assertEquals(Duration.ofMillis(800), e.getLimit(), "the limit reported must be the maximum duration");
        assertTrue(waited.compareTo(Duration.ofMillis(800)) >= 0, "the wait must last the maximum duration, but lasted " + waited);
    }

    @Test
    public void testStepCanAllowLongerForTheNextStep() throws Exception
    {
        // Setup test fixture: a step that allows 1 s for the next one (as a TLS handshake does), and a result after 500 ms.
        final NegotiationProgress progress = new NegotiationProgress();
        final CompletableFuture<String> future = new CompletableFuture<>();
        progress.stepCompleted(Duration.ofSeconds(1));
        completeAfter(future, Duration.ofMillis(500), "session");

        // Execute system under test.
        final String result = progress.await(future, Duration.ofMillis(200), Duration.ofSeconds(10));

        // Verify results.
        assertEquals("session", result, "a step that names a longer time for the next step must extend the wait to that time");
    }

    @Test
    public void testShorterAllowanceAfterAStepTakesEffectWhileWaiting()
    {
        // Setup test fixture: a step allows 3 s for the next one (as a TLS handshake does). Once the wait has started,
        // the next step completes (the handshake), allowing the default 200 ms again. Nothing follows, and no result
        // arrives. The result signals when the wait first blocks on it, so that the step is reported during the wait.
        final NegotiationProgress progress = new NegotiationProgress();
        final CountDownLatch waiting = new CountDownLatch(1);
        final CompletableFuture<String> future = new CompletableFuture<>() {
            @Override
            public String get(final long timeout, final TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException
            {
                waiting.countDown();
                return super.get(timeout, unit);
            }
        };
        progress.stepCompleted(Duration.ofSeconds(3));
        scheduler.execute(() -> {
            try {
                if (waiting.await(5, TimeUnit.SECONDS)) {
                    progress.stepCompleted();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        final long start = System.nanoTime();

        // Execute system under test.
        final NegotiationProgress.NegotiationTimeoutException e = assertThrows(NegotiationProgress.NegotiationTimeoutException.class,
            () -> progress.await(future, Duration.ofMillis(200), Duration.ofSeconds(10)));

        // Verify results.
        final Duration waited = Duration.ofNanos(System.nanoTime() - start);
        assertFalse(e.isMaximumDurationReached(), "a negotiation that stopped progressing must be reported as stalled");
        assertEquals(Duration.ofMillis(200), e.getLimit(), "after the step that used the longer allowance, the default allowance applies again");
        assertTrue(waited.compareTo(Duration.ofSeconds(1)) < 0, "the wait must end at the shorter allowance after the last step, not at the longer allowance named before it, but lasted " + waited);
    }

    @Test
    public void testLongerAllowanceAppliesUntilTheNextStep() throws Exception
    {
        // Setup test fixture: a step allows 1 s for the next one, which completes the negotiation after 600 ms, three
        // times the default allowance.
        final NegotiationProgress progress = new NegotiationProgress();
        final CompletableFuture<String> future = new CompletableFuture<>();
        progress.stepCompleted(Duration.ofSeconds(1));
        completeAfter(future, Duration.ofMillis(600), "session");

        // Execute system under test.
        final String result = progress.await(future, Duration.ofMillis(200), Duration.ofSeconds(10));

        // Verify results.
        assertEquals("session", result, "the longer allowance must apply for as long as the step it was named for is pending");
    }

    @Test
    public void testStepNeverAllowsLessThanTheNoProgressLimit() throws Exception
    {
        // Setup test fixture: a step that names a shorter time than the time allowed without progress.
        final NegotiationProgress progress = new NegotiationProgress();
        final CompletableFuture<String> future = new CompletableFuture<>();
        progress.stepCompleted(Duration.ofMillis(50));
        completeAfter(future, Duration.ofMillis(300), "session");

        // Execute system under test.
        final String result = progress.await(future, Duration.ofMillis(600), Duration.ofSeconds(10));

        // Verify results.
        assertEquals("session", result, "a step must never allow less than the time allowed without progress");
    }

    @Test
    public void testMaximumDurationIsNeverLessThanTheNoProgressLimit() throws Exception
    {
        // Setup test fixture: a maximum duration shorter than the time allowed without progress, and a result in between.
        final NegotiationProgress progress = new NegotiationProgress();
        final CompletableFuture<String> future = new CompletableFuture<>();
        completeAfter(future, Duration.ofMillis(300), "session");

        // Execute system under test.
        final String result = progress.await(future, Duration.ofMillis(800), Duration.ofMillis(100));

        // Verify results.
        assertEquals("session", result, "a negotiation must never be ended earlier than the time allowed without progress would end it");
    }

    @Test
    public void testCompletedResultIsReturnedWithNoTimeAllowed() throws Exception
    {
        // Setup test fixture.
        final NegotiationProgress progress = new NegotiationProgress();
        final CompletableFuture<String> future = CompletableFuture.completedFuture("session");

        // Execute system under test.
        final String result = progress.await(future, Duration.ZERO, Duration.ZERO);

        // Verify results.
        assertEquals("session", result, "a result that is already available must be returned, even when no time is allowed");
    }

    @Test
    public void testFailedNegotiationIsReportedAsExecutionException()
    {
        // Setup test fixture.
        final NegotiationProgress progress = new NegotiationProgress();
        final CompletableFuture<String> future = CompletableFuture.failedFuture(new IllegalStateException("failed"));

        // Execute system under test and verify results.
        final ExecutionException e = assertThrows(ExecutionException.class, () -> progress.await(future, Duration.ofSeconds(1), Duration.ofSeconds(1)), "a failed negotiation must be reported as failed, not as timed out");
        assertInstanceOf(IllegalStateException.class, e.getCause(), "the cause of the failure must be kept");
    }

    @Test
    public void testDialbackKeyIsNoLongerAwaitedAfterAStalledWait()
    {
        // Setup test fixture: the negotiation sent a dialback key, and then stalls.
        final NegotiationProgress progress = new NegotiationProgress();
        progress.awaitDialbackAnswer("local.example.org", "remote.example.org", "stalled-stream");

        // Execute system under test.
        assertThrows(NegotiationProgress.NegotiationTimeoutException.class, () -> progress.await(new CompletableFuture<String>(), Duration.ofMillis(200), Duration.ofSeconds(10)));

        // Verify results.
        assertEquals(0, NegotiationProgress.dialbackAnswersAwaited(), "once the wait ends, the key of the negotiation must no longer be held");
    }

    @Test
    public void testDialbackKeyIsNoLongerAwaitedAfterAFailedWait()
    {
        // Setup test fixture: the negotiation sent a dialback key, and then fails.
        final NegotiationProgress progress = new NegotiationProgress();
        progress.awaitDialbackAnswer("local.example.org", "remote.example.org", "failed-stream");

        // Execute system under test.
        assertThrows(ExecutionException.class, () -> progress.await(CompletableFuture.failedFuture(new IllegalStateException("failed")), Duration.ofSeconds(1), Duration.ofSeconds(1)));

        // Verify results.
        assertEquals(0, NegotiationProgress.dialbackAnswersAwaited(), "once the wait fails, the key of the negotiation must no longer be held");
    }

    @Test
    public void testDialbackKeyIsNoLongerAwaitedAfterASuccessfulWait() throws Exception
    {
        // Setup test fixture: the negotiation sent a dialback key, and then completes.
        final NegotiationProgress progress = new NegotiationProgress();
        progress.awaitDialbackAnswer("local.example.org", "remote.example.org", "completed-stream");

        // Execute system under test.
        progress.await(CompletableFuture.completedFuture("session"), Duration.ofSeconds(1), Duration.ofSeconds(1));

        // Verify results.
        assertEquals(0, NegotiationProgress.dialbackAnswersAwaited(), "once the negotiation completes, the key of the negotiation must no longer be held");
    }

    @Test
    public void testDialbackKeyRegisteredWhileTheWaitEndsIsNotHeldOnceStopped() throws Exception
    {
        // Setup test fixture: many negotiations, each of which sends its key just as its wait ends, on another thread.
        final int negotiations = 20_000;
        final ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < negotiations; i++) {
                final NegotiationProgress progress = new NegotiationProgress();
                final String streamId = "racing-stream-" + i;
                final CountDownLatch start = new CountDownLatch(1);
                final Future<?> registration = other.submit(() -> {
                    start.await();
                    progress.awaitDialbackAnswer("local.example.org", "remote.example.org", streamId);
                    return null;
                });

                // Execute system under test: the wait ends while the key is sent, and the connection closes afterwards.
                start.countDown();
                progress.stopAwaitingDialbackAnswer();
                registration.get(5, TimeUnit.SECONDS);
                progress.stopAwaitingDialbackAnswer();
            }
        } finally {
            other.shutdownNow();
        }

        // Verify results.
        assertEquals(0, NegotiationProgress.dialbackAnswersAwaited(), "a key sent while the wait ends must still be released when the negotiation stops awaiting its answer");
    }

    @Test
    public void testDialbackKeyVerifiedIsProgressOnlyForTheAwaitedKey()
    {
        // Setup test fixture.
        final NegotiationProgress progress = spy(new NegotiationProgress());
        progress.awaitDialbackAnswer("local.example.org", "remote.example.org", "stream");
        try {
            // Execute system under test: requests for other keys, then for the awaited one in other case.
            NegotiationProgress.dialbackKeyVerified("local.example.org", "remote.example.org", "other-stream");
            NegotiationProgress.dialbackKeyVerified("local.example.org", "other.example.org", "stream");
            NegotiationProgress.dialbackKeyVerified(null, "remote.example.org", "stream");
            verify(progress, never().description("a verified key of another stream or domain must not be progress of this negotiation")).stepCompleted();
            NegotiationProgress.dialbackKeyVerified("LOCAL.example.org", "Remote.Example.org", "stream");

            // Verify results.
            verify(progress, times(1).description("the awaited key must be progress, with domains compared regardless of case")).stepCompleted();
        } finally {
            progress.stopAwaitingDialbackAnswer();
        }
    }
}
