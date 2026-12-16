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
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Supervises the link that carries one federation: it keeps the deadlines that decide when the link, or an exchange
 * over it, is given up, and whether the peer has been heard from since the link last failed. The phase of the
 * federation and its retries are kept by {@link FMUCFederation}, which asks this class whether a deadline has passed.
 *
 * Every deadline is measured from the last progress that was seen, so that a slow link is told apart from a dead one:
 * an exchange is given up when nothing has moved for the length of the timeout, however long the exchange takes.
 * Progress is one of two things.
 *
 * A stanza received from the peer room ({@link #heard(Instant)}).
 *
 * Repair traffic moving on the link to the peer's server: the peer's server confirmed a window of the repair stanzas
 * that this server sent it ({@link #linkProgress(Instant)}), or sent the ping that follows a window of its own
 * ({@link #peerServerPinged(Instant, Duration)}). Either
 * shows that the link carries a repair that is paced, behind which the stanzas of this federation wait: the room's
 * probe behind the answer that the room is sending, the answer to the room's join request behind the answers that the
 * peer's server sends to other rooms. A confirmation crossed the link both ways. A ping of the peer's server shows only
 * that its server sends, so it moves a probe's timeout no further than one probe timeout beyond the probe.
 *
 * The deadlines are:
 *
 * The join timeout: how long nothing may arrive of the answer to a join request.
 *
 * The probe timeout: how long a probe may go unanswered while nothing else shows progress.
 *
 * The link deadline: when the occupants of the peer are removed after a failure, unless a join completes first. It is
 * counted from the failure and does not move with progress, since it bounds how long occupants are shown people who
 * cannot hear them. On the joined side it is extended, once, while the answer to a peer that joined again is on its
 * way to that peer.
 *
 * The confirmation deadline: when the occupants that a peer did not announce again after it joined again are removed.
 *
 * While the outgoing server-to-server session that carries what the room sends to the peer is detached, and Stream
 * Management can still resume it, what the room sent is held by that session and is delivered when it is resumed. The
 * join timeout, the probe timeout and the link deadline can then be held ({@link #outgoingSession}), for at most the
 * resumption hold, which is zero (no hold) by default: they do not pass, and when the session is resumed, or the hold
 * has passed, the join and probe timeouts count from then and the link deadline is moved on by the time it was held.
 * When the session ends without being resumed, the hold ends too ({@link #outgoingSessionEnded(Instant, Instant)}). With no
 * hold, a peer whose server stopped or crashed is found out as quickly as without Stream Management, at the cost of
 * a failure, and its occupants shown leaving, when a link is down for longer than the probe and link timeouts but
 * resumed.
 *
 * An instance performs no I/O and reads no clock, and holds serialisable values only, as the federation that owns it
 * does. Instances are not thread safe: they are to be used while holding the lock of the room that they belong to.
 *
 * @author Matthew Vivian
 */
final class FMUCLinkSupervisor implements Serializable
{
    private static final long serialVersionUID = 1L;

    /**
     * The last progress of the join that is in progress, which is at first the time of the join request, or null when
     * no answer to a join request is awaited.
     */
    private Instant joinProgress;

    /**
     * The identifier of the probe that awaits its answer, or null when none does.
     */
    private String probeId;

    /**
     * When the probe that awaits its answer was handed over for sending, or null when none does.
     */
    private Instant probeSentAt;

    /**
     * The last progress since the probe that awaits its answer was handed over, which is at first that time, or null
     * when no probe awaits its answer.
     */
    private Instant probeProgress;

    /**
     * True when nothing was heard from the peer room since the link last failed, or since a join request went
     * unanswered. Whatever was sent into such a link may still be on its way, or lost.
     */
    private boolean silent;

    /**
     * When the occupants of the peer are removed, unless a join completes first, as counted from the failure or end
     * notice; null when no such deadline is set.
     */
    private Instant linkDeadline;

    /**
     * The last progress of the answer to a join that began while the link deadline was set; null when there is no such
     * answer. On the joined side it is at first the time of the peer's request, on the joining side the time at which
     * the first stanza of the answer arrived. The link deadline does not pass before {@link #graceFor} has passed
     * since then.
     */
    private Instant graceProgress;

    /**
     * How long after {@link #graceProgress} the link deadline passes at the earliest: the join timeout.
     */
    private Duration graceFor;

    /**
     * Joining side: the grace that the first stanza of the answer to the join request starts, or null when the request
     * was offered none.
     */
    private Duration graceOffered;

    /**
     * Whether the grace has moved the link deadline, after which a further request no longer starts one.
     */
    private boolean graced;

    /**
     * Whether the peer asked to join once more after the grace was given, after which the grace no longer moves: a peer
     * that retries cannot keep its occupants listed.
     */
    private boolean graceFrozen;

    /**
     * When the occupants that still await confirmation after a reset are removed, as counted from the failure or the
     * request; null when no reset is in progress.
     */
    private Instant confirmationDeadline;

    /**
     * The last progress of the reset that is in progress, which is at first the time of the request that started it.
     * The confirmation deadline does not pass before {@link #confirmationFor} has passed since then.
     */
    private Instant confirmationProgress;

    /**
     * How long after {@link #confirmationProgress} the confirmation deadline passes at the earliest.
     */
    private Duration confirmationFor;

    /**
     * Whether the peer asked to join once more during the reset, after which only what the peer room itself sends
     * moves the confirmation deadline.
     */
    private boolean confirmationFrozen;

    /**
     * Whether the deadlines are held, because the outgoing session to the peer's server was last found detached while
     * it could still be resumed, and the resumption hold has not passed since.
     */
    private boolean held;

    /**
     * While {@link #held}, when the hold began; null otherwise.
     */
    private Instant heldSince;

    /**
     * While {@link #held}, when the hold ends at the latest, as the resumption hold last read gives it; null otherwise.
     */
    private Instant heldUntil;

    /**
     * Whether the resumption hold passed while the outgoing session was detached: the deadlines are not held again
     * until the session is found attached, or ended, or not found.
     */
    private boolean holdSpent;

    /**
     * While {@link #held}, and the link deadline is set, the time from which the link deadline has not run; null
     * otherwise.
     */
    private Instant linkDeadlineHeldFrom;

    /**
     * Whether the outgoing session to the peer's server was last found detached, whether or not it could still be
     * resumed.
     */
    private boolean sessionDetached;

    /**
     * While {@link #sessionDetached}, when the session was found detached; null otherwise.
     */
    private Instant detachedSince;

    /**
     * Whether the probe that awaits its answer was handed over while the outgoing session was detached, or waited while
     * it was: the session holds that probe, which is lost should the session end without being resumed.
     */
    private boolean probeInDetachedSession;

    // --- Progress ---------------------------------------------------------------------------------------------------

    /**
     * Records that a stanza was received from the peer room. The link is no longer silent, and the join timeout and
     * the probe timeout count from now.
     *
     * @param now the current time.
     */
    void heard( @Nonnull final Instant now )
    {
        heardOutsideTheAnswer( now );
        joinProgress = moved( joinProgress, now );
    }

    /**
     * Records that a stanza was received from the peer room that is no part of the answer to this room's join request,
     * such as a join request of the peer that this room refuses. The link is no longer silent, and the probe timeout
     * counts from now; the join timeout does not move, so that a peer that keeps sending such stanzas cannot keep a
     * join that is not answered in progress.
     *
     * @param now the current time.
     */
    void heardOutsideTheAnswer( @Nonnull final Instant now )
    {
        silent = false;
        probeProgress = moved( probeProgress, now );
    }

    /**
     * Records when repair traffic last moved on the link to the peer's server. Every deadline that awaits something
     * that travels behind repair traffic counts from that time, when it is later than the progress already seen.
     *
     * @param at when the peer's server last confirmed a window of repair stanzas or sent the ping that follows one of
     * its own, or null when it never did.
     */
    void linkProgress( @Nullable final Instant at )
    {
        if ( at == null ) {
            return;
        }
        joinProgress = moved( joinProgress, at );
        probeProgress = moved( probeProgress, at );
        if ( !graceFrozen ) {
            graceProgress = moved( graceProgress, at );
            if ( isGraceBeyondTheDeadline() ) {
                graced = true;
            }
        }
        // Progress that came only once the deadline of the reset had passed does not move it: the occupants that were
        // not announced again by then are removed, whichever of the progress and the deadline is looked at first.
        if ( !confirmationFrozen && !isConfirmationDue( at ) ) {
            confirmationProgress = moved( confirmationProgress, at );
        }
    }

    /**
     * Records when the peer's server last sent the ping that follows a window of its own repair stanzas. The join
     * timeout, the grace and the reset count from that time as from any repair traffic ({@link #linkProgress(Instant)}):
     * what they await may wait behind the repairs that the peer's server is sending. The probe timeout counts from it
     * too, but from no later than one probe timeout after the probe was handed over. The answer to a probe waits
     * behind one window at most, and the pings do not show that the probe arrived: when the connection that carries
     * what this server sends has stalled, the peer's server gets no answer to its pings and sends a window and a ping
     * at each of its probe timeouts for as long as it has repairs, which must not keep the probe from timing out.
     *
     * @param at when the peer's server last sent such a ping, or null when it never did.
     * @param probeTimeout the probe timeout.
     */
    void peerServerPinged( @Nullable final Instant at, @Nonnull final Duration probeTimeout )
    {
        if ( at == null ) {
            return;
        }
        final Instant probeMark = probeProgress;
        linkProgress( at );
        if ( probeMark != null && probeSentAt != null ) {
            final Instant latest = probeSentAt.plus( probeTimeout );
            probeProgress = moved( probeMark, at.isAfter( latest ) ? latest : at );
        }
    }

    /**
     * Returns a mark of progress moved to a later time. A mark that is not set stays unset: nothing awaits progress.
     */
    @Nullable
    private static Instant moved( @Nullable final Instant mark, @Nonnull final Instant to )
    {
        return mark != null && to.isAfter( mark ) ? to : mark;
    }

    // --- The outgoing session (R90) ---------------------------------------------------------------------------------

    /**
     * Takes note of the state of the outgoing server-to-server session that carries what the room sends to the peer,
     * as found now.
     *
     * Detached, and resumable: the deadlines are held, for at most the resumption hold from when the session was found
     * detached. While they are held, the join timeout and the probe timeout count from now, as from progress, and the
     * link deadline stops running. Once the hold has passed, they run from the end of the hold, as when the session is
     * resumed, and they are not held again while the session stays detached. With a resumption hold of zero, the
     * default, nothing is held, and the deadlines run as without Stream Management. A probe that awaits its answer is
     * held by the session either way.
     *
     * Attached: a hold ends, as the session was resumed, and what it held is delivered: the join timeout and the probe
     * timeout count from now, and the link deadline is moved on by the time that it was held.
     *
     * Detached but no longer resumable, or not found: a hold ends as when the session is resumed, so that a session
     * that is about to end, or whose end was not reported, never keeps the deadlines from passing. A probe held by the
     * session is still taken to be in it, until its end is reported ({@link #outgoingSessionEnded(Instant, Instant)}).
     *
     * @param state the state of the session, or null when it is not known, which changes nothing but ends a hold that
     * has passed.
     * @param now the current time.
     * @param hold the resumption hold: how long, at most, the deadlines are held; zero holds nothing.
     * @return true when the session is found detached now and was not when last looked at: a close of its connection,
     * which a Federated federation answers with a probe (R58).
     */
    boolean outgoingSession( @Nullable final FMUCLinkCloseSource.SessionState state, @Nonnull final Instant now, @Nonnull final Duration hold )
    {
        if ( held ) {
            // The hold as now set: a change of the setting applies to a hold in progress.
            heldUntil = heldSince.plus( hold.isNegative() ? Duration.ZERO : hold );
            if ( !now.isBefore( heldUntil ) ) {
                release( heldUntil );
                holdSpent = true;
            }
        }
        if ( state == null ) {
            return false;
        }
        switch ( state ) {
            case RESUMABLE: {
                final boolean found = !sessionDetached;
                foundDetached( now );
                probeInDetachedSession |= probeId != null;
                if ( !held && !holdSpent && hold.compareTo( Duration.ZERO ) > 0 ) {
                    held = true;
                    heldSince = now;
                    heldUntil = now.plus( hold );
                    linkDeadlineHeldFrom = linkDeadline != null ? now : null;
                }
                if ( held ) {
                    joinProgress = moved( joinProgress, now );
                    probeProgress = moved( probeProgress, now );
                }
                return found;
            }
            case DETACHED: {
                final boolean found = !sessionDetached;
                foundDetached( now );
                probeInDetachedSession |= probeId != null;
                release( now );
                return found;
            }
            case ATTACHED:
                sessionDetached = false;
                detachedSince = null;
                probeInDetachedSession = false;
                holdSpent = false;
                release( now );
                return false;
            default:
                sessionDetached = false;
                detachedSince = null;
                holdSpent = false;
                release( now );
                return false;
        }
    }

    private void foundDetached( @Nonnull final Instant now )
    {
        if ( !sessionDetached ) {
            sessionDetached = true;
            detachedSince = now;
        }
    }

    /**
     * Records that the outgoing session to the peer's server ended. A hold ends, as when the session can no longer be
     * resumed.
     *
     * The notice of an end can reach the room after the session that replaced the one that ended was itself found
     * detached. The hold, and the probe held by a detached session, then belong to the replacement, and are left as
     * they are: a session that was found detached only after the given session had closed is another session.
     *
     * @param now the current time.
     * @param closedAtOrNull when the session that ended was seen to have closed, when that is known (a session that
     * this server closed because a probe went unanswered, R91), or null.
     * @return true when a probe awaits its answer that the session held while it was detached: it is lost with the
     * session, and is to be sent again.
     */
    boolean outgoingSessionEnded( @Nonnull final Instant now, @Nullable final Instant closedAtOrNull )
    {
        if ( closedAtOrNull != null && sessionDetached && detachedSince != null && detachedSince.isAfter( closedAtOrNull ) ) {
            return false;
        }
        final boolean lost = probeInDetachedSession && probeId != null;
        probeInDetachedSession = false;
        sessionDetached = false;
        detachedSince = null;
        holdSpent = false;
        release( now );
        return lost;
    }

    /**
     * Returns whether the deadlines are held, because the outgoing session to the peer's server is detached and can
     * still be resumed.
     *
     * @return true while the deadlines are held.
     */
    boolean isHeldForResumption()
    {
        return held;
    }

    /**
     * Ends a hold, if one is in effect, at the given time or at the end of the hold, whichever is earlier: the join and
     * probe timeouts count from then, and the link deadline is moved on by the time that it was held.
     */
    private void release( @Nonnull final Instant now )
    {
        if ( !held ) {
            return;
        }
        final Instant at = heldUntil != null && heldUntil.isBefore( now ) ? heldUntil : now;
        held = false;
        heldSince = null;
        heldUntil = null;
        if ( linkDeadline != null && linkDeadlineHeldFrom != null && at.isAfter( linkDeadlineHeldFrom ) ) {
            linkDeadline = linkDeadline.plus( Duration.between( linkDeadlineHeldFrom, at ) );
        }
        linkDeadlineHeldFrom = null;
        joinProgress = moved( joinProgress, at );
        probeProgress = moved( probeProgress, at );
    }

    /**
     * Records that nothing can be assumed to pass through the link: a failure was seen, or a join request went
     * unanswered.
     */
    void wentSilent()
    {
        silent = true;
    }

    /**
     * Returns whether nothing was heard from the peer room since the link last failed or a join request went
     * unanswered. A room does not send a join request into such a link: it probes the link first.
     *
     * @return true when the link is to be probed before the room joins again.
     */
    boolean isSilent()
    {
        return silent;
    }

    // --- The join timeout -------------------------------------------------------------------------------------------

    /**
     * Records that a join request was sent, and its answer is awaited from now. No probe is awaited any more.
     *
     * @param now the current time.
     */
    void joinRequested( @Nonnull final Instant now )
    {
        joinProgress = now;
        clearProbe();
    }

    /**
     * Records that no answer to a join request is awaited any more.
     */
    void joinEnded()
    {
        joinProgress = null;
    }

    /**
     * Returns whether the join that is in progress is to be given up: nothing arrived from the peer room, and no repair
     * traffic moved on the link to its server, for the join timeout.
     *
     * @param now the current time.
     * @param s the settings.
     * @return true when an answer is awaited, the join timeout has passed since the last progress, and the deadlines
     * are not held (R90).
     */
    boolean isJoinOverdue( @Nonnull final Instant now, @Nonnull final FMUCSettings s )
    {
        return !held && joinProgress != null && !now.isBefore( joinProgress.plus( s.joinTimeout() ) );
    }

    // --- The probe timeout ------------------------------------------------------------------------------------------

    /**
     * Records that a probe is handed over for sending now.
     *
     * @param now the current time.
     * @return the stanza identifier of the probe.
     */
    @Nonnull
    String probeSent( @Nonnull final Instant now )
    {
        probeId = FMUCStanzas.PROBE_ID_PREFIX + UUID.randomUUID();
        probeSentAt = now;
        probeProgress = now;
        probeInDetachedSession = sessionDetached;
        return probeId;
    }

    /**
     * Returns whether a probe awaits its answer.
     *
     * @return true when a probe was sent that has not been answered and has not timed out.
     */
    boolean hasPendingProbe()
    {
        return probeId != null;
    }

    /**
     * Returns whether the probe with the given identifier awaits its answer.
     *
     * @param id a stanza identifier.
     * @return true when the probe that awaits its answer has that identifier.
     */
    boolean isProbePending( @Nullable final String id )
    {
        return probeId != null && probeId.equals( id );
    }

    /**
     * Returns when the probe that awaits its answer was handed over for sending.
     *
     * @return the time, or null when no probe awaits its answer.
     */
    @Nullable
    Instant getProbeSentAt()
    {
        return probeSentAt;
    }

    /**
     * Returns whether a probe awaits its answer that was handed over for sending no later than the given time.
     *
     * @param at a time.
     * @return true when a probe awaits its answer and was handed over at or before that time.
     */
    boolean isProbeSentBy( @Nonnull final Instant at )
    {
        return probeId != null && probeSentAt != null && !probeSentAt.isAfter( at );
    }

    /**
     * Records that the probe that awaits its answer was answered.
     *
     * @return the time at which that probe was handed over for sending, or null when none awaited its answer.
     */
    @Nullable
    Instant probeAnswered()
    {
        final Instant sentAt = probeSentAt;
        clearProbe();
        return sentAt;
    }

    /**
     * Forgets the probe that awaits its answer, if any.
     */
    void clearProbe()
    {
        probeId = null;
        probeSentAt = null;
        probeProgress = null;
        probeInDetachedSession = false;
    }

    /**
     * Returns whether the probe that awaits its answer is to be given up: it was not answered, nothing else arrived
     * from the peer room, and no repair traffic moved on the link to its server, for the probe timeout.
     *
     * @param now the current time.
     * @param s the settings.
     * @return true when a probe awaits its answer, the probe timeout has passed since the last progress, and the
     * deadlines are not held (R90).
     */
    boolean isProbeOverdue( @Nonnull final Instant now, @Nonnull final FMUCSettings s )
    {
        return !held && probeProgress != null && !now.isBefore( probeProgress.plus( s.probeTimeout() ) );
    }

    // --- The link deadline ------------------------------------------------------------------------------------------

    /**
     * Sets the link deadline, the link timeout from now, unless one is set: a further failure or end notice does not
     * move it.
     *
     * @param now the current time.
     * @param s the settings.
     */
    void keepOccupants( @Nonnull final Instant now, @Nonnull final FMUCSettings s )
    {
        if ( linkDeadline == null ) {
            clearLinkDeadline();
            linkDeadline = now.plus( s.linkTimeout() );
            // Set during a hold (R90): it runs only once the hold ends.
            linkDeadlineHeldFrom = held ? now : null;
        }
    }

    /**
     * Clears the link deadline: a join completed, or the occupants of the peer were removed for another reason.
     */
    void clearLinkDeadline()
    {
        linkDeadline = null;
        linkDeadlineHeldFrom = null;
        graceProgress = null;
        graceFor = null;
        graceOffered = null;
        graced = false;
        graceFrozen = false;
    }

    /**
     * Joined side: records that the peer joined again and is being sent the answer, while the link deadline is set.
     * That the request arrived shows only that the link works towards this room, so the deadline is kept; but it does
     * not pass before the join timeout has passed since the last progress of that answer, which is at first the
     * request, so that a slow answer does not lose the federation that it re-establishes. A further request after the
     * grace has moved the deadline starts no new grace and stops the grace moving.
     *
     * @param now the current time.
     * @param s the settings.
     */
    void answeringWhileLinkDeadlineStands( @Nonnull final Instant now, @Nonnull final FMUCSettings s )
    {
        if ( linkDeadline == null ) {
            return;
        }
        if ( graced ) {
            graceFrozen = true;
            return;
        }
        graceProgress = now;
        graceFor = s.joinTimeout();
        graceFrozen = false;
        graced = isGraceBeyondTheDeadline();
    }

    /**
     * Joining side: records that the room asked to join again while the link deadline is set. The occupants of the
     * peer are not removed while the answer to that request makes progress: once a stanza of the answer has arrived
     * before the deadline passed, the deadline does not pass before the join timeout has passed since the last
     * progress of the answer. A request that nothing answers changes nothing: the deadline passes as it was set. As on
     * the joined side, the grace is given once for each deadline.
     *
     * @param s the settings.
     */
    void joiningWhileLinkDeadlineStands( @Nonnull final FMUCSettings s )
    {
        graceOffered = linkDeadline != null && !graced ? s.joinTimeout() : null;
    }

    /**
     * Joining side: records that a stanza of the answer to a join request arrived, which starts the grace that
     * {@link #joiningWhileLinkDeadlineStands(FMUCSettings)} offered, or moves it.
     *
     * @param now the current time.
     */
    void answerProgressed( @Nonnull final Instant now )
    {
        if ( linkDeadline == null ) {
            return;
        }
        if ( graceProgress == null ) {
            if ( graceOffered == null ) {
                return;
            }
            graceProgress = now;
            graceFor = graceOffered;
            graceOffered = null;
            graceFrozen = false;
        } else if ( !graceFrozen ) {
            graceProgress = moved( graceProgress, now );
        }
        if ( isGraceBeyondTheDeadline() ) {
            graced = true;
        }
    }

    /**
     * Joining side: records that the join attempt failed. A grace that the attempt was given ends with it: the link
     * deadline is as the failure or end notice set it, and has passed if that time has passed.
     */
    void joinFailedWhileLinkDeadlineStands()
    {
        graceProgress = null;
        graceFor = null;
        graceOffered = null;
    }

    private boolean isGraceBeyondTheDeadline()
    {
        return linkDeadline != null && graceProgress != null && graceProgress.plus( graceFor ).isAfter( linkDeadline );
    }

    /**
     * Returns the time at which the occupants of the peer are removed, unless a join completes or progress is seen
     * first.
     *
     * @return the time, or null when no link deadline is set.
     */
    @Nullable
    Instant getLinkDeadline()
    {
        if ( linkDeadline == null || graceProgress == null ) {
            return linkDeadline;
        }
        return later( linkDeadline, graceProgress.plus( graceFor ) );
    }

    /**
     * Returns whether the link deadline has passed.
     *
     * @param now the current time.
     * @return true when a link deadline is set and has passed, and the deadlines are not held (R90).
     */
    boolean isLinkOverdue( @Nonnull final Instant now )
    {
        if ( held ) {
            return false;
        }
        final Instant deadline = getLinkDeadline();
        return deadline != null && !now.isBefore( deadline );
    }

    // --- The confirmation deadline ----------------------------------------------------------------------------------

    /**
     * Records that a reset began or, when one is in progress, that the peer asked to join once more. The deadline of a
     * reset is the link timeout counted from the failure that interrupted the federation or, when there was none, from
     * the request; it does not pass before the join timeout has passed since the last progress of the reset, which is
     * at first the request. A further request does not move it, and from then on only what the peer room sends does.
     *
     * @param now the current time.
     * @param s the settings.
     */
    void resetRequested( @Nonnull final Instant now, @Nonnull final FMUCSettings s )
    {
        if ( confirmationDeadline != null ) {
            confirmationFrozen = true;
            return;
        }
        confirmationDeadline = linkDeadline != null ? getLinkDeadline() : now.plus( s.linkTimeout() );
        confirmationProgress = now;
        confirmationFor = s.joinTimeout();
        confirmationFrozen = false;
    }

    /**
     * Records that the peer room sent something that it sends only once it has the answer to its join request. The
     * link works both ways, so the link deadline is cleared when the federation is established; and a reset that is in
     * progress has moved on.
     *
     * @param now the current time.
     * @param established whether the federation is established, so that no link deadline is needed any more.
     */
    void peerActive( @Nonnull final Instant now, final boolean established )
    {
        if ( established ) {
            clearLinkDeadline();
        }
        confirmationProgress = moved( confirmationProgress, now );
    }

    /**
     * Returns whether a reset is in progress.
     *
     * @return true when a confirmation deadline is set.
     */
    boolean isConfirming()
    {
        return confirmationDeadline != null;
    }

    /**
     * Returns whether the deadline of the reset that is in progress has passed.
     *
     * @param now the current time.
     * @return true when a reset is in progress and its deadline has passed.
     */
    boolean isConfirmationDue( @Nonnull final Instant now )
    {
        return confirmationDeadline != null && !now.isBefore( later( confirmationDeadline, confirmationProgress.plus( confirmationFor ) ) );
    }

    /**
     * Records that the reset ended.
     */
    void clearConfirmation()
    {
        confirmationDeadline = null;
        confirmationProgress = null;
        confirmationFor = null;
        confirmationFrozen = false;
    }

    /**
     * Returns whether any deadline is set, so that the federation needs to be told the time.
     *
     * @return true when a join, probe, link or confirmation deadline is set.
     */
    boolean hasDeadline()
    {
        return joinProgress != null || probeId != null || linkDeadline != null || confirmationDeadline != null;
    }

    private static Instant later( @Nonnull final Instant one, @Nonnull final Instant other )
    {
        return one.isAfter( other ) ? one : other;
    }
}
