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

import org.jivesoftware.util.SystemProperty;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * The server-wide limits of federated group chat (R79 and others): how much a peer can make a room hold, how much a
 * room remembers, and how much is sent or logged. Each is a system property, read where it is used, so that a change
 * takes effect at once.
 *
 * As for the maximum number of occupants of a room, 0 means no limit on a number; a negative number is not taken, and
 * the property's default applies. A negative duration means no limit, as the audit settings of Openfire use it. No
 * limit removes the protection that the limit gives.
 *
 * The defaults are a judgement, not derived from measured capacity: a deployment sets them to suit its rooms, its peers
 * and its links.
 *
 * @author Matthew Vivian
 */
final class FMUCLimits
{
    private FMUCLimits() {}

    /**
     * The value that a limit on a number takes when it is set to no limit: no count reaches it.
     */
    static final int NO_LIMIT = Integer.MAX_VALUE;

    /**
     * The longest duration that is taken as a limit: a longer one is taken as no limit, so that adding it to the
     * current time cannot overflow.
     */
    static final Duration LONGEST = Duration.ofDays(365L * 1000);

    /**
     * A limit on a number, where 0 means no limit.
     *
     * @param property the system property that holds it.
     */
    record Count(@Nonnull SystemProperty<Integer> property)
    {
        /**
         * Returns the limit in effect.
         *
         * @return the limit, or {@link #NO_LIMIT} when it is set to 0.
         */
        int get() {
            final Integer value = property.getValue();
            final int limit = value == null || value < 0 ? property.getDefaultValue() : value;
            return limit == 0 ? NO_LIMIT : limit;
        }
    }

    /**
     * A limit on a duration, where a negative value means no limit.
     *
     * @param property the system property that holds it.
     */
    record Span(@Nonnull SystemProperty<Duration> property)
    {
        /**
         * Returns the limit in effect.
         *
         * @return the limit, or null when there is none: it is set to a negative value, or to more than
         * {@link #LONGEST}.
         */
        @Nullable
        Duration get() {
            final Duration value = property.getValue() == null ? property.getDefaultValue() : property.getValue();
            return value.isNegative() || value.compareTo(LONGEST) > 0 ? null : value;
        }
    }

    private static Count count(@Nonnull final String key, final int defaultValue) {
        return new Count(SystemProperty.Builder.ofType(Integer.class)
            .setKey(key)
            .setDynamic(true)
            .setDefaultValue(defaultValue)
            .setMinValue(0)
            .build());
    }

    private static Span span(@Nonnull final String key, @Nonnull final Duration defaultValue) {
        return new Span(SystemProperty.Builder.ofType(Duration.class)
            .setKey(key)
            .setDynamic(true)
            .setDefaultValue(defaultValue)
            .setChronoUnit(ChronoUnit.SECONDS)
            .build());
    }

    /**
     * The most occupants that a room admits through one node, and that the answer to a join request may announce
     * (R79). The room's own maximum number of occupants does not apply to them (R79). No limit by default: a permitted
     * room is trusted with how many occupants it announces, and the administrators of the two servers set up their
     * rooms between themselves.
     */
    static final Count OCCUPANTS_THROUGH_ONE_NODE = count("xmpp.muc.room.fmuc.max-occupants-per-node", 0);

    /**
     * The most live stanzas that a room holds while a join is in progress (R76, R79).
     */
    static final Count HELD_DURING_JOIN = count("xmpp.muc.room.fmuc.join.max-held", 100);

    /**
     * The most history messages that a room that keeps all its history asks for in a join request, and that the answer
     * to it may make the room hold (R7, R79). A room whose history keeps a number asks for that number.
     */
    static final Count HISTORY_IN_ANSWER = count("xmpp.muc.room.fmuc.join.max-history", 1000);

    /**
     * The number of messages whose identity a room remembers at least (R28). It also sets how many private messages a
     * room remembers as relayed to another node (R31).
     */
    static final Count REMEMBERED_MESSAGES = count("xmpp.muc.room.fmuc.remembered-messages", 1000);

    /**
     * How many repair stanzas are written to a peer server before a probe must be answered (R82). A relayed presence
     * or message is about 700 bytes on the wire, so a window of the default 8 is about 6 KB: under a second of a
     * 64 kbit/s link, which is the longest that a live stanza waits behind repair traffic already written, and about
     * twenty seconds of a 2.4 kbit/s link. The window has to cross the slowest link well within the probe timeout: the
     * confirmation of a window is the progress from which the deadlines of the link are measured while a repair is
     * under way (see FMUCLinkSupervisor), so a window that takes longer than the timeout looks like a link that has
     * failed. A smaller window costs a round trip of the link more often: with 8, the answer to a join of a room with
     * fifty occupants and fifty messages of history costs thirteen round trips. No limit writes repairs unpaced.
     */
    static final Count WINDOW_SIZE = count("xmpp.muc.room.fmuc.link.window-size", 8);

    /**
     * How many stanzas wait for one peer server at most (R82). Live traffic is written as soon as it is handed over, so
     * what waits is repair traffic and the live traffic behind it: at most one join answer for each peer room, and a
     * catch-up. The default of ten thousand holds the answers of a hundred rooms with fifty occupants and fifty
     * messages of history each, and is about 7 MB of memory for one peer server when full. A peer that confirms no
     * window cannot make the queue grow beyond this.
     */
    static final Count QUEUE_BOUND = count("xmpp.muc.room.fmuc.link.queue-bound", 10_000);

    /**
     * The most other servers about which the server remembers anything that they can make it remember by sending: when
     * repair traffic last moved on the link to each, and when a refused or dropped stanza from each was last logged at
     * WARN (R72). Each record is kept to this many on its own.
     */
    static final Count SERVERS_REMEMBERED = count("xmpp.muc.room.fmuc.max-servers-remembered", 1000);

    /**
     * The shortest time between two warnings about refused or dropped stanzas from one sending domain (R72). No limit
     * (or zero) logs every one at WARN.
     */
    static final Span WARN_INTERVAL = span("xmpp.muc.room.fmuc.log.warn-interval", Duration.ofMinutes(1));

    /**
     * How far ahead of the local clock the time of a live subject change may be (R49).
     */
    static final Span MAX_CLOCK_AHEAD = span("xmpp.muc.room.fmuc.max-clock-ahead", Duration.ofMinutes(1));

    /**
     * Every limit on a number.
     */
    static final List<Count> COUNTS = List.of(OCCUPANTS_THROUGH_ONE_NODE, HELD_DURING_JOIN, HISTORY_IN_ANSWER, REMEMBERED_MESSAGES,
        WINDOW_SIZE, QUEUE_BOUND, SERVERS_REMEMBERED);

    /**
     * Every limit on a duration.
     */
    static final List<Span> SPANS = List.of(WARN_INTERVAL, MAX_CLOCK_AHEAD);

    /**
     * Returns the number of messages whose identity a room remembers (R28): {@link #REMEMBERED_MESSAGES}, or the number
     * of messages the room's history keeps when that is larger, so that the room recognises every message its history
     * holds.
     *
     * @param historyLimit the number of messages the room's history keeps: {@link Integer#MAX_VALUE} when it keeps all,
     * zero when it keeps none.
     * @return the number of messages, or {@link #NO_LIMIT}.
     */
    static int rememberedMessages(final int historyLimit) {
        final int setting = REMEMBERED_MESSAGES.get();
        return historyLimit != Integer.MAX_VALUE && historyLimit > setting ? historyLimit : setting;
    }
}
