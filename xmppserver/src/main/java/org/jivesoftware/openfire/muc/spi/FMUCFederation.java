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
import java.time.Instant;
import java.util.List;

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
        return Phase.NOT_FEDERATED;
    }

    /**
     * Returns what is known about the link.
     *
     * @return the state of the link.
     */
    Link getLink() {
        return Link.CONFIRMED;
    }

    /**
     * Returns the cause of the last change of phase.
     *
     * @return the cause, or null when the phase never changed.
     */
    String getLastCause() {
        return null;
    }

    /**
     * Returns the time at which anything was last received from the peer.
     *
     * @return the time, or null when nothing was received.
     */
    Instant getLastReceived() {
        return null;
    }

    /**
     * Returns the time at which the peer last confirmed the link: the time at which an answered probe was sent, or
     * the time at which a join completed.
     *
     * @return the time, or null when the peer never confirmed.
     */
    Instant getLastConfirmed() {
        return null;
    }

    /**
     * Returns the latest timestamp that the peer put on a presence or on a message that is not a subject change.
     *
     * @return the timestamp, or null when none was received.
     */
    Instant getLatestStamp() {
        return null;
    }

    /**
     * Returns the time at which the next join request is due.
     *
     * @return the time, or null when no attempt is scheduled.
     */
    Instant getNextAttempt() {
        return null;
    }

    /**
     * Returns the time at which the occupants of the peer are removed, unless a join completes first.
     *
     * @return the time, or null when no such deadline is set.
     */
    Instant getLinkDeadline() {
        return null;
    }

    /**
     * Records that a join request was sent: the phase becomes Joining and the join deadline is set.
     *
     * @param now the current time.
     * @param s the settings.
     */
    void joinRequested(Instant now, FMUCSettings s) {
        throw new UnsupportedOperationException("Not implemented yet.");
    }

    /**
     * Records that a join completed: the phase becomes Federated, the link Confirmed, the retry interval is reset and
     * the link deadline is cleared. Sets the time last confirmed to now.
     *
     * @param now the current time.
     * @return the time last confirmed as it was before this call, or null when there was none.
     */
    Instant joinCompleted(Instant now) {
        throw new UnsupportedOperationException("Not implemented yet.");
    }

    /**
     * Records that a join attempt failed: the phase becomes Waiting and the next attempt is scheduled.
     *
     * @param cause the reason for the failure.
     * @param now the current time.
     * @param s the settings.
     */
    void joinFailed(String cause, Instant now, FMUCSettings s) {
        throw new UnsupportedOperationException("Not implemented yet.");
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
        throw new UnsupportedOperationException("Not implemented yet.");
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
        throw new UnsupportedOperationException("Not implemented yet.");
    }

    /**
     * Records that something was received from the peer.
     *
     * @param now the current time.
     * @param stampOrNull the timestamp that the peer put on a presence or on a message that is not a subject change,
     *                    or null.
     */
    void received(Instant now, Instant stampOrNull) {
        throw new UnsupportedOperationException("Not implemented yet.");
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
        throw new UnsupportedOperationException("Not implemented yet.");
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
        throw new UnsupportedOperationException("Not implemented yet.");
    }

    /**
     * Acts on every deadline that has passed: the join timeout, the retry, the confirmation delay, the probe timeout,
     * the idle probe and the link timeout.
     *
     * @param now the current time.
     * @param s the settings.
     * @return the actions to carry out.
     */
    List<Action> tick(Instant now, FMUCSettings s) {
        throw new UnsupportedOperationException("Not implemented yet.");
    }
}
