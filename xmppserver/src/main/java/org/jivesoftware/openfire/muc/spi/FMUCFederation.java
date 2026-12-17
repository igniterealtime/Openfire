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

import java.io.Serializable;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The relationship between the local room and one other room over one FMUC link: the role of the local room, the
 * phase of the federation, and the bookkeeping of retries and of when a probe is due. The deadlines of the link (the
 * join timeout, the probe timeout, the link deadline and the confirmation deadline) are kept by its
 * {@link FMUCLinkSupervisor}, which measures them from the last progress that was seen.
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
    sealed interface Action permits Send, SendProbe, JoinTimedOut, RetryJoin, Interrupted, Lost, CloseStalledSession {}

    /**
     * Send the stanza to the peer: the stanza that the caller asked about.
     */
    record Send() implements Action {}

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
    record Interrupted(FMUCCause cause) implements Action {}

    /**
     * The link timeout passed without the federation being re-established: remove the occupants of the peer.
     *
     * @param cause the reason for the loss.
     */
    record Lost(FMUCCause cause) implements Action {}

    /**
     * A probe went unanswered for the probe timeout, and the federation failed (R91): close the outgoing
     * server-to-server session to the peer's domain, so that what the room sends next, which is at first the join
     * that re-establishes the federation, goes over a new connection. A session that was closed since the probe was
     * sent is left alone: the probe went over the session that was closed.
     *
     * @param probeSentAt when the probe that went unanswered was handed over for sending.
     */
    record CloseStalledSession(Instant probeSentAt) implements Action {}

    private final JID peer;
    private final Role role;

    private Phase phase = Phase.NOT_FEDERATED;
    private Link link = Link.CONFIRMED;
    private FMUCCause lastCause;
    private Instant lastReceived;
    private Instant lastConfirmed;
    private Instant latestStamp;

    /**
     * When the local room first asked to join the peer (joining side), or null when it never did.
     */
    private Instant firstAttempt;

    /**
     * Keeps the deadlines of the link, and whether the peer was heard from since the link last failed.
     */
    private final FMUCLinkSupervisor supervisor = new FMUCLinkSupervisor();

    /**
     * When the next attempt to join is due (joining side, Waiting only): a join request or, when the peer was not heard
     * from since the link failed, the probe that precedes one. Null while that probe awaits its answer.
     */
    private Instant nextAttempt;

    /**
     * Whether the peer was found not to implement FMUC (joining side): its server took a join request for an ordinary
     * join. The room then asks to join it no more until its federation settings change.
     */
    private boolean peerWithoutFmuc;

    /**
     * The nickname under which the room's ordinary occupant is still to leave a peer that does not implement FMUC,
     * because the sender refused the leave; null when no leave is owed.
     */
    private String owedOrdinaryLeave;

    /**
     * The interval that was used for the last retry, or null when the next failure is the first since the federation
     * was last established.
     */
    private Duration retryInterval;

    /**
     * The real addresses of the occupants known through the peer that await confirmation after the peer joined again
     * with the first-join marker (R15).
     */
    private final HashSet<JID> awaitingConfirmation = new HashSet<>();

    /**
     * When the first stanza was sent that no probe covers yet: one sent after the last probe was sent, or after the
     * federation was last established. Null when there is none. A probe is due once the confirmation delay has passed
     * since then (R54).
     */
    private Instant firstUncoveredSentAt;

    /**
     * When the first stanza was sent that the peer has not confirmed: the first sent since the link was last Confirmed.
     * Null while the link is Confirmed. Unlike {@link #firstUncoveredSentAt}, it stays set while the probe that covers
     * the stanza awaits its answer.
     */
    private Instant unconfirmedSince;

    /**
     * The announcement of a local occupant to the peer under a nickname, which the peer may refuse with a collision
     * until a deadline (R25).
     *
     * @param nickname the nickname under which the occupant was announced.
     * @param openUntil until when a collision for it is honoured.
     */
    private record Announcement(String nickname, Instant openUntil) implements Serializable {}

    /**
     * The local occupants that were announced to the peer since the peer last started to build its view of this room,
     * by real address, under the nickname of the last announcement. An entry stays after its deadline, so that an
     * update of the occupant does not open it again; it is removed when the occupant leaves or changes its nickname.
     */
    private final HashMap<JID, Announcement> announcements = new HashMap<>();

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
    FMUCCause getLastCause() {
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
     * Returns the time at which the peer last confirmed the link: the time at which an answered probe was sent or, on
     * the joined side, the time at which the peer last joined. On the joining side a join that completes does not set
     * it: the room sends its catch-up after the join, and what it sends back after a later failure is selected by this
     * time (R63), so it moves only when a probe that was sent after the catch-up is answered.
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
     * Takes up the latest timestamp that the room received from the peer before a restart (R64), as the one to hand back
     * as 'since' until a later one is received. A timestamp is kept only while none was received.
     *
     * @param stamp the timestamp that was stored.
     */
    void restoreLatestStamp(Instant stamp) {
        if (latestStamp == null) {
            latestStamp = stamp;
        }
    }

    /**
     * Returns the time at which the local room first asked to join the peer (R63).
     *
     * @return the time, or null when it never did.
     */
    Instant getFirstAttempt() {
        return firstAttempt;
    }

    /**
     * Returns the time at which the next attempt to join is due.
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
        return supervisor.getLinkDeadline();
    }

    /**
     * Returns whether any deadline is set, so that the federation needs to be told the time.
     *
     * A Federated federation always has one: its link is probed when it has been idle for the probe interval (R58).
     *
     * A federation that still owes the leave of the room's ordinary occupant has one too: the leave is sent again when
     * the room is next told the time, and nothing else sends it when the peer sends nothing more.
     *
     * @return true when the federation is Federated, a join, retry, probe, link or confirmation deadline is set, or a
     * leave is owed.
     */
    boolean hasDeadline() {
        return phase == Phase.FEDERATED || nextAttempt != null || owedOrdinaryLeave != null || supervisor.hasDeadline();
    }

    /**
     * Returns whether a probe with the given identifier awaits its answer.
     *
     * @param id a stanza identifier.
     * @return true when a probe with that identifier was sent, has not been answered, and has not timed out.
     */
    boolean isProbePending(String id) {
        return supervisor.isProbePending(id);
    }

    /**
     * Returns whether a probe awaits its answer.
     *
     * @return true when a probe was sent that has not been answered and has not timed out.
     */
    boolean hasPendingProbe() {
        return supervisor.hasPendingProbe();
    }

    /**
     * Clears the bookkeeping of probes: no probe awaits an answer and no stanza awaits a probe.
     */
    private void clearProbes() {
        supervisor.clearProbe();
        firstUncoveredSentAt = null;
    }

    /**
     * Clears the link deadline: the occupants of the peer were removed for another reason (a refusal), so there is
     * nothing left to remove when the link timeout passes.
     */
    void clearLinkDeadline() {
        supervisor.clearLinkDeadline();
    }

    /**
     * Records that a join request was sent: the phase becomes Joining and its answer is awaited. The join times out
     * when nothing has arrived of the answer for the join timeout (see {@link FMUCLinkSupervisor}).
     *
     * A link deadline that a failure or an end notice set does not pass while that answer makes progress (R57): once a
     * stanza of the answer has arrived, the occupants of the peer are not shown leaving while the join that keeps them
     * is under way. That grace is given once for each deadline; a request that nothing answers has none.
     *
     * @param now the current time.
     * @param s the settings.
     */
    void joinRequested(Instant now, FMUCSettings s) {
        if (firstAttempt == null) {
            firstAttempt = now;
        }
        phase = Phase.JOINING;
        nextAttempt = null;
        firstUncoveredSentAt = null;
        // The peer builds its view of this room again from the request and the catch-up, which announce every local
        // occupant again.
        announcements.clear();
        supervisor.joinRequested(now);
        supervisor.joiningWhileLinkDeadlineStands(s);
    }

    /**
     * Joining side, Waiting only: records that the answer to the last join request, of which nothing had arrived for
     * the join timeout, arrives again. The phase becomes Joining, as if the request had been sent now, without a new
     * request: the answer under way is awaited (R13), the scheduled attempt and any probe that precedes it are dropped,
     * and the join timeout counts from now. A link deadline that a failure or an end notice set is given the grace of
     * {@link #joinRequested(Instant, FMUCSettings)}, which starts at once.
     *
     * @param now the current time.
     * @param s the settings.
     */
    void joinResumed(Instant now, FMUCSettings s) {
        if (phase != Phase.WAITING || role != Role.JOINING) {
            return;
        }
        phase = Phase.JOINING;
        nextAttempt = null;
        supervisor.joinRequested(now);
        supervisor.joiningWhileLinkDeadlineStands(s);
        supervisor.answerProgressed(now);
    }

    /**
     * Records that a join completed: the phase becomes Federated, nothing awaits confirmation, the retry interval is
     * reset and the link deadline is cleared. On the joined side the time last confirmed becomes now. On the joining
     * side it is left as it was (see {@link #getLastConfirmed()}).
     *
     * @param now the current time.
     * @return the time last confirmed as it was before this call, or null when there was none.
     */
    Instant joinCompleted(Instant now) {
        final Instant before = established(now);
        supervisor.clearLinkDeadline();
        return before;
    }

    /**
     * Makes the federation Federated with nothing awaiting confirmation, and resets the retry interval and the probes.
     * The link deadline is left as it is. On the joined side the time last confirmed becomes now: the peer's request
     * arrived, and nothing that this room sent before it is sent back. On the joining side it is left as it was.
     *
     * @param now the current time.
     * @return the time last confirmed as it was before this call, or null when there was none.
     */
    private Instant established(Instant now) {
        final Instant before = lastConfirmed;
        phase = Phase.FEDERATED;
        link = Link.CONFIRMED;
        unconfirmedSince = null;
        retryInterval = null;
        nextAttempt = null;
        if (role == Role.JOINED) {
            lastConfirmed = now;
        }
        supervisor.joinEnded();
        clearProbes();
        return before;
    }

    /**
     * Joined side only: records that the peer joined again after this federation was interrupted, or while it was
     * Federated (R15). The phase becomes Federated, as {@link #joinCompleted(Instant)} makes it, but a link deadline
     * that a failure set is kept: that the peer's request arrived shows only that the link works towards this room. The
     * deadline is cleared once the peer shows that the answer reached it ({@link #peerActive(Instant)}, or an answered
     * probe); if it passes first, the federation is lost as if the peer had not joined again (R59). The deadline does
     * not pass before the join timeout has passed since the last progress of the answer, which is at first the
     * request, so that a slow answer does not lose the federation it re-establishes. That grace is given once for each
     * deadline, and a further request stops it moving, so that a peer that retries more often than the join timeout
     * cannot keep its occupants listed.
     *
     * @param now the current time.
     * @param s the settings.
     */
    void rejoined(Instant now, FMUCSettings s) {
        established(now);
        // The peer builds its view of this room again from the answer, which announces every local occupant again.
        announcements.clear();
        supervisor.answeringWhileLinkDeadlineStands(now, s);
    }

    /**
     * Records that the peer sent something that it sends only once it has the answer to its join request (a presence,
     * message or subject change other than a join request, or a probe): a link deadline kept by
     * {@link #rejoined(Instant, FMUCSettings)} is cleared, and a reset that is in progress has moved on.
     *
     * @param now the current time.
     */
    void peerActive(Instant now) {
        supervisor.peerActive(now, phase == Phase.FEDERATED);
    }

    /**
     * Records that a join attempt failed: the phase becomes Waiting and the next attempt is scheduled.
     *
     * @param cause the reason for the failure.
     * @param now the current time.
     * @param s the settings.
     */
    void joinFailed(FMUCCause cause, Instant now, FMUCSettings s) {
        lastCause = cause;
        phase = Phase.WAITING;
        supervisor.joinEnded();
        supervisor.joinFailedWhileLinkDeadlineStands();
        retryLater(now, s);
    }

    /**
     * Schedules the next attempt to join: after the initial retry interval when this is the first failure since the
     * federation was last established, otherwise after twice the last interval, up to the maximum (R14).
     *
     * @param now the current time.
     * @param s the settings.
     */
    private void retryLater(Instant now, FMUCSettings s) {
        if (retryInterval == null) {
            retryInterval = firstRetryInterval(s);
        } else {
            final Duration doubled = retryInterval.multipliedBy(2);
            retryInterval = doubled.compareTo(s.retryMax()) > 0 ? s.retryMax() : doubled;
        }
        nextAttempt = now.plus(retryInterval);
    }

    /**
     * Records that nothing can be assumed to pass through the link: something that was sent came back undelivered, or
     * could not be handed over for sending. The room probes the link before it asks to join again (R14).
     */
    void linkWentSilent() {
        supervisor.wentSilent();
    }

    /**
     * Joining side, Waiting only: records that the probe that precedes a join request failed (it came back
     * undelivered, or could not be handed over for sending). The next attempt is scheduled as after any failed attempt
     * (R14). The cause of the last change of phase is kept, as the phase does not change.
     *
     * @param now the current time.
     * @param s the settings.
     */
    void probeBeforeJoinFailed(Instant now, FMUCSettings s) {
        if (phase != Phase.WAITING || !supervisor.hasPendingProbe()) {
            return;
        }
        supervisor.clearProbe();
        supervisor.wentSilent();
        retryLater(now, s);
    }

    /**
     * Returns the interval before the first retry after a federation was last established: the initial retry interval,
     * but no longer than the maximum (R14).
     *
     * @param s the settings.
     * @return the interval.
     */
    private static Duration firstRetryInterval(FMUCSettings s) {
        return s.retryInitial().compareTo(s.retryMax()) > 0 ? s.retryMax() : s.retryInitial();
    }

    /**
     * Joining side: records that the peer does not implement FMUC, as its server took a join request for an ordinary
     * join. The federation is Not federated, and no attempt to join is made until {@link #settingsChanged()}.
     *
     * @param cause the reason.
     * @param now the current time.
     * @param s the settings.
     */
    void peerWithoutFmuc(FMUCCause cause, Instant now, FMUCSettings s) {
        ended(cause, false, false, now, s);
        peerWithoutFmuc = true;
    }

    /**
     * Returns whether the peer was found not to implement FMUC, so that the room is not to ask to join it.
     *
     * @return true when the room is not to ask to join the peer.
     */
    boolean isPeerWithoutFmuc() {
        return peerWithoutFmuc;
    }

    /**
     * Records that the room's ordinary occupant in a peer that does not implement FMUC is still to leave it, or, with
     * null, that it left.
     *
     * @param nicknameOrNull the nickname of that occupant, or null.
     */
    void owesOrdinaryLeave(String nicknameOrNull) {
        owedOrdinaryLeave = nicknameOrNull;
    }

    /**
     * Returns the nickname under which the room's ordinary occupant is still to leave a peer that does not implement
     * FMUC.
     *
     * @return the nickname, or null when no leave is owed.
     */
    String getOwedOrdinaryLeave() {
        return owedOrdinaryLeave;
    }

    /**
     * Records that the room's federation settings changed: a peer that was found not to implement FMUC may be asked to
     * join again.
     */
    void settingsChanged() {
        peerWithoutFmuc = false;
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
    void ended(FMUCCause cause, boolean retry, boolean keepOccupants, Instant now, FMUCSettings s) {
        lastCause = cause;
        supervisor.joinEnded();
        clearConfirmation();
        clearProbes();
        if (retry && role == Role.JOINING) {
            phase = Phase.WAITING;
            retryInterval = firstRetryInterval(s);
            nextAttempt = now.plus(retryInterval);
        } else {
            phase = Phase.NOT_FEDERATED;
            retryInterval = null;
            nextAttempt = null;
        }
        if (keepOccupants) {
            supervisor.keepOccupants(now, s);
        } else {
            supervisor.clearLinkDeadline();
        }
    }

    /**
     * Decides what to do with a stanza that the local room wants to send to the peer.
     *
     * While Federated the stanza is sent, and the link awaits confirmation: a probe follows once the confirmation delay
     * has passed since the first stanza that no probe covers (R54). Otherwise nothing is sent (R56), and nothing is
     * kept for sending again.
     *
     * @param now the current time.
     * @return the actions to carry out: a Send while federated, otherwise nothing.
     */
    List<Action> stanzaToSend(Instant now) {
        if (phase != Phase.FEDERATED) {
            return List.of();
        }
        if (firstUncoveredSentAt == null) {
            firstUncoveredSentAt = now;
        }
        if (unconfirmedSince == null) {
            unconfirmedSince = now;
        }
        link = Link.CONFIRMING;
        return List.of(new Send());
    }

    /**
     * Records that something was received from the peer.
     *
     * @param now the current time.
     * @param stampOrNull the timestamp that the peer put on a presence or on a message that is not a subject change,
     *                    or null.
     */
    void received(Instant now, Instant stampOrNull) {
        received(now, stampOrNull, true);
    }

    /**
     * Records that something was received from the peer that is no part of the answer to this room's join request,
     * such as a join request of the peer that this room refuses. It shows that the link carries stanzas, but does not
     * move the grace that the answer to a join request is given.
     *
     * @param now the current time.
     */
    void receivedOutsideTheAnswer(Instant now) {
        received(now, null, false);
    }

    private void received(Instant now, Instant stampOrNull, boolean partOfTheAnswer) {
        lastReceived = now;
        final boolean wasSilent = supervisor.isSilent();
        if (partOfTheAnswer) {
            supervisor.heard(now);
        } else {
            supervisor.heardOutsideTheAnswer(now);
        }
        if (partOfTheAnswer && role == Role.JOINING && phase == Phase.JOINING) {
            supervisor.answerProgressed(now);
        }
        if (phase == Phase.WAITING && wasSilent) {
            // The link was not heard from since it failed, and now is: the room need not wait any longer, nor for the
            // answer to a probe, before it asks to join again.
            supervisor.clearProbe();
            nextAttempt = now;
        }
        applied(now, stampOrNull);
    }

    /**
     * Records the timestamp of a stanza from the peer that the room applied: a presence, or a message that it delivered
     * or already held. The latest is handed back as 'since' at the next join (R62), so a message that the room dropped
     * must not count, or that join would not ask for it, nor for anything older, again.
     *
     * @param now the current time.
     * @param stampOrNull the timestamp that the peer put on the stanza, or null.
     */
    void applied(Instant now, Instant stampOrNull) {
        // A timestamp further ahead of this server's clock than R49 allows (FMUCLimits.MAX_CLOCK_AHEAD) is not kept: it would stay the latest for
        // good, and every later join would ask for history since a time that has not come (R62).
        if (stampOrNull != null && !FMUCPeerPolicy.isTooFarAhead(stampOrNull, now)
            && (latestStamp == null || stampOrNull.isAfter(latestStamp))) {
            latestStamp = stampOrNull;
        }
    }

    /**
     * Records that the peer answered a probe. The time last confirmed becomes the time at which that probe was sent.
     * An answer with an unknown identifier, or one that arrives after the probe timed out, is ignored.
     *
     * The answer is also something received from the peer, so the idle count starts again (R58). The link stays
     * awaiting confirmation when stanzas were sent after the probe; the next probe covers them.
     *
     * In the Waiting state the probe is the one that precedes a join request into a link that was not heard from
     * (R14): its answer shows that the link works, and the room asks to join again at once. Nothing is confirmed by
     * it, as there is no federation.
     *
     * @param id the stanza identifier of the answer.
     * @param now the current time.
     * @return true when the room is to send a join request now.
     */
    boolean probeAnswered(String id, Instant now) {
        if (!supervisor.isProbePending(id)) {
            return false;
        }
        final Instant sentAt = supervisor.probeAnswered();
        lastReceived = now;
        supervisor.heard(now);
        if (phase == Phase.WAITING) {
            nextAttempt = null;
            return true;
        }
        if (phase != Phase.FEDERATED) {
            return false;
        }
        // The link works both ways: a deadline kept after the peer joined again is no longer needed.
        supervisor.clearLinkDeadline();
        lastConfirmed = sentAt;
        link = firstUncoveredSentAt == null ? Link.CONFIRMED : Link.CONFIRMING;
        // What is still unconfirmed was sent after the probe.
        unconfirmedSince = firstUncoveredSentAt;
        return false;
    }

    /**
     * Records a failure of the link (R55). A Federated federation is interrupted at once (R56): the joining side
     * becomes Waiting and joins again after the initial retry interval, the joined side becomes Interrupted and waits
     * to be joined. The link deadline is set, so that the peer's occupants stay listed until the link timeout has
     * passed since this failure (R57, R59). A failure in any other phase changes nothing: in particular a further
     * failure of the same outage does not move the link deadline.
     *
     * @param cause the reason for the failure.
     * @param now the current time.
     * @param s the settings.
     * @return the actions to carry out: Interrupted when the federation was Federated and is interrupted, otherwise
     * nothing.
     */
    List<Action> failure(FMUCCause cause, Instant now, FMUCSettings s) {
        if (phase != Phase.FEDERATED) {
            return List.of();
        }
        return interrupt(cause, now, s);
    }

    /**
     * Interrupts a Federated federation (R56): see {@link #failure(String, Instant, FMUCSettings)}. The federation is
     * re-established by a join.
     *
     * @param cause the reason for the interruption.
     * @param now the current time.
     * @param s the settings.
     * @return the Interrupted action.
     */
    private List<Action> interrupt(FMUCCause cause, Instant now, FMUCSettings s) {
        supervisor.keepOccupants(now, s);
        supervisor.wentSilent();
        clearProbes();
        lastCause = cause;
        if (role == Role.JOINING) {
            phase = Phase.WAITING;
            retryInterval = firstRetryInterval(s);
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
     * A join of whose answer nothing arrived for the join timeout leaves the federation Waiting. An attempt that is due
     * clears the scheduled attempt. When the peer was heard from since the link last failed, the caller sends a join
     * request and calls {@link #joinRequested(Instant, FMUCSettings)}, or ends the federation. When it was not, a join
     * request sent earlier may still be on its way, and a new one would be answered in full as well: the caller sends
     * a probe instead, and the join request follows its answer ({@link #probeAnswered(String, Instant)}). A probe that
     * is not answered is one more failed attempt (R14).
     *
     * While Federated: a probe that was not answered within the probe timeout is a failure (R55), after which the caller
     * closes the outgoing session to the peer's server, so that the room starts again on a new connection (R91,
     * {@link CloseStalledSession}); otherwise, when no
     * probe awaits its answer, a probe is due once the confirmation delay has passed since the first stanza that no
     * probe covers (R54), or once nothing has been received from the peer, nor confirmed by it, for the probe interval
     * (R58). The caller sends the probe; the federation records it as sent at this time.
     *
     * The join timeout and the probe timeout are measured from the last progress seen (see {@link FMUCLinkSupervisor}).
     *
     * @param now the current time.
     * @param s the settings.
     * @return the actions to carry out.
     */
    List<Action> tick(Instant now, FMUCSettings s) {
        return tick(now, s, null);
    }

    /**
     * Acts on every deadline that has passed, as {@link #tick(Instant, FMUCSettings)} does, after taking note of when
     * repair traffic last moved on the link to the peer's server.
     *
     * @param now the current time.
     * @param s the settings.
     * @param linkProgress when the peer's server last confirmed a window of repair stanzas, or null when it never did.
     * @return the actions to carry out.
     */
    List<Action> tick(Instant now, FMUCSettings s, Instant linkProgress) {
        return tick(now, s, linkProgress, null);
    }

    /**
     * Acts on every deadline that has passed, as {@link #tick(Instant, FMUCSettings, Instant)} does, after also taking
     * note of the state of the outgoing server-to-server session that carries what the room sends to the peer (R90).
     *
     * While that session is detached and can still be resumed, what the room sent is held by it, so the join timeout,
     * the probe timeout and the link timeout do not pass, for at most the resumption hold of the settings (zero by
     * default, which holds nothing); once it is resumed, or the hold has passed, they run again (see
     * {@link FMUCLinkSupervisor#outgoingSession(FMUCLinkCloseSource.SessionState, Instant, Duration)}). A session that
     * is found detached is a close: a Federated federation for which no probe awaits its answer probes at once (R58).
     *
     * @param now the current time.
     * @param s the settings.
     * @param linkProgress when the peer's server last confirmed a window of repair stanzas, or null when it never did.
     * @param outgoingSession the state of the outgoing session to the peer's server, or null when it is not known,
     * which changes nothing.
     * @return the actions to carry out.
     */
    List<Action> tick(Instant now, FMUCSettings s, Instant linkProgress, FMUCLinkCloseSource.SessionState outgoingSession) {
        return tick(now, s, linkProgress, null, outgoingSession);
    }

    /**
     * Acts on every deadline that has passed, as
     * {@link #tick(Instant, FMUCSettings, Instant, FMUCLinkCloseSource.SessionState)} does, telling apart the two
     * kinds of repair traffic that are progress on the link (R83).
     *
     * The peer's server confirmed a window of the repair stanzas that this server sent it: the link works both ways,
     * and every deadline counts from then.
     *
     * The peer's server sent the ping that follows a window of its own: what the room awaits may wait behind that
     * window. The join timeout and the graces count from then. A probe that awaits its answer is given one further
     * probe timeout by such pings, and no more: its answer waits behind one window at most, and the pings do not show
     * that the probe arrives. When the connection that carries what this server sends has stalled, the peer's server
     * keeps sending windows and pings for as long as it has repairs to send, and the probe must still time out, so
     * that the connection is closed (R91).
     *
     * @param now the current time.
     * @param s the settings.
     * @param windowConfirmed when the peer's server last confirmed a window of repair stanzas, or null when it never
     * did.
     * @param windowPing when the peer's server last sent the ping that follows a window of its own repair stanzas, or
     * null when it never did.
     * @param outgoingSession the state of the outgoing session to the peer's server, or null when it is not known,
     * which changes nothing.
     * @return the actions to carry out.
     */
    List<Action> tick(Instant now, FMUCSettings s, Instant windowConfirmed, Instant windowPing, FMUCLinkCloseSource.SessionState outgoingSession) {
        linkProgressed(windowConfirmed, windowPing, s);
        final boolean foundDetached = supervisor.outgoingSession(outgoingSession, now, s.resumptionHold());
        final List<Action> actions = new ArrayList<>();
        if (phase == Phase.FEDERATED) {
            if (supervisor.hasPendingProbe()) {
                if (supervisor.isProbeOverdue(now, s)) {
                    // The probe is no longer answerable (R54). Its timeout does not pass while the deadlines are held
                    // (R90), so any hold has ended: the connection that it went over may be stalled, and the room
                    // starts again on a new one (R91).
                    final Instant probeSentAt = supervisor.getProbeSentAt();
                    clearProbes();
                    actions.addAll(failure(FMUCCause.PROBE_TIMEOUT, now, s));
                    actions.add(new CloseStalledSession(probeSentAt));
                }
            } else if (foundDetached || isProbeDue(now, s)) {
                actions.add(probe(now));
            }
        } else if (phase == Phase.WAITING && supervisor.hasPendingProbe() && supervisor.isProbeOverdue(now, s)) {
            probeBeforeJoinFailed(now, s);
        }
        if (phase == Phase.JOINING && supervisor.isJoinOverdue(now, s)) {
            actions.add(new JoinTimedOut());
            supervisor.wentSilent();
            joinFailed(FMUCCause.JOIN_TIMEOUT, now, s);
        }
        if (phase == Phase.WAITING && nextAttempt != null && !now.isBefore(nextAttempt)) {
            nextAttempt = null;
            if (supervisor.isSilent()) {
                actions.add(new SendProbe(supervisor.probeSent(now)));
            } else {
                actions.add(new RetryJoin());
            }
        }
        // A Federated joined side keeps a link deadline only after the peer joined again without yet showing that the
        // answer reached it (rejoined).
        if ((phase != Phase.FEDERATED || role == Role.JOINED) && supervisor.isLinkOverdue(now)) {
            supervisor.clearLinkDeadline();
            final FMUCCause cause = FMUCCause.LINK_TIMEOUT;
            if (role == Role.JOINED) {
                phase = Phase.NOT_FEDERATED;
                lastCause = cause;
            }
            actions.add(new Lost(cause));
        }
        return actions;
    }

    /**
     * Takes note of when repair traffic last moved on the link to the peer's server (R83), without acting on any
     * deadline: the deadlines of the link count from that progress, as
     * {@link #tick(Instant, FMUCSettings, Instant, Instant, FMUCLinkCloseSource.SessionState)} describes. A caller that
     * reads a deadline before it invokes tick, as for the occupants that await confirmation after a reset
     * ({@link #isConfirmationDue(Instant)}), invokes this first, so that progress which came in time is counted.
     * Taking note of the same progress again changes nothing.
     *
     * @param windowConfirmed when the peer's server last confirmed a window of repair stanzas, or null when it never
     * did.
     * @param windowPing when the peer's server last sent the ping that follows a window of its own repair stanzas, or
     * null when it never did.
     * @param s the settings.
     */
    void linkProgressed(Instant windowConfirmed, Instant windowPing, FMUCSettings s) {
        supervisor.linkProgress(windowConfirmed);
        supervisor.peerServerPinged(windowPing, s.probeTimeout());
    }

    /**
     * Records that a server-to-server session with the peer's server closed, or ended.
     *
     * A session of either direction that closed (R58): a Federated federation for which no probe awaits its answer
     * probes the link at once, so that a peer whose server stopped or crashed is found out without waiting for the
     * probe interval. The probe awaits its answer as any other: unanswered within the probe timeout it is a failure
     * (R55), answered it confirms the link (R54).
     *
     * The outgoing session, which carries what the room sends, ended: a hold that its detachment began ends (R90), and a
     * probe that awaits its answer and was held by the session while it was detached is lost with it. A connection that
     * closed, of a session that may still be resumed, ends no hold and loses no probe. A Federated
     * federation, or a Waiting one that probes before it joins again, sends a new probe at once in its place, whose
     * probe timeout counts from now.
     *
     * The outgoing session ended, rather than only lost a connection that Stream Management may replace: whatever went
     * over it and that the peer has not confirmed may be lost with it, and an answer to a probe sent now would come
     * over a new connection and confirm it all the same. A Federated federation with anything unconfirmed is therefore
     * interrupted (R55), so that a join repairs it. With nothing unconfirmed, nothing can be lost: a probe that awaits
     * its answer went over the session that ended, and a new one is sent at once in its place.
     *
     * This server closed that outgoing session because a probe sent over it went unanswered (R91), which ends it: only
     * what was sent no later than the time at which the session was seen to have closed went over the closed
     * connection. A federation is interrupted when
     * something that it sent by then is unconfirmed, and a probe that awaits its answer is replaced when it was sent by
     * then, so that several rooms federated with rooms of one server do not each wait out the probe timeout on a
     * connection that one of them found stalled. A further notice of the same close finds nothing sent by then, and
     * changes nothing. A hold, and a probe held by a detached session, that began only after that close belong to the
     * session that replaced the closed one, and are left as they are.
     *
     * In any other phase nothing is done.
     *
     * @param now the current time.
     * @param outgoing whether the session was the outgoing session of this server.
     * @param closedForStallAt when the session that this server closed because a probe went unanswered was seen to
     * have closed, or null when it closed for any other reason.
     * @param ended whether the session ended; false when only its connection closed, which Stream Management may
     * replace by resuming the session.
     * @param s the settings.
     * @return the actions to carry out: a SendProbe, an Interrupted, or nothing.
     */
    List<Action> serverSessionClosed(Instant now, boolean outgoing, Instant closedForStallAt, boolean ended, FMUCSettings s) {
        final boolean outgoingEnded = outgoing && (ended || closedForStallAt != null);
        if (outgoingEnded && phase == Phase.FEDERATED && link == Link.CONFIRMING && unconfirmedSince != null
            && (closedForStallAt == null || !unconfirmedSince.isAfter(closedForStallAt))) {
            supervisor.outgoingSessionEnded(now, closedForStallAt);
            return interrupt(FMUCCause.OUTGOING_SESSION_ENDED, now, s);
        }
        final boolean sentOverTheSessionThatEnded = outgoingEnded && supervisor.hasPendingProbe()
            && (closedForStallAt == null || supervisor.isProbeSentBy(closedForStallAt));
        // Only the end of the session ends a hold: a connection that closed may still be replaced by resuming the
        // session, which then delivers the probe that it holds.
        final boolean probeLost = outgoingEnded && (supervisor.outgoingSessionEnded(now, closedForStallAt) | sentOverTheSessionThatEnded);
        if (phase == Phase.FEDERATED && (probeLost || !supervisor.hasPendingProbe())) {
            return List.of(probe(now));
        }
        if (phase == Phase.WAITING && probeLost) {
            return List.of(new SendProbe(supervisor.probeSent(now)));
        }
        return List.of();
    }

    /**
     * Returns whether the deadlines of this federation are held, because the outgoing session to the peer's server is
     * detached and can still be resumed (R90).
     *
     * @return true while the deadlines are held.
     */
    boolean isHeldForResumption() {
        return supervisor.isHeldForResumption();
    }

    /**
     * Records that a probe is sent now, covering everything sent before it, and returns the action that sends it.
     *
     * @param now the current time.
     * @return the SendProbe action.
     */
    private SendProbe probe(Instant now) {
        final String id = supervisor.probeSent(now);
        // The probe covers everything sent before it.
        firstUncoveredSentAt = null;
        return new SendProbe(id);
    }

    /**
     * Returns whether a probe is due, when none awaits its answer: the confirmation delay has passed since the first
     * stanza that no probe covers (R54), or nothing has been received from the peer, nor confirmed by it, for the probe
     * interval (R58).
     *
     * @param now the current time.
     * @param s the settings.
     * @return true when a probe is to be sent.
     */
    private boolean isProbeDue(Instant now, FMUCSettings s) {
        if (firstUncoveredSentAt != null && !now.isBefore(firstUncoveredSentAt.plus(s.confirmDelay()))) {
            return true;
        }
        Instant lastHeard = lastReceived;
        if (lastConfirmed != null && (lastHeard == null || lastConfirmed.isAfter(lastHeard))) {
            lastHeard = lastConfirmed;
        }
        return lastHeard != null && !now.isBefore(lastHeard.plus(s.probeInterval()));
    }

    // --- The first-join marker (R15) --------------------------------------------------------------------------------

    /**
     * Records that the peer joined again with the first-join marker, or was read as joining again (R15, R16): the
     * occupants known through it now await confirmation. The deadline for confirming them is the link timeout counted
     * from the failure that interrupted the federation or, when there was none, from this request; in either case it
     * does not pass before the join timeout has passed since the last progress of the reset (at first this request,
     * then whatever the peer sends or its server confirms), so that the peer has the time to announce them again. A
     * further request does not move it.
     *
     * @param occupants the real addresses of the occupants known through the peer.
     * @param now the current time.
     * @param s the settings.
     */
    void resetRequested(Collection<JID> occupants, Instant now, FMUCSettings s) {
        awaitingConfirmation.clear();
        awaitingConfirmation.addAll(occupants);
        supervisor.resetRequested(now, s);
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
     * Records that a local occupant was announced to the peer under a nickname: in a join request, a join answer, a
     * catch-up, or live as it joined or changed its nickname. The peer may refuse it with a collision until the given
     * deadline (R25). An occupant already announced under that nickname keeps its deadline, so that an update does not
     * open the announcement again; with {@code reopen}, its deadline moves to the given one when that is later.
     *
     * @param occupant the real address of the local occupant.
     * @param nickname the nickname under which it was announced.
     * @param openUntil until when a collision for it is honoured.
     * @param reopen true to extend the deadline of an occupant already announced under that nickname.
     */
    void announced(JID occupant, String nickname, Instant openUntil, boolean reopen) {
        final Announcement known = announcements.get(occupant);
        if (known != null && FMUCHandler.sameNickname(known.nickname(), nickname)) {
            if (reopen && openUntil.isAfter(known.openUntil())) {
                announcements.put(occupant, new Announcement(known.nickname(), openUntil));
            }
            return;
        }
        announcements.put(occupant, new Announcement(nickname, openUntil));
    }

    /**
     * Records that a local occupant left, or was announced leaving its nickname, so that its next announcement opens
     * again.
     *
     * @param occupant the real address of the local occupant.
     */
    void announcedLeaving(JID occupant) {
        announcements.remove(occupant);
    }

    /**
     * Returns whether the peer may still refuse the announcement of a local occupant under a nickname with a collision
     * (R25): the occupant was announced to it under that nickname, and the deadline of that announcement has not
     * passed.
     *
     * @param occupant the real address of the local occupant.
     * @param nickname the nickname that the collision names.
     * @param now the current time.
     * @return true when a collision for the occupant is honoured.
     */
    boolean isAnnouncementOpen(JID occupant, String nickname, Instant now) {
        final Announcement known = announcements.get(occupant);
        return known != null && FMUCHandler.sameNickname(known.nickname(), nickname) && now.isBefore(known.openUntil());
    }

    /**
     * Returns whether a reset is in progress: the occupants that were not announced again have not yet been removed.
     *
     * @return true when a confirmation deadline is set.
     */
    boolean isConfirming() {
        return supervisor.isConfirming();
    }

    /**
     * Returns whether the deadline for confirming the occupants of a reset has passed.
     *
     * @param now the current time.
     * @return true when occupants that still await confirmation are to be removed.
     */
    boolean isConfirmationDue(Instant now) {
        return supervisor.isConfirmationDue(now);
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
        supervisor.clearConfirmation();
    }
}
