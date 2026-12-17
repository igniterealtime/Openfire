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

import javax.annotation.Nonnull;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Decides when a stanza that FMUC refuses or drops is logged at WARN (R72): at most once in the interval of
 * {@link FMUCLimits#WARN_INTERVAL} (a minute by default) for each sending domain, so that a peer that sends many bad
 * stanzas cannot fill the log. Every such stanza is logged at DEBUG in full,
 * whatever this decides.
 *
 * The record of domains is shared by all rooms of the server and holds at most {@link FMUCLimits#SERVERS_REMEMBERED}
 * entries; the one used least recently is forgotten first, which at worst lets a forgotten domain be warned about again.
 *
 * @author Matthew Vivian
 */
final class FMUCDropLog
{
    /**
     * When each domain was last warned about, the one used least recently first.
     */
    private final Map<String, Instant> lastWarned = new LinkedHashMap<>(16, 0.75f, true);

    /**
     * The record that the rooms of this server share.
     */
    static final FMUCDropLog SHARED = new FMUCDropLog();

    /**
     * The record of the warnings that a room's outbound peer does not implement FMUC, which the rooms of this server
     * share, kept apart from {@link #SHARED} so that refused stanzas from a domain do not hide that warning.
     */
    static final FMUCDropLog PEERS_WITHOUT_FMUC = new FMUCDropLog();

    /**
     * Returns whether a refused or dropped stanza from a domain is to be logged at WARN now, and if so records that it
     * was.
     *
     * @param domain the domain that sent the stanza (an empty string when it is not known).
     * @param now the current time.
     * @return true when no warning was logged for that domain within the last {@link FMUCLimits#WARN_INTERVAL}.
     */
    synchronized boolean shouldWarn(@Nonnull final String domain, @Nonnull final Instant now)
    {
        final Instant last = lastWarned.get(domain);
        final Duration interval = FMUCLimits.WARN_INTERVAL.get();
        if (last != null && interval != null && now.isBefore(last.plus(interval)) && !now.isBefore(last)) {
            return false;
        }
        lastWarned.put(domain, now);
        // Read each time, so that a lowered limit also shrinks what is already remembered.
        final int limit = FMUCLimits.SERVERS_REMEMBERED.get();
        final Iterator<String> eldest = lastWarned.keySet().iterator();
        while (lastWarned.size() > limit && eldest.hasNext()) {
            eldest.next();
            eldest.remove();
        }
        return true;
    }

    /**
     * Returns how many domains are remembered.
     *
     * @return the number of domains.
     */
    synchronized int size()
    {
        return lastWarned.size();
    }
}
