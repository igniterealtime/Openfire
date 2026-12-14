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

import java.time.Duration;

/**
 * The durations and limits that govern the federations of a room.
 *
 * @param joinTimeout how long a joining node waits for a complete answer to a join request.
 * @param retryInitial the interval after which a failed join is first tried again.
 * @param retryMax the longest interval between two attempts to join.
 * @param confirmDelay how long after sending a stanza a probe is sent to confirm that it arrived.
 * @param probeInterval how long nothing may be received from the peer before a probe is sent.
 * @param probeTimeout how long a probe may go unanswered before the link is regarded as failed.
 * @param linkTimeout how long the occupants of a peer stay listed after a failure or an end notice.
 * @author Matthew Vivian
 */
record FMUCSettings(Duration joinTimeout, Duration retryInitial, Duration retryMax, Duration confirmDelay, Duration probeInterval, Duration probeTimeout, Duration linkTimeout)
{
    /**
     * Returns the default settings.
     *
     * @return the default settings.
     */
    static FMUCSettings defaults() {
        return new FMUCSettings(
            Duration.ofSeconds(30),
            Duration.ofSeconds(5),
            Duration.ofMinutes(1),
            Duration.ofSeconds(5),
            Duration.ofMinutes(5),
            Duration.ofSeconds(30),
            Duration.ofMinutes(2)
        );
    }

    /**
     * Returns the settings as the system properties of the server set them.
     *
     * @return the settings in effect.
     */
    static FMUCSettings fromProperties() {
        return new FMUCSettings(
            FMUCHandler.JOIN_TIMEOUT.getValue(),
            FMUCHandler.RETRY_INITIAL.getValue(),
            FMUCHandler.RETRY_MAX.getValue(),
            FMUCHandler.CONFIRM_DELAY.getValue(),
            FMUCHandler.PROBE_INTERVAL.getValue(),
            FMUCHandler.PROBE_TIMEOUT.getValue(),
            FMUCHandler.LINK_TIMEOUT.getValue());
    }
}
