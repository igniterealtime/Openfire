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

import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;

import java.io.Serializable;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The relationship between the local room and one other room over one FMUC link: the role of the local room, the
 * phase of the federation, and the bookkeeping of probes, retries and deadlines.
 *
 * An instance performs no I/O and reads no clock. Its methods are told the current time and return what must be done
 * (see {@link Action}); the caller does it. An instance holds serialisable values only, so that it can later be shared
 * between cluster nodes.
 *
 * Instances are not thread safe: they are to be used while holding the lock of the room that they belong to.
 *
 * @author Matthew Vivian
 */
final class FMUCFederation implements Serializable
{
    private static final long serialVersionUID = 1L;

    /**
     * The role of the local room in a federation.
     */
    enum Role
    {
        /**
         * The local room asked the peer to federate.
         */
        JOINING,

        /**
         * The peer asked the local room to federate.
         */
        JOINED
    }

    /**
     * The phase of a federation.
     */
    enum Phase
    {
        /**
         * There is no federation, and none is being established.
         */
        NOT_FEDERATED,

        /**
         * Joining side only: a join request has been sent and its answer is awaited.
         */
        JOINING,

        /**
         * The join completed and nothing has gone wrong since.
         */
        FEDERATED,

        /**
         * Joining side only: federation is wanted and there is none. A retry is scheduled.
         */
        WAITING,

        /**
         * Joined side only: a failure has been seen. Nothing is sent to the peer, which is expected to join again.
         */
        INTERRUPTED
    }

    /**
     * What is known about the link that carries a federation.
     */
    enum Link
    {
        /**
         * The peer has confirmed everything that was sent to it.
         */
        CONFIRMED,

        /**
         * Something was sent to the peer that it has not yet confirmed.
         */
        CONFIRMING
    }

    /**
     * Something that the caller must do as the result of an event.
     */
    sealed interface Action permits Send, SendProbe, JoinTimedOut, RetryJoin, Interrupted, Lost {}

    /**
     * Send this stanza to the peer.
     *
     * @param stanzaXml the stanza, as XML.
     */
    record Send(String stanzaXml) implements Action {}

    /**
     * Send a probe with this identifier to the peer.
     *
     * @param id the stanza identifier of the probe.
     */
    record SendProbe(String id) implements Action {}

    /**
     * No complete answer to the join request arrived within the join timeout.
     */
    record JoinTimedOut() implements Action {}

    /**
     * The retry is due: send a new join request.
     */
    record RetryJoin() implements Action {}

    /**
     * The federation is interrupted: stop sending to the peer, and keep its occupants listed.
     *
     * @param cause the reason for the interruption.
     */
    record Interrupted(String cause) implements Action {}

    /**
     * The link timeout passed without the federation being re-established: remove the occupants of the peer.
     *
     * @param cause the reason for the loss.
     */
    record Lost(String cause) implements Action {}

    private final JID peer;
    private final Role role;

    private Phase phase = Phase.NOT_FEDERATED;
    private Link link = Link.CONFIRMED;
    private String lastCause;
    private Instant lastReceived;
    private Instant lastConfirmed;
    private Instant latestStamp;

    /**
     * When the join that is in progress times out (joining side, Joining only).
     */
    private Instant joinDeadline;

    /**
     * When the next join request is due (joining side, Waiting only).
     */
    private Instant nextAttempt;

    /**
     * The interval that was used for the last retry, or null when the next failure is the first since the federation
     * was last established.
     */
    private Duration retryInterval;

    /**
     * When the occupants of the peer are removed, unless a join completes first.
     */
    private Instant linkDeadline;

    /**
     * The real addresses of the occupants known through the peer that await confirmation after the peer joined again
     * with the first-join marker (R15).
     */
    private final HashSet<JID> awaitingConfirmation = new HashSet<>();

    /**
     * When the occupants that still await confirmation are removed, unless the peer's first message, subject change or
     * probe arrives first (R15).
     */
    private Instant confirmationDeadline;

    /**
     * Creates a federation that is not federated.
     *
     * @param peer the address of the other room.
     * @param role the role of the local room in the federation.
     */
    FMUCFederation(JID peer, Role role) {
        this.peer = peer;
        this.role = role;
    }

    /**
     * Returns the address of the other room.
     *
     * @return the address of the peer.
     */
    JID getPeer() {
        return peer;
    }

    /**
     * Returns the role of the local room in this federation.
     *
     * @return the role of the local room.
     */
    Role getRole() {
        return role;
    }

    /**
     * Returns the phase of this federation.
     *
     * @return the phase.
     */
    Phase getPhase() {
        return phase;
    }

    /**
     * Returns what is known about the link.
     *
     * @return the state of the link.
     */
    Link getLink() {
        return link;
    }

    /**
     * Returns the cause of the last change of phase.
     *
     * @return the cause, or null when the phase never changed.
     */
    String getLastCause() {
        return lastCause;
    }

    /**
     * Returns the time at which anything was last received from the peer.
     *
     * @return the time, or null when nothing was received.
     */
    Instant getLastReceived() {
        return lastReceived;
    }

    /**
     * Returns the time at which the peer last confirmed the link: the time at which an answered probe was sent, or
     * the time at which a join completed.
     *
     * @return the time, or null when the peer never confirmed.
     */
    Instant getLastConfirmed() {
        return lastConfirmed;
    }

    /**
     * Returns the latest timestamp that the peer put on a presence or on a message that is not a subject change.
     *
     * @return the timestamp, or null when none was received.
     */
    Instant getLatestStamp() {
        return latestStamp;
    }

    /**
     * Returns the time at which the next join request is due.
     *
     * @return the time, or null when no attempt is scheduled.
     */
    Instant getNextAttempt() {
        return nextAttempt;
    }

    /**
     * Returns the time at which the occupants of the peer are removed, unless a join completes first.
     *
     * @return the time, or null when no such deadline is set.
     */
    Instant getLinkDeadline() {
        return linkDeadline;
    }

    /**
     * Returns whether any deadline is set, so that the federation needs to be told the time.
     *
     * @return true when a join, retry, link or confirmation deadline is set.
     */
    boolean hasDeadline() {
        return joinDeadline != null || nextAttempt != null || linkDeadline != null || confirmationDeadline != null;
    }

    /**
     * Records that a join request was sent: the phase becomes Joining and the join deadline is set.
     *
     * @param now the current time.
     * @param s the settings.
     */
    void joinRequested(Instant now, FMUCSettings s) {
        phase = Phase.JOINING;
        joinDeadline = now.plus(s.joinTimeout());
        nextAttempt = null;
    }

    /**
     * Records that a join completed: the phase becomes Federated, the link Confirmed, the retry interval is reset and
     * the link deadline is cleared. Sets the time last confirmed to now.
     *
     * @param now the current time.
     * @return the time last confirmed as it was before this call, or null when there was none.
     */
    Instant joinCompleted(Instant now) {
        final Instant before = lastConfirmed;
        phase = Phase.FEDERATED;
        link = Link.CONFIRMED;
        retryInterval = null;
        joinDeadline = null;
        nextAttempt = null;
        linkDeadline = null;
        lastConfirmed = now;
        return before;
    }

    /**
     * Records that a join attempt failed: the phase becomes Waiting and the next attempt is scheduled.
     *
     * @param cause the reason for the failure.
     * @param now the current time.
     * @param s the settings.
     */
    void joinFailed(String cause, Instant now, FMUCSettings s) {
        lastCause = cause;
        phase = Phase.WAITING;
        joinDeadline = null;
        if (retryInterval == null) {
            retryInterval = s.retryInitial();
        } else {
            final Duration doubled = retryInterval.multipliedBy(2);
            retryInterval = doubled.compareTo(s.retryMax()) > 0 ? s.retryMax() : doubled;
        }
        nextAttempt = now.plus(retryInterval);
    }

    /**
     * Records that the federation ended: the phase becomes Waiting (when a retry is wanted) or Not federated.
     *
     * @param cause the reason for the end.
     * @param retry true when the local room is to join again.
     * @param keepOccupants true when the occupants of the peer stay listed, in which case the link deadline is set.
     * @param now the current time.
     * @param s the settings.
     */
    void ended(String cause, boolean retry, boolean keepOccupants, Instant now, FMUCSettings s) {
        lastCause = cause;
        joinDeadline = null;
        clearConfirmation();
        if (retry && role == Role.JOINING) {
            phase = Phase.WAITING;
            retryInterval = s.retryInitial();
            nextAttempt = now.plus(retryInterval);
        } else {
            phase = Phase.NOT_FEDERATED;
            retryInterval = null;
            nextAttempt = null;
        }
        if (keepOccupants) {
            if (linkDeadline == null) {
                linkDeadline = now.plus(s.linkTimeout());
            }
        } else {
            linkDeadline = null;
        }
    }

    /**
     * Decides what to do with a stanza that the local room wants to send to the peer.
     *
     * @param stanza the stanza.
     * @param now the current time.
     * @param s the settings.
     * @return the actions to carry out: a Send while federated, otherwise nothing.
     */
    List<Action> stanzaToSend(Packet stanza, Instant now, FMUCSettings s) {
        if (phase != Phase.FEDERATED) {
            return List.of();
        }
        return List.of(new Send(stanza.toXML()));
    }

    /**
     * Records that something was received from the peer.
     *
     * @param now the current time.
     * @param stampOrNull the timestamp that the peer put on a presence or on a message that is not a subject change,
     *                    or null.
     */
    void received(Instant now, Instant stampOrNull) {
        lastReceived = now;
        if (stampOrNull != null && (latestStamp == null || stampOrNull.isAfter(latestStamp))) {
            latestStamp = stampOrNull;
        }
    }

    /**
     * Records that the peer answered a probe. The time last confirmed becomes the time at which that probe was sent.
     * An answer with an unknown identifier, or one that arrives after the probe timed out, is ignored.
     *
     * @param id the stanza identifier of the answer.
     * @param now the current time.
     * @param s the settings.
     * @return the actions to carry out.
     */
    List<Action> probeAnswered(String id, Instant now, FMUCSettings s) {
        // No probe is sent yet, so no answer can match one.
        return List.of();
    }

    /**
     * Records a failure of the link.
     *
     * @param cause the reason for the failure.
     * @param now the current time.
     * @param s the settings.
     * @return the actions to carry out.
     */
    List<Action> failure(String cause, Instant now, FMUCSettings s) {
        if (linkDeadline == null && phase != Phase.NOT_FEDERATED) {
            linkDeadline = now.plus(s.linkTimeout());
        }
        if (phase != Phase.FEDERATED) {
            return List.of();
        }
        lastCause = cause;
        if (role == Role.JOINING) {
            phase = Phase.WAITING;
            retryInterval = s.retryInitial();
            nextAttempt = now.plus(retryInterval);
        } else {
            phase = Phase.INTERRUPTED;
        }
        return List.of(new Interrupted(cause));
    }

    /**
     * Acts on every deadline that has passed: the join timeout, the retry, the confirmation delay, the probe timeout,
     * the idle probe and the link timeout.
     *
     * A join that timed out leaves the federation Waiting. A retry that is due clears the scheduled attempt: the
     * caller sends a join request and calls {@link #joinRequested(Instant, FMUCSettings)}, or ends the federation.
     *
     * @param now the current time.
     * @param s the settings.
     * @return the actions to carry out.
     */
    List<Action> tick(Instant now, FMUCSettings s) {
        final List<Action> actions = new ArrayList<>();
        if (phase == Phase.JOINING && joinDeadline != null && !now.isBefore(joinDeadline)) {
            actions.add(new JoinTimedOut());
            joinFailed("no complete answer within the join timeout", now, s);
        }
        if (phase == Phase.WAITING && nextAttempt != null && !now.isBefore(nextAttempt)) {
            nextAttempt = null;
            actions.add(new RetryJoin());
        }
        if (phase != Phase.FEDERATED && linkDeadline != null && !now.isBefore(linkDeadline)) {
            linkDeadline = null;
            final String cause = "the link timeout passed without the federation being re-established";
            if (role == Role.JOINED) {
                phase = Phase.NOT_FEDERATED;
                lastCause = cause;
            }
            actions.add(new Lost(cause));
        }
        return actions;
    }

    // --- The first-join marker (R15) --------------------------------------------------------------------------------

    /**
     * Records that the peer joined again with the first-join marker, or was read as joining again (R15, R16): the
     * occupants known through it now await confirmation. The deadline for confirming them counts from the failure
     * that interrupted the federation or, when there was none, from this request; a further request does not move it.
     *
     * @param occupants the real addresses of the occupants known through the peer.
     * @param now the current time.
     * @param s the settings.
     */
    void resetRequested(Collection<JID> occupants, Instant now, FMUCSettings s) {
        awaitingConfirmation.clear();
        awaitingConfirmation.addAll(occupants);
        if (confirmationDeadline == null) {
            confirmationDeadline = linkDeadline != null ? linkDeadline : now.plus(s.linkTimeout());
        }
    }

    /**
     * Returns whether an occupant known through the peer still awaits confirmation after a reset.
     *
     * @param occupant the real address of the occupant.
     * @return true when the occupant awaits confirmation.
     */
    boolean isAwaitingConfirmation(JID occupant) {
        return awaitingConfirmation.contains(occupant);
    }

    /**
     * Records that the peer announced an occupant again after a reset.
     *
     * @param occupant the real address of the occupant.
     */
    void confirmed(JID occupant) {
        awaitingConfirmation.remove(occupant);
    }

    /**
     * Returns whether a reset is in progress: the occupants that were not announced again have not yet been removed.
     *
     * @return true when a confirmation deadline is set.
     */
    boolean isConfirming() {
        return confirmationDeadline != null;
    }

    /**
     * Returns whether the deadline for confirming the occupants of a reset has passed.
     *
     * @param now the current time.
     * @return true when occupants that still await confirmation are to be removed.
     */
    boolean isConfirmationDue(Instant now) {
        return confirmationDeadline != null && !now.isBefore(confirmationDeadline);
    }

    /**
     * Ends a reset: returns the occupants that were not announced again, which the caller removes.
     *
     * @return the real addresses of the occupants that still awaited confirmation.
     */
    Set<JID> endConfirmation() {
        final Set<JID> result = new HashSet<>(awaitingConfirmation);
        clearConfirmation();
        return result;
    }

    private void clearConfirmation() {
        awaitingConfirmation.clear();
        confirmationDeadline = null;
    }
}
