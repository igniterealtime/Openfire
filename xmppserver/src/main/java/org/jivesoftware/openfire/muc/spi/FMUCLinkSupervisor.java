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
 * Repair traffic moving on the link to the peer's server ({@link #linkProgress(Instant)}): the peer's server confirmed
 * a window of the repair stanzas that this server sent it, or sent the ping that follows a window of its own. Either
 * shows that the link carries a repair that is paced, behind which the stanzas of this federation wait: the room's
 * probe behind the answer that the room is sending, the answer to the room's join request behind the answers that the
 * peer's server sends to other rooms.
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

    // --- Progress ---------------------------------------------------------------------------------------------------

    /**
     * Records that a stanza was received from the peer room. The link is no longer silent, and the join timeout and
     * the probe timeout count from now.
     *
     * @param now the current time.
     */
    void heard( @Nonnull final Instant now )
    {
        silent = false;
        joinProgress = moved( joinProgress, now );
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
        if ( !confirmationFrozen ) {
            confirmationProgress = moved( confirmationProgress, at );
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
     * @return true when an answer is awaited and the join timeout has passed since the last progress.
     */
    boolean isJoinOverdue( @Nonnull final Instant now, @Nonnull final FMUCSettings s )
    {
        return joinProgress != null && !now.isBefore( joinProgress.plus( s.joinTimeout() ) );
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
    }

    /**
     * Returns whether the probe that awaits its answer is to be given up: it was not answered, nothing else arrived
     * from the peer room, and no repair traffic moved on the link to its server, for the probe timeout.
     *
     * @param now the current time.
     * @param s the settings.
     * @return true when a probe awaits its answer and the probe timeout has passed since the last progress.
     */
    boolean isProbeOverdue( @Nonnull final Instant now, @Nonnull final FMUCSettings s )
    {
        return probeProgress != null && !now.isBefore( probeProgress.plus( s.probeTimeout() ) );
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
        }
    }

    /**
     * Clears the link deadline: a join completed, or the occupants of the peer were removed for another reason.
     */
    void clearLinkDeadline()
    {
        linkDeadline = null;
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
     * Returns the link deadline as counted from the failure or end notice, without any grace.
     *
     * @return the time, or null when no link deadline is set.
     */
    @Nullable
    Instant getLinkDeadlineWithoutGrace()
    {
        return linkDeadline;
    }

    /**
     * Returns whether the link deadline has passed.
     *
     * @param now the current time.
     * @return true when a link deadline is set and has passed.
     */
    boolean isLinkOverdue( @Nonnull final Instant now )
    {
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
