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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Schedules the FMUC stanzas that the rooms of one group chat service send to one peer server. The rooms that are
 * federated with rooms of that server share one server-to-server connection, so what they send is scheduled together:
 *
 * Order. What one room sends to one peer room is written in the order in which the room sent it.
 *
 * Live traffic first. A repair is what a room sends to bring a peer room up to date when a federation is set up: the
 * answer to a join request, and the catch-up that follows a join. Everything else is live traffic. Live traffic is
 * written ahead of the repair traffic of other rooms that is not yet written. Live traffic of a room to a peer room for
 * which a repair of that same room still waits is written after that repair, which keeps the order. That includes the
 * probe of a room: its answer shows that the peer received everything that the room sent before it, and the peer acts
 * on it knowing that the presences of a catch-up came first.
 *
 * Repairs are paced. Openfire gives no view of what a server-to-server connection still has to write, so repairs are
 * written a window at a time: after a window of repair stanzas, a ping is sent to the peer's service, and no further
 * repair stanza to that server is written until the ping is answered, or the probe timeout of the FMUC settings has
 * passed. A ping that is not answered within a third of that timeout is sent once more, with an id of its own, and an
 * answer to either releases the next window (see REPEAT_FRACTION for why). The link therefore never has more than
 * about one window of repair traffic ahead of a live stanza. Repairs are
 * written one after the other, in the order in which they started, so that the first is complete as soon as the link
 * allows, rather than all of them late.
 *
 * One join answer for each peer room. When a peer room asks to join again while an earlier answer to it is not yet
 * written in full, the unwritten remainder of that answer is dropped before the new answer is queued.
 *
 * No stale repair. When the federation that a repair belongs to is interrupted or ends, what is not yet written of the
 * repair is discarded ({@link #discardRepairs(JID, JID)}): the peer room would drop it, and the probe and the join
 * request that re-establish the federation would wait behind it. The join that follows repairs what it would have.
 *
 * Bounded. The scheduler holds a bounded number of stanzas. A stanza beyond the bound is refused, and the backlog view
 * ({@link #backlog()}) says that the bound was reached.
 *
 * The scheduler has one monitor, which guards all of its state and is never held while a stanza is written, and takes
 * no other lock. A room hands it a stanza while holding its own lock; whatever runs {@link #drain()} holds no lock of a
 * room, so that writing to a room of this server, which takes that room's lock, cannot make two rooms wait for each
 * other. One thread at a time writes, so that stanzas are written in the order in which the scheduler released them.
 *
 * @author Matthew Vivian
 */
final class FMUCPeerTransmit
{
    /**
     * Logs under the handler's name, as the rest of FMUC does, so that the log settings that an administrator made for
     * FMUC cover what this part logs.
     */
    private static final Logger Log = LoggerFactory.getLogger( FMUCHandler.class );

    /**
     * How many repair stanzas are written to a peer server before a probe must be answered. A relayed presence or
     * message is about 700 bytes on the wire, so a window is about 6 KB: under a second of a 64 kbit/s link, which is
     * the longest that a live stanza waits behind repair traffic already written, and about twenty seconds of a
     * 2.4 kbit/s link. The window has to cross the slowest link well within the probe timeout (thirty seconds by
     * default): the confirmation of a window is the progress from which the deadlines of the link are measured while
     * a repair is under way (see FMUCLinkSupervisor), so a window that takes longer than the timeout looks like a link
     * that has failed. A smaller window costs a round trip of the link more often: with 8, the answer to a join of a
     * room with fifty occupants and fifty messages of history costs thirteen round trips.
     */
    static final int WINDOW_SIZE = 8;

    /**
     * How many stanzas wait for one peer server at most. Live traffic is written as soon as it is handed over, so what
     * waits is repair traffic and the live traffic behind it: at most one join answer for each peer room (the room's
     * occupants, the history that the peer asked for, and the subject), and a catch-up. Ten thousand stanzas hold the
     * answers of a hundred rooms with fifty occupants and fifty messages of history each, and are about 7 MB of memory
     * for one peer server when full. A peer that confirms no window cannot make the queue grow beyond this.
     */
    static final int QUEUE_BOUND = 10_000;

    /**
     * The prefix of the id of every probe that follows a window, by which its answer is recognised.
     */
    static final String WINDOW_PROBE_ID_PREFIX = "fmuc-window-";

    /**
     * The part of the probe timeout after which a window probe that is not answered is written once more. The probe is
     * the last thing written to the connection until it is answered, so when the segment that carries it is lost, TCP
     * has no later data whose acknowledgement shows the loss, and resends it only when its retransmission timer
     * expires. On a slow link with a window queued, that timer has grown with the round trip to tens of seconds, and
     * the next window, released at the probe timeout, comes too late: the probe timeout of the rooms (R83) counts
     * from the same confirmation, and has passed too. The repeat is later data: its arrival shows the loss, which TCP
     * then repairs within about a round trip. A third leaves two thirds of the timeout for the repeat to cross the
     * rest of a window (which takes about twenty seconds at 2.4 kbit/s, measured from the start of the window), for
     * the resent probe and for the answer.
     */
    static final int REPEAT_FRACTION = 3;

    /**
     * What a stanza is, for scheduling.
     */
    enum Traffic
    {
        /**
         * Anything that is not part of a repair: a join request, a presence, message or subject change that is relayed
         * as it happens, a leave, an end notice, a refusal, a probe.
         */
        LIVE,

        /**
         * Part of the answer to a join request: the occupants, the history and the subject of the joined room.
         */
        JOIN_ANSWER,

        /**
         * Part of what a room sends to the room that it joined straight after the join completed (its occupants and
         * the messages that the peer missed), or of the history of a join answer that the room passes on to the other
         * rooms that it is federated with.
         */
        CATCH_UP;

        /**
         * Returns whether the stanza is part of a repair, which is paced.
         *
         * @return true for repair traffic.
         */
        boolean isRepair() {
            return this != LIVE;
        }
    }

    /**
     * What waits to be written to the peer server, for whatever supervises the link.
     *
     * @param queued how many stanzas wait to be written.
     * @param repairs how many of them are repair stanzas.
     * @param bound how many stanzas may wait at most.
     * @param awaitingConfirmation whether a window of repair stanzas was written that the peer has not yet confirmed.
     * @param refused how many stanzas were refused because the bound was reached, since the scheduler was created. A
     * scheduler is kept for a peer server only while something waits for that server.
     */
    record Backlog(int queued, int repairs, int bound, boolean awaitingConfirmation, long refused)
    {
        /**
         * Returns whether the bound is reached, so that the next stanza is refused.
         *
         * @return true when no further stanza is taken.
         */
        boolean isFull() {
            return queued >= bound;
        }
    }

    /**
     * A local room and the peer room that it sends to.
     */
    private record Pair(JID room, JID peerRoom) {}

    /**
     * A stanza that waits behind a repair, or is part of one.
     */
    private record Entry(Packet stanza, Traffic traffic) {}

    private final String peerDomain;
    private final FMUCOutbox outbox;
    private final Clock clock;
    private final FMUCSettings.Source settings;
    private final int windowSize;
    private final int queueBound;

    /**
     * Live stanzas that may be written at once, in order. Guarded by this.
     */
    private final Deque<Packet> live = new ArrayDeque<>();

    /**
     * For each local room and peer room with a repair that is not yet written in full: that repair, and whatever the
     * room sent to the peer room after it, in order. The first stanza of each is a repair stanza. The repairs are
     * written in the order of this map, which is the order in which they started. Guarded by this.
     */
    private final Map<Pair, Deque<Entry>> repairs = new LinkedHashMap<>();

    /**
     * How many stanzas wait in {@link #live} and {@link #repairs} together, and how many of them are repair stanzas.
     * Guarded by this.
     */
    private int queued;
    private int queuedRepairs;

    /**
     * How many repair stanzas were written since the peer last confirmed a window. Guarded by this.
     */
    private int writtenInWindow;

    /**
     * When a repair stanza was last written, or null when none was. Guarded by this.
     */
    private Instant lastRepairWrittenAt;

    /**
     * The id of the probe that the peer is to answer before the next window is written, or null when none is
     * outstanding; and the time after which the next window is written without an answer. Guarded by this.
     */
    private String outstandingProbe;
    private Instant probeDeadline;

    /**
     * When the outstanding probe is written once more if it is still not answered (see REPEAT_FRACTION), or null when
     * it was repeated or none is outstanding; and the id of the repeat, whose answer confirms the window as the
     * answer to the probe does. Guarded by this.
     */
    private Instant repeatAt;
    private String repeatedProbe;

    /**
     * The address of the service whose rooms send through this scheduler, taken from the repair stanza written last.
     * The probe is sent from it. Guarded by this.
     */
    private JID localService;

    /**
     * True while a thread is in {@link #drain()}, so that one thread at a time writes. Guarded by this.
     */
    private boolean draining;

    /**
     * How many stanzas were refused because the bound was reached, and whether that was logged since the queue was
     * last below the bound. Guarded by this.
     */
    private long refused;
    private boolean fullLogged;

    /**
     * Creates the scheduler for one peer server.
     *
     * @param peerDomain the domain of the peer's group chat service, to which every stanza handed to this scheduler is
     * addressed.
     * @param outbox writes a stanza.
     * @param clock the source of the current time.
     * @param settings the source of the probe timeout.
     * @param windowSize how many repair stanzas are written before a probe must be answered.
     * @param queueBound how many stanzas may wait at most.
     */
    FMUCPeerTransmit( @Nonnull final String peerDomain, @Nonnull final FMUCOutbox outbox, @Nonnull final Clock clock, @Nonnull final Supplier<FMUCSettings> settings, final int windowSize, final int queueBound )
    {
        this( peerDomain, outbox, clock, FMUCSettings.Source.same( settings ), windowSize, queueBound );
    }

    /**
     * Creates the scheduler for one peer server, whose probe timeout is the one resolved for that server (R86).
     *
     * @param peerDomain the domain of the peer's group chat service, to which every stanza handed to this scheduler is
     * addressed.
     * @param outbox writes a stanza.
     * @param clock the source of the current time.
     * @param settings the source of the settings for each peer, of which the probe timeout is used.
     * @param windowSize how many repair stanzas are written before a probe must be answered.
     * @param queueBound how many stanzas may wait at most.
     */
    FMUCPeerTransmit( @Nonnull final String peerDomain, @Nonnull final FMUCOutbox outbox, @Nonnull final Clock clock, @Nonnull final FMUCSettings.Source settings, final int windowSize, final int queueBound )
    {
        this.peerDomain = peerDomain;
        this.outbox = outbox;
        this.clock = clock;
        this.settings = settings;
        this.windowSize = windowSize;
        this.queueBound = queueBound;
    }

    /**
     * Takes a stanza to be written to the peer server. Nothing is written by this method: the caller holds the lock of
     * a room.
     *
     * @param stanza the stanza, fully addressed.
     * @param traffic what the stanza is.
     * @return false when the stanza was refused because the bound is reached.
     */
    synchronized boolean submit( @Nonnull final Packet stanza, @Nonnull final Traffic traffic )
    {
        if ( queued >= queueBound ) {
            refused++;
            if ( !fullLogged ) {
                fullLogged = true;
                Log.warn( "{} FMUC stanzas wait to be written to '{}', which is the most that are kept. Stanzas are dropped until the peer confirms what was written. The first that is dropped is addressed to '{}'.", queued, peerDomain, stanza.getTo() );
            }
            return false;
        }
        final Pair pair = pairOf( stanza );
        final Deque<Entry> lane = pair == null ? null : traffic.isRepair() ? repairs.computeIfAbsent( pair, key -> new ArrayDeque<>() ) : repairs.get( pair );
        if ( lane == null ) {
            live.add( stanza );
        } else if ( lane.isEmpty() && !traffic.isRepair() ) {
            // Nothing of a repair is left ahead of it (the lane was kept for the answer that supersedes one).
            live.add( stanza );
        } else {
            lane.add( new Entry( stanza, traffic ) );
        }
        queued++;
        if ( lane != null && traffic.isRepair() ) {
            queuedRepairs++;
        }
        return true;
    }

    /**
     * Returns the local room and peer room of a stanza, or null when the stanza is not addressed from a room to a room.
     */
    @Nullable
    private static Pair pairOf( @Nonnull final Packet stanza )
    {
        final JID from = stanza.getFrom();
        final JID to = stanza.getTo();
        if ( from == null || to == null || from.getNode() == null || to.getNode() == null ) {
            return null;
        }
        return new Pair( from.asBareJID(), to.asBareJID() );
    }

    /**
     * Drops what is not yet written of the answer to an earlier join request of a peer room, because the room is about
     * to answer a new request of that peer room. Live traffic that the room sent to the peer room behind that answer is
     * kept, and written ahead of the new answer. The new answer takes the place of the old one among the repairs.
     *
     * @param room the bare address of the local room.
     * @param peerRoom the bare address of the peer room.
     */
    synchronized void supersedeAnswer( @Nonnull final JID room, @Nonnull final JID peerRoom )
    {
        final Deque<Entry> lane = repairs.get( new Pair( room.asBareJID(), peerRoom.asBareJID() ) );
        if ( lane == null ) {
            return;
        }
        int dropped = 0;
        for ( final Iterator<Entry> it = lane.iterator(); it.hasNext(); ) {
            if ( it.next().traffic() == Traffic.JOIN_ANSWER ) {
                it.remove();
                dropped++;
            }
        }
        queued -= dropped;
        queuedRepairs -= dropped;
        releaseLiveAtHead( lane );
        if ( dropped > 0 ) {
            Log.debug( "(room: '{}'): '{}' asks to join again: {} stanzas of the earlier answer that were not yet sent are dropped.", room, peerRoom, dropped );
        }
    }

    /**
     * Discards every repair stanza that a room has not yet written to a peer room: what is left of a join answer and of
     * a catch-up. The federation that they belong to was interrupted or ended, or the room is about to ask the peer
     * room to join, whose answer replaces them. The live stanzas that the room sent to the peer room behind them are
     * kept, in the order in which the room sent them, and no longer wait for a window to be confirmed. The repairs of
     * other rooms, and what was written of the window, are left as they are.
     *
     * @param room the bare address of the local room.
     * @param peerRoom the bare address of the peer room.
     * @return the number of stanzas that were discarded.
     */
    synchronized int discardRepairs( @Nonnull final JID room, @Nonnull final JID peerRoom )
    {
        final Deque<Entry> lane = repairs.get( new Pair( room.asBareJID(), peerRoom.asBareJID() ) );
        if ( lane == null ) {
            return 0;
        }
        int dropped = 0;
        for ( final Iterator<Entry> it = lane.iterator(); it.hasNext(); ) {
            if ( it.next().traffic().isRepair() ) {
                it.remove();
                dropped++;
            }
        }
        queued -= dropped;
        queuedRepairs -= dropped;
        releaseLiveAtHead( lane );
        if ( lane.isEmpty() ) {
            // A repair of the room pair that starts later takes its place behind the repairs that started before it.
            repairs.remove( new Pair( room.asBareJID(), peerRoom.asBareJID() ) );
        }
        if ( queued < queueBound ) {
            fullLogged = false;
        }
        if ( dropped > 0 ) {
            Log.debug( "(room: '{}'): {} repair stanzas that were not yet sent to '{}' are discarded: the federation that they belong to was interrupted or ended, or the room asks to join again.", room, dropped, peerRoom );
        }
        return dropped;
    }

    /**
     * Moves the live stanzas at the head of a lane to the live queue: no repair is ahead of them any more.
     */
    private void releaseLiveAtHead( @Nonnull final Deque<Entry> lane )
    {
        while ( !lane.isEmpty() && !lane.peek().traffic().isRepair() ) {
            live.add( lane.poll().stanza() );
        }
    }

    /**
     * Drops every repair stanza that is not yet written, and no longer waits for the peer to confirm a window, because
     * the service is stopping. The live traffic that waited behind a repair is kept, in its order.
     */
    synchronized void abandonRepairs()
    {
        for ( final Deque<Entry> lane : repairs.values() ) {
            for ( final Entry entry : lane ) {
                if ( !entry.traffic().isRepair() ) {
                    live.add( entry.stanza() );
                }
            }
        }
        repairs.clear();
        queued = live.size();
        queuedRepairs = 0;
        clearProbe();
        writtenInWindow = 0;
    }

    /**
     * Forgets the outstanding probe and its repeat. To be invoked while holding the monitor.
     */
    private void clearProbe()
    {
        outstandingProbe = null;
        probeDeadline = null;
        repeatAt = null;
        repeatedProbe = null;
    }

    /**
     * Records that the peer answered a probe. When it is the probe that is outstanding, or its repeat, the next window
     * may be written; an answer to an earlier probe changes nothing.
     *
     * @param probeId the id of the probe that was answered.
     * @return true when the answer was to the outstanding probe.
     */
    synchronized boolean confirm( @Nullable final String probeId )
    {
        if ( outstandingProbe == null || probeId == null || !( outstandingProbe.equals( probeId ) || probeId.equals( repeatedProbe ) ) ) {
            return false;
        }
        clearProbe();
        writtenInWindow = 0;
        return true;
    }

    /**
     * Returns what waits to be written.
     *
     * @return the backlog.
     */
    @Nonnull
    synchronized Backlog backlog()
    {
        return new Backlog( queued, queuedRepairs, queueBound, outstandingProbe != null, refused );
    }

    /**
     * Returns whether the scheduler has nothing to write and nothing to wait for, so that it can be forgotten. A probe
     * that is outstanding is waited for until it times out, so that a repair that starts meanwhile is still paced. A
     * window that is written in part is remembered until the probe timeout has passed since its last stanza: the
     * thread that writes can empty the queue between two stanzas that a room hands over, and a scheduler forgotten
     * then would start every window anew and never pace the repair.
     *
     * @return true when it is idle.
     */
    synchronized boolean isIdle()
    {
        if ( queued != 0 || draining ) {
            return false;
        }
        final Instant now = clock.instant();
        if ( outstandingProbe != null && now.isBefore( probeDeadline ) ) {
            return false;
        }
        return writtenInWindow == 0 || lastRepairWrittenAt == null || !now.isBefore( lastRepairWrittenAt.plus( settings.forPeer( peerDomain ).probeTimeout() ) );
    }

    /**
     * Returns the time at which {@link #drain()} is to be invoked again although nothing was handed over: when the
     * outstanding probe is to be repeated, and then when it times out, after which the next window is written or the
     * scheduler is idle.
     *
     * The probe is repeated only while a repair waits for its answer. When the time of the repeat has passed with
     * nothing waiting (what was left of the repair was discarded), the repeat stays due, for a repair that starts
     * before the probe times out, and the time returned is the timeout: a time that has passed would be taken for the
     * run that was already arranged, and the scheduler would not be run, nor forgotten, when the probe times out.
     *
     * @return the time, or null when nothing waits for time to pass.
     */
    @Nullable
    synchronized Instant wakeAt()
    {
        return repeatAt != null && clock.instant().isBefore( repeatAt ) ? repeatAt : probeDeadline;
    }

    /**
     * Writes every stanza that may be written now, in order. To be invoked without holding the lock of a room. When
     * another thread is writing, that thread writes what this one would have, and this method returns at once.
     *
     * A stanza whose writing fails (an exception, or a linkage error from code that a plugin reload left behind) is
     * logged and the next is written.
     */
    void drain()
    {
        drain( Integer.MAX_VALUE );
    }

    /**
     * Writes the stanzas that may be written now, in order, as {@link #drain()} does, but no more than a number of
     * them, so that whatever writes for several peer servers can give each its turn.
     *
     * @param atMost how many stanzas are written at most.
     * @return true when that many were written, so that more may wait to be written now; false when nothing more may
     * be written now, or another thread is writing.
     */
    boolean drain( final int atMost )
    {
        synchronized ( this ) {
            if ( draining ) {
                return false;
            }
            draining = true;
        }
        boolean ended = false;
        int written = 0;
        try {
            while ( true ) {
                final Packet stanza;
                synchronized ( this ) {
                    if ( written >= atMost ) {
                        // As below: what is handed over from here on finds no thread writing.
                        draining = false;
                        ended = true;
                        return true;
                    }
                    stanza = next( clock.instant() );
                    if ( stanza == null ) {
                        // Cleared while holding the monitor under which nothing was found: a stanza that is handed
                        // over from here on finds no thread writing, and its own drain writes it.
                        draining = false;
                        ended = true;
                        return false;
                    }
                    written++;
                }
                try {
                    if ( Log.isTraceEnabled() ) {
                        Log.trace( "Sending to '{}': {}", peerDomain, stanza.toXML() );
                    }
                    outbox.send( stanza );
                } catch ( final RuntimeException | LinkageError e ) {
                    Log.warn( "An exception occurred while sending an FMUC stanza to '{}'.", stanza.getTo(), e );
                }
            }
        } finally {
            if ( !ended ) {
                synchronized ( this ) {
                    draining = false;
                }
            }
        }
    }

    /**
     * Returns the stanza to write next, or null when nothing may be written now. To be invoked while holding the
     * monitor.
     *
     * @param now the current time.
     * @return the stanza, which is no longer queued, or null.
     */
    @Nullable
    private Packet next( @Nonnull final Instant now )
    {
        // Live traffic first.
        final Packet liveStanza = live.poll();
        if ( liveStanza != null ) {
            taken( false );
            return liveStanza;
        }
        // A lane that supersedeAnswer emptied is kept for the answer that takes its place; once it reaches the head
        // empty, that answer did not come in time, and the lane is dropped.
        for ( final Iterator<Deque<Entry>> lanes = repairs.values().iterator(); lanes.hasNext(); ) {
            if ( !lanes.next().isEmpty() ) {
                break;
            }
            lanes.remove();
        }
        if ( repairs.isEmpty() ) {
            return null;
        }
        if ( outstandingProbe != null ) {
            if ( now.isBefore( probeDeadline ) ) {
                if ( repeatAt != null && !now.isBefore( repeatAt ) && localService != null ) {
                    repeatAt = null;
                    repeatedProbe = WINDOW_PROBE_ID_PREFIX + UUID.randomUUID();
                    Log.debug( "'{}' has not answered the probe that followed a window of repair stanzas within a third of the probe timeout. The probe is sent once more.", peerDomain );
                    return FMUCStanzas.probe( localService, new JID( peerDomain ), repeatedProbe );
                }
                return null;
            }
            // A peer that does not answer slows the repairs down to a window for each timeout, but cannot stop them.
            Log.info( "'{}' did not answer within the probe timeout the probe that followed a window of repair stanzas. The next window is sent.", peerDomain );
            clearProbe();
            writtenInWindow = 0;
        }
        if ( writtenInWindow > 0 && lastRepairWrittenAt != null && !now.isBefore( lastRepairWrittenAt.plus( settings.forPeer( peerDomain ).probeTimeout() ) ) ) {
            // What was written of a window that long ago is no longer ahead of anything, as when the scheduler was
            // forgotten meanwhile (isIdle).
            writtenInWindow = 0;
        }
        if ( writtenInWindow >= windowSize && localService != null ) {
            outstandingProbe = WINDOW_PROBE_ID_PREFIX + UUID.randomUUID();
            final Duration probeTimeout = settings.forPeer( peerDomain ).probeTimeout();
            probeDeadline = now.plus( probeTimeout );
            repeatAt = now.plus( probeTimeout.dividedBy( REPEAT_FRACTION ) );
            // From the service to the peer's service: neither end has a room that the ping could change.
            return FMUCStanzas.probe( localService, new JID( peerDomain ), outstandingProbe );
        }
        final Iterator<Deque<Entry>> first = repairs.values().iterator();
        final Deque<Entry> lane = first.next();
        final Packet repair = lane.poll().stanza();
        taken( true );
        writtenInWindow++;
        lastRepairWrittenAt = now;
        if ( repair.getFrom() != null ) {
            localService = new JID( repair.getFrom().getDomain() );
        }
        releaseLiveAtHead( lane );
        if ( lane.isEmpty() ) {
            first.remove();
        }
        return repair;
    }

    /**
     * Counts a stanza that left the queue.
     */
    private void taken( final boolean repair )
    {
        queued--;
        if ( repair ) {
            queuedRepairs--;
        }
        if ( queued < queueBound ) {
            fullLogged = false;
        }
    }
}
