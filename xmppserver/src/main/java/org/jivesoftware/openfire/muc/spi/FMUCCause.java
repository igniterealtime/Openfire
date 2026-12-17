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
import java.io.Serializable;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * The reason for which a federation changes state: its kind, and the details that the kind takes (R71).
 *
 * A federation keeps its last reason as a value of this class, which is serialisable, as federation state is. The admin
 * console shows it from the key of its kind in openfire_i18n.properties ({@link #key()}), with its details as the
 * parameters of that text ({@link #parameters()}); the log states it in English ({@link #toString()}).
 *
 * @param kind the kind of reason.
 * @param parameters the details, in the order in which the texts of the kind take them.
 * @author Matthew Vivian
 */
record FMUCCause(@Nonnull Kind kind, @Nonnull List<String> parameters) implements Serializable
{
    /**
     * The prefix of the keys of the reasons in openfire_i18n.properties. The key of a kind is this prefix followed by
     * the name of the kind in lower case.
     */
    static final String KEY_PREFIX = "muc.room.federation.cause.";

    /**
     * The kinds of reason, each with the English phrase that the log states. Each {@code %s} in the phrase is a detail
     * that the reason takes, in order; the text of the kind in openfire_i18n.properties takes the same details as its
     * parameters.
     */
    enum Kind
    {
        SWITCHED_OFF("federation was switched off"),
        CLUSTERING("clustering is started on this server"),
        JOIN_REQUEST_NOT_SENT("a join request could not be sent"),
        ROOM_DESTROYED("the room was destroyed"),
        STOPPED_BY_ADMINISTRATOR("stopped by an administrator"),
        OUTBOUND_PEER_CLEARED("the outbound peer was cleared"),
        OUTBOUND_PEER_CHANGED("the outbound peer was changed to %s"),
        NO_LONGER_PERMITTED("the room was taken off the list of permitted rooms"),
        BECAME_OUTBOUND_PEER("this room was configured to join that room"),
        NO_OCCUPANT_LEFT("no occupant is left to federate"),
        ANSWER_NOT_APPLIED("the answer could not be applied"),
        LAST_CONTRIBUTED_OCCUPANT_LEFT("the last occupant that this room contributes left"),
        JOIN_OCCUPANT_REFUSED_FOR_NICKNAME("the occupant of the join request was refused for its nickname, and no other occupant is left to federate"),
        LAST_CONTRIBUTED_OCCUPANT_REFUSED_FOR_NICKNAME("the last occupant that this room contributes was refused for its nickname"),
        LAST_JOINING_OCCUPANT_LEFT("the last occupant of the joining room left"),
        ENDED_BY_JOINING_ROOM("the joining room ended the federation"),
        ENDED_BY_JOINED_ROOM("the joined room ended the federation"),
        PROBE_TIMEOUT("a probe was not answered within the probe timeout"),
        JOIN_TIMEOUT("no complete answer within the join timeout"),
        LINK_TIMEOUT("the link timeout passed without the federation being re-established"),
        SEND_QUEUE_FULL("too many stanzas waited to be sent to the other server"),
        OUTGOING_SESSION_ENDED("the connection to the other server ended with stanzas unconfirmed"),
        DROPPED_UNACKNOWLEDGED("a stanza that the other server did not acknowledge was dropped"),
        RETURNED_WITH_ERROR("a %s came back with the error '%s'"),
        REFUSED("refused"),
        REFUSED_WITH_REASON("refused: %s"),
        TOO_MANY_OCCUPANTS("the answer announced more than %s occupants"),
        TOO_MANY_LIVE_STANZAS("more than %s live stanzas arrived during the join"),
        PEER_WITHOUT_FMUC("the server of the room to join does not implement FMUC: it took the join request for an ordinary join");

        private final String english;
        private final int arity;

        Kind(@Nonnull final String english) {
            this.english = english;
            this.arity = english.split("%s", -1).length - 1;
        }

        /**
         * @return how many details a reason of this kind takes.
         */
        int arity() {
            return arity;
        }
    }

    static final FMUCCause SWITCHED_OFF = of(Kind.SWITCHED_OFF);
    static final FMUCCause CLUSTERING = of(Kind.CLUSTERING);
    static final FMUCCause JOIN_REQUEST_NOT_SENT = of(Kind.JOIN_REQUEST_NOT_SENT);
    static final FMUCCause ROOM_DESTROYED = of(Kind.ROOM_DESTROYED);
    static final FMUCCause STOPPED_BY_ADMINISTRATOR = of(Kind.STOPPED_BY_ADMINISTRATOR);
    static final FMUCCause OUTBOUND_PEER_CLEARED = of(Kind.OUTBOUND_PEER_CLEARED);
    static final FMUCCause NO_LONGER_PERMITTED = of(Kind.NO_LONGER_PERMITTED);
    static final FMUCCause BECAME_OUTBOUND_PEER = of(Kind.BECAME_OUTBOUND_PEER);
    static final FMUCCause NO_OCCUPANT_LEFT = of(Kind.NO_OCCUPANT_LEFT);
    static final FMUCCause ANSWER_NOT_APPLIED = of(Kind.ANSWER_NOT_APPLIED);
    static final FMUCCause LAST_CONTRIBUTED_OCCUPANT_LEFT = of(Kind.LAST_CONTRIBUTED_OCCUPANT_LEFT);
    static final FMUCCause JOIN_OCCUPANT_REFUSED_FOR_NICKNAME = of(Kind.JOIN_OCCUPANT_REFUSED_FOR_NICKNAME);
    static final FMUCCause LAST_CONTRIBUTED_OCCUPANT_REFUSED_FOR_NICKNAME = of(Kind.LAST_CONTRIBUTED_OCCUPANT_REFUSED_FOR_NICKNAME);
    static final FMUCCause LAST_JOINING_OCCUPANT_LEFT = of(Kind.LAST_JOINING_OCCUPANT_LEFT);
    static final FMUCCause ENDED_BY_JOINING_ROOM = of(Kind.ENDED_BY_JOINING_ROOM);
    static final FMUCCause ENDED_BY_JOINED_ROOM = of(Kind.ENDED_BY_JOINED_ROOM);
    static final FMUCCause PROBE_TIMEOUT = of(Kind.PROBE_TIMEOUT);
    static final FMUCCause JOIN_TIMEOUT = of(Kind.JOIN_TIMEOUT);
    static final FMUCCause LINK_TIMEOUT = of(Kind.LINK_TIMEOUT);
    static final FMUCCause SEND_QUEUE_FULL = of(Kind.SEND_QUEUE_FULL);
    static final FMUCCause OUTGOING_SESSION_ENDED = of(Kind.OUTGOING_SESSION_ENDED);
    static final FMUCCause DROPPED_UNACKNOWLEDGED = of(Kind.DROPPED_UNACKNOWLEDGED);
    static final FMUCCause REFUSED = of(Kind.REFUSED);
    static final FMUCCause PEER_WITHOUT_FMUC = of(Kind.PEER_WITHOUT_FMUC);

    /**
     * Checks that the reason has as many details as its kind takes, none of them null, and keeps an unmodifiable copy
     * of them. A deserialised reason passes the same checks.
     */
    FMUCCause {
        Objects.requireNonNull(kind, "kind");
        parameters = List.copyOf(parameters);
        if (parameters.size() != kind.arity()) {
            throw new IllegalArgumentException("A reason of kind " + kind + " takes " + kind.arity() + " details, not " + parameters.size() + ".");
        }
    }

    /**
     * Returns a reason of the given kind with the given details.
     *
     * @param kind the kind of reason.
     * @param parameters the details, as many as the kind takes.
     * @return the reason.
     * @throws IllegalArgumentException when the number of details is not the number that the kind takes.
     */
    @Nonnull
    static FMUCCause of(@Nonnull final Kind kind, @Nonnull final String... parameters) {
        return new FMUCCause(kind, List.of(parameters));
    }

    /**
     * Returns the reason that a stanza sent to the peer, a probe included, came back with an error (R55).
     *
     * @param what the name of what came back: "message", "presence", "iq" or "probe".
     * @param condition the condition of the error, as XMPP names it.
     * @return the reason.
     */
    @Nonnull
    static FMUCCause returnedWithError(@Nonnull final String what, @Nonnull final String condition) {
        return of(Kind.RETURNED_WITH_ERROR, what, condition);
    }

    /**
     * Returns the reason that the outbound peer of the room was changed (R51).
     *
     * @param newPeer the new outbound peer.
     * @return the reason.
     */
    @Nonnull
    static FMUCCause outboundPeerChanged(@Nonnull final Object newPeer) {
        return of(Kind.OUTBOUND_PEER_CHANGED, newPeer.toString());
    }

    /**
     * Returns the reason that the peer refused a join (R13).
     *
     * @param reasonOrNull the reason that the peer gave, or null or blank when it gave none.
     * @return the reason.
     */
    @Nonnull
    static FMUCCause refused(@Nullable final String reasonOrNull) {
        return reasonOrNull == null || reasonOrNull.isBlank() ? REFUSED : of(Kind.REFUSED_WITH_REASON, reasonOrNull);
    }

    /**
     * Returns the reason that an answer to a join announced more occupants than a room admits through one node (R79).
     *
     * @param limit the largest number of occupants.
     * @return the reason.
     */
    @Nonnull
    static FMUCCause tooManyOccupants(final int limit) {
        return of(Kind.TOO_MANY_OCCUPANTS, Integer.toString(limit));
    }

    /**
     * Returns the reason that more live stanzas arrived during a join than a room holds (R76, R79).
     *
     * @param limit the largest number of live stanzas.
     * @return the reason.
     */
    @Nonnull
    static FMUCCause tooManyLiveStanzas(final int limit) {
        return of(Kind.TOO_MANY_LIVE_STANZAS, Integer.toString(limit));
    }

    /**
     * @return the key in openfire_i18n.properties of the text with which the admin console shows this reason; the
     * text takes {@link #parameters()}.
     */
    @Nonnull
    String key() {
        return KEY_PREFIX + kind.name().toLowerCase(Locale.ROOT);
    }

    /**
     * @return the reason as the log states it, in English.
     */
    @Override
    @Nonnull
    public String toString() {
        return String.format(Locale.ROOT, kind.english, parameters.toArray());
    }
}
