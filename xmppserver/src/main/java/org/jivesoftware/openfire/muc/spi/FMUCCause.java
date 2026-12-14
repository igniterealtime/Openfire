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
import javax.annotation.Nullable;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The reasons for which a federation changes state, as the log states them, and the keys under which the admin console
 * shows them (R71).
 *
 * A federation keeps its last reason as English text, which the log shows. The handler and the federation build that
 * text only from the constants and methods of this class, so that {@link #describe(String)} can give the admin console
 * a key of openfire_i18n.properties, with the details of the reason as its parameters, for every text they produce. A
 * text that is not one of these is shown as it is, under a key for any other reason.
 *
 * @author Matthew Vivian
 */
final class FMUCCause
{
    /**
     * The prefix of the keys of the reasons in openfire_i18n.properties.
     */
    static final String KEY_PREFIX = "muc.room.federation.cause.";

    static final String SWITCHED_OFF = "federation was switched off";
    static final String CLUSTERING = "clustering is started on this server";
    static final String JOIN_REQUEST_NOT_SENT = "a join request could not be sent";
    static final String ROOM_DESTROYED = "the room was destroyed";
    static final String STOPPED_BY_ADMINISTRATOR = "stopped by an administrator";
    static final String OUTBOUND_PEER_CLEARED = "the outbound peer was cleared";
    static final String NO_LONGER_PERMITTED = "the room was taken off the list of permitted rooms";
    static final String NO_OCCUPANT_LEFT = "no occupant is left to federate";
    static final String ANSWER_NOT_APPLIED = "the answer could not be applied";
    static final String LAST_CONTRIBUTED_OCCUPANT_LEFT = "the last occupant that this room contributes left";
    static final String JOIN_OCCUPANT_REFUSED_FOR_NICKNAME = "the occupant of the join request was refused for its nickname, and no other occupant is left to federate";
    static final String LAST_CONTRIBUTED_OCCUPANT_REFUSED_FOR_NICKNAME = "the last occupant that this room contributes was refused for its nickname";
    static final String LAST_JOINING_OCCUPANT_LEFT = "the last occupant of the joining room left";
    static final String ENDED_BY_JOINING_ROOM = "the joining room ended the federation";
    static final String ENDED_BY_JOINED_ROOM = "the joined room ended the federation";
    static final String PROBE_TIMEOUT = "a probe was not answered within the probe timeout";
    static final String JOIN_TIMEOUT = "no complete answer within the join timeout";
    static final String LINK_TIMEOUT = "the link timeout passed without the federation being re-established";
    static final String SEND_QUEUE_FULL = "too many stanzas waited to be sent to the other server";
    static final String OUTGOING_SESSION_ENDED = "the connection to the other server ended with stanzas unconfirmed";
    static final String DROPPED_UNACKNOWLEDGED = "a stanza that the other server did not acknowledge was dropped";
    static final String REFUSED = "refused";
    static final String PEER_WITHOUT_FMUC = "the server of the room to join does not implement FMUC: it took the join request for an ordinary join";

    /**
     * The reasons that have no details, by text, with the last part of their key.
     */
    private static final Map<String, String> FIXED = new LinkedHashMap<>();

    static {
        FIXED.put(SWITCHED_OFF, "switched_off");
        FIXED.put(CLUSTERING, "clustering");
        FIXED.put(JOIN_REQUEST_NOT_SENT, "join_request_not_sent");
        FIXED.put(ROOM_DESTROYED, "room_destroyed");
        FIXED.put(STOPPED_BY_ADMINISTRATOR, "stopped_by_administrator");
        FIXED.put(OUTBOUND_PEER_CLEARED, "outbound_peer_cleared");
        FIXED.put(NO_LONGER_PERMITTED, "no_longer_permitted");
        FIXED.put(NO_OCCUPANT_LEFT, "no_occupant_left");
        FIXED.put(ANSWER_NOT_APPLIED, "answer_not_applied");
        FIXED.put(LAST_CONTRIBUTED_OCCUPANT_LEFT, "last_contributed_occupant_left");
        FIXED.put(JOIN_OCCUPANT_REFUSED_FOR_NICKNAME, "join_occupant_refused_for_nickname");
        FIXED.put(LAST_CONTRIBUTED_OCCUPANT_REFUSED_FOR_NICKNAME, "last_contributed_occupant_refused_for_nickname");
        FIXED.put(LAST_JOINING_OCCUPANT_LEFT, "last_joining_occupant_left");
        FIXED.put(ENDED_BY_JOINING_ROOM, "ended_by_joining_room");
        FIXED.put(ENDED_BY_JOINED_ROOM, "ended_by_joined_room");
        FIXED.put(PROBE_TIMEOUT, "probe_timeout");
        FIXED.put(JOIN_TIMEOUT, "join_timeout");
        FIXED.put(LINK_TIMEOUT, "link_timeout");
        FIXED.put(SEND_QUEUE_FULL, "send_queue_full");
        FIXED.put(OUTGOING_SESSION_ENDED, "outgoing_session_ended");
        FIXED.put(DROPPED_UNACKNOWLEDGED, "dropped_unacknowledged");
        FIXED.put(REFUSED, "refused");
        FIXED.put(PEER_WITHOUT_FMUC, "peer_without_fmuc");
    }

    private static final Pattern RETURNED_WITH_ERROR = Pattern.compile("a (\\S+) came back with the error '([^']*)'");
    private static final Pattern OUTBOUND_PEER_CHANGED = Pattern.compile("the outbound peer was changed to (.+)");
    private static final Pattern REFUSED_WITH_REASON = Pattern.compile("refused: (.*)", Pattern.DOTALL);
    private static final Pattern TOO_MANY_OCCUPANTS = Pattern.compile("the answer announced more than (\\d+) occupants");
    private static final Pattern TOO_MANY_LIVE_STANZAS = Pattern.compile("more than (\\d+) live stanzas arrived during the join");

    private FMUCCause() {
    }

    /**
     * Returns the reason that a stanza sent to the peer, a probe included, came back with an error (R55).
     *
     * @param what the name of what came back: "message", "presence", "iq" or "probe".
     * @param condition the condition of the error, as XMPP names it.
     * @return the reason.
     */
    @Nonnull
    static String returnedWithError(@Nonnull final String what, @Nonnull final String condition) {
        return "a " + what + " came back with the error '" + condition + "'";
    }

    /**
     * Returns the reason that the outbound peer of the room was changed (R51).
     *
     * @param newPeer the new outbound peer.
     * @return the reason.
     */
    @Nonnull
    static String outboundPeerChanged(@Nonnull final Object newPeer) {
        return "the outbound peer was changed to " + newPeer;
    }

    /**
     * Returns the reason that the peer refused a join (R13).
     *
     * @param reasonOrNull the reason that the peer gave, or null or blank when it gave none.
     * @return the reason.
     */
    @Nonnull
    static String refused(@Nullable final String reasonOrNull) {
        return reasonOrNull == null || reasonOrNull.isBlank() ? REFUSED : REFUSED + ": " + reasonOrNull;
    }

    /**
     * Returns the reason that an answer to a join announced more occupants than a room admits through one node (R79).
     *
     * @param limit the largest number of occupants.
     * @return the reason.
     */
    @Nonnull
    static String tooManyOccupants(final int limit) {
        return "the answer announced more than " + limit + " occupants";
    }

    /**
     * Returns the reason that more live stanzas arrived during a join than a room holds (R76, R79).
     *
     * @param limit the largest number of live stanzas.
     * @return the reason.
     */
    @Nonnull
    static String tooManyLiveStanzas(final int limit) {
        return "more than " + limit + " live stanzas arrived during the join";
    }

    /**
     * How the admin console shows a reason: the key of its text in openfire_i18n.properties, and the details that the
     * text takes as parameters.
     *
     * @param key the key.
     * @param parameters the details, in the order in which the text takes them.
     */
    record Description(@Nonnull String key, @Nonnull List<String> parameters) {}

    /**
     * Returns how the admin console shows a reason.
     *
     * @param cause the reason, as a federation keeps it, or null.
     * @return the key and parameters, or null when there is no reason.
     */
    @Nullable
    static Description describe(@Nullable final String cause) {
        if (cause == null) {
            return null;
        }
        final String fixed = FIXED.get(cause);
        if (fixed != null) {
            return new Description(KEY_PREFIX + fixed, List.of());
        }
        Matcher m = RETURNED_WITH_ERROR.matcher(cause);
        if (m.matches()) {
            return new Description(KEY_PREFIX + "returned_with_error", List.of(m.group(1), m.group(2)));
        }
        m = OUTBOUND_PEER_CHANGED.matcher(cause);
        if (m.matches()) {
            return new Description(KEY_PREFIX + "outbound_peer_changed", List.of(m.group(1)));
        }
        m = REFUSED_WITH_REASON.matcher(cause);
        if (m.matches()) {
            return new Description(KEY_PREFIX + "refused_with_reason", List.of(m.group(1)));
        }
        m = TOO_MANY_OCCUPANTS.matcher(cause);
        if (m.matches()) {
            return new Description(KEY_PREFIX + "too_many_occupants", List.of(m.group(1)));
        }
        m = TOO_MANY_LIVE_STANZAS.matcher(cause);
        if (m.matches()) {
            return new Description(KEY_PREFIX + "too_many_live_stanzas", List.of(m.group(1)));
        }
        return new Description(KEY_PREFIX + "other", List.of(cause));
    }
}
