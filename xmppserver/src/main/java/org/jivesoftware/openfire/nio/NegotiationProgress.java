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

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tracks the progress of the negotiation of an outbound server-to-server connection (stream headers, features, TLS and
 * authentication), so that the wait for the resulting session can be extended while the negotiation progresses, and
 * ended when it stalls or takes too long in total.
 *
 * Progress is a completed negotiation step (a stream header, stream features, an answer to a STARTTLS or
 * authentication request, or a completed TLS handshake), never raw bytes. A step can name the time to allow for the
 * step that follows, for example the TLS handshake limit when a handshake starts.
 *
 * Thread safety: the negotiation is reported from Netty threads, while one other thread waits in
 * {@link #await(Future, Duration, Duration)}. All state is in one atomic reference.
 *
 * @author Matthew Vivian
 */
public class NegotiationProgress
{
    /**
     * The most recent completed step: when it completed (in {@link System#nanoTime()} terms), and the time to allow for
     * the next step, or null for the default.
     */
    private record Step(long completedAtNanos, @Nullable Duration allowanceForNextStep) {}

    private final AtomicReference<Step> latest = new AtomicReference<>();

    /**
     * The longest single wait for the result before the deadline is evaluated again. A step can shorten the deadline,
     * for example when a TLS handshake that was allowed a longer time completes, and a waiting thread sees that within
     * this time.
     */
    private static final long MAXIMUM_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    /**
     * Reports that a negotiation step completed, allowing the default time for the next step.
     */
    public void stepCompleted()
    {
        record(new Step(System.nanoTime(), null));
    }

    /**
     * Reports that a negotiation step completed, and that the next step can take the given time, for example a TLS
     * handshake with its own limit. Never less than the default time is allowed.
     *
     * @param allowanceForNextStep the time to allow for the next step.
     */
    public void stepCompleted(@Nonnull final Duration allowanceForNextStep)
    {
        record(new Step(System.nanoTime(), allowanceForNextStep));
    }

    private void record(final Step step)
    {
        // Steps reported concurrently keep the most recent one, so that the time of progress never moves backwards.
        latest.accumulateAndGet(step, (previous, next) -> previous == null || next.completedAtNanos() - previous.completedAtNanos() >= 0 ? next : previous);
    }

    /**
     * Waits for the result of the negotiation, for as long as it progresses: until no step has completed for the time
     * allowed without progress, or until the maximum duration has passed since the wait started, whichever comes first.
     * The maximum duration is never less than the time allowed without progress, so that a negotiation is never ended
     * earlier than a fixed limit of that time would end it.
     *
     * @param future the result of the negotiation.
     * @param noProgressLimit the time allowed without progress (unless a step named a longer time for the next step).
     * @param maximumDuration the longest time to wait in total.
     * @param <T> the type of the result.
     * @return the result.
     * @throws NegotiationTimeoutException when the negotiation stalled or took too long; the exception names the limit.
     * @throws ExecutionException when the negotiation failed.
     * @throws InterruptedException when the waiting thread is interrupted.
     */
    public <T> T await(@Nonnull final Future<T> future, @Nonnull final Duration noProgressLimit, @Nonnull final Duration maximumDuration)
        throws NegotiationTimeoutException, ExecutionException, InterruptedException
    {
        final Duration cap = maximumDuration.compareTo(noProgressLimit) < 0 ? noProgressLimit : maximumDuration;
        final long start = System.nanoTime();
        final long capAt = start + toNanosSaturated(cap);
        while (true) {
            final Step step = latest.get();
            // Progress before the wait started (the connection opens before the wait) counts from the start of the wait.
            final long progressAt = step == null || step.completedAtNanos() - start < 0 ? start : step.completedAtNanos();
            final Duration allowance = step == null || step.allowanceForNextStep() == null || step.allowanceForNextStep().compareTo(noProgressLimit) < 0 ? noProgressLimit : step.allowanceForNextStep();
            final long stallAt = progressAt + toNanosSaturated(allowance);

            final long now = System.nanoTime();
            final boolean capFirst = capAt - stallAt <= 0;
            final long remaining = (capFirst ? capAt : stallAt) - now;
            if (remaining <= 0) {
                if (future.isDone()) {
                    return future.get();
                }
                throw capFirst ? new NegotiationTimeoutException(cap, true) : new NegotiationTimeoutException(allowance, false);
            }
            try {
                // Each wait is bounded, so that a step that shortens the deadline (such as a completed TLS handshake
                // that was allowed a longer time) is seen promptly, rather than at the end of the longer wait.
                return future.get(Math.min(remaining, MAXIMUM_WAIT_NANOS), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                // Evaluate the deadline again.
            }
        }
    }

    /**
     * Converts to nanoseconds, limiting very long durations so that adding them to {@link System#nanoTime()} cannot
     * overflow in a way that changes the order of two moments.
     */
    private static long toNanosSaturated(final Duration duration)
    {
        final long limit = Long.MAX_VALUE / 4;
        if (duration.compareTo(Duration.ofNanos(limit)) > 0) {
            return limit;
        }
        return Math.max(0, duration.toNanos());
    }

    /**
     * Thrown when a negotiation stalled, or took longer than the maximum duration.
     */
    public static class NegotiationTimeoutException extends TimeoutException
    {
        private final Duration limit;
        private final boolean maximumDurationReached;

        public NegotiationTimeoutException(@Nonnull final Duration limit, final boolean maximumDurationReached)
        {
            super(maximumDurationReached ? "The negotiation did not complete within " + limit : "The negotiation made no progress for " + limit);
            this.limit = limit;
            this.maximumDurationReached = maximumDurationReached;
        }

        /**
         * @return the limit that ended the wait: the maximum duration, or the time allowed without progress.
         */
        public Duration getLimit()
        {
            return limit;
        }

        /**
         * @return true when the maximum duration ended the wait, false when the negotiation stalled.
         */
        public boolean isMaximumDurationReached()
        {
            return maximumDurationReached;
        }
    }
}
