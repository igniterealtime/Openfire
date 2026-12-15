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

import org.jivesoftware.openfire.streammanagement.RequestingStreamManager;
import org.jivesoftware.util.NamedThreadFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Sends the FMUC stanzas of every room of one group chat service: it keeps a scheduler for each peer server that a
 * stanza waits for ({@link FMUCPeerTransmit}), and has what the schedulers release written, on a thread of its own.
 * Each service has one, owned by its FMUC coordinator (FMUCServiceCoordinator), so that shutting down one service does
 * not stop or delay the sending of another.
 *
 * A stanza is never written on the thread that hands it over. That thread holds the lock of a room, and writing to a
 * room on the same server needs that room's lock: writing there could make two rooms wait for each other, or make a
 * room process a stanza in the middle of sending its own. The general task engine runs a task that its pool refuses on
 * the caller's thread, which is why FMUC does not use it for sending.
 *
 * The thread is created when the first stanza is handed over. After {@link #shutdown()} no thread is created, and
 * nothing is written, until {@link #start()} is invoked: a stanza that is handed over meanwhile waits, within the bound
 * on what may wait for its peer server, so that a room that sends after its service shut down does not bring the
 * thread back. One
 * thread writes for every peer server of the service: handing a stanza to the server's router does not wait for the
 * peer, so one slow peer does not hold up the others. A scheduler is kept for a peer server only while something waits
 * for that server, so that stanzas to many servers (a refusal goes to whichever room asked) leave nothing behind.
 *
 * @author Matthew Vivian
 */
final class FMUCTransmitter
{
    /**
     * Logs under the handler's name, as the rest of FMUC does, so that the log settings that an administrator made for
     * FMUC cover what this part logs.
     */
    private static final Logger Log = LoggerFactory.getLogger( FMUCHandler.class );

    /**
     * How long a shutdown waits for the stanzas that were already handed over to be written.
     */
    private static final long SHUTDOWN_WAIT_SECONDS = 5;

    /**
     * How many stanzas are written to one peer server before the sender turns to the next: a peer server for which
     * stanzas keep arriving does not keep the sender from the others.
     */
    static final int BATCH = 64;

    /**
     * The start of the name of every thread that sends FMUC stanzas.
     */
    static final String THREAD_NAME_PREFIX = "fmuc-send-";

    private final FMUCOutbox outbox;
    private final Clock clock;
    private final FMUCSettings.Source settings;
    private final IntSupplier windowSize;
    private final IntSupplier queueBound;

    /**
     * The prefix of the name of the thread, which names the service; null when the caller gave an executor.
     */
    private final String threadNamePrefix;

    /**
     * The executor that the caller gave to run the writing, or null when this sender runs it on a thread of its own.
     */
    private final Executor givenExecutor;

    /**
     * The thread of this sender, or null when none is running or the caller gave an executor. Guarded by this.
     */
    private ScheduledThreadPoolExecutor ownExecutor;

    /**
     * True from {@link #shutdown()} until {@link #start()}: nothing is written meanwhile. Guarded by this.
     */
    private boolean stopped;

    /**
     * The scheduler of each peer server for which something waits, by the domain of the peer's service. A scheduler is
     * handed a stanza, and is removed, only inside an atomic operation of the map on its key, so that no stanza is
     * handed to a scheduler that was removed.
     */
    private final ConcurrentMap<String, FMUCPeerTransmit> transmits = new ConcurrentHashMap<>();

    /**
     * The time for which a later run was last arranged for each peer server, so that one is arranged once for each
     * probe.
     */
    private final Map<String, Instant> arranged = new ConcurrentHashMap<>();

    /**
     * When each peer server last confirmed a window of the repair stanzas that this service sent it, by the domain of
     * the peer's service: see {@link #windowConfirmedAt(String)}.
     */
    private final Map<String, Instant> windowConfirmations = new ConcurrentHashMap<>();

    /**
     * When each peer server last sent the ping that follows a window of its own repair stanzas, by the domain of the
     * peer's service: see {@link #windowPingAt(String)}.
     */
    private final Map<String, Instant> windowPings = new ConcurrentHashMap<>();

    /**
     * Says whether a room of the service has a federation with a room on a domain, so that progress is remembered
     * for the links to those domains only. Everything is a peer until {@link #recordLinkProgressOnlyFor(Predicate)}
     * says otherwise.
     */
    private volatile Predicate<String> isPeerDomain = domain -> true;

    /**
     * True while a run of {@link #drainAll()} is submitted and has not yet started, so that many stanzas submit one.
     */
    private final AtomicBoolean runRequested = new AtomicBoolean( false );

    /**
     * Creates the sender of a service, which writes on a thread of its own and paces repairs. No thread is started
     * until the first stanza is handed over.
     *
     * @param serviceName the name of the service whose rooms send through it, used in the name of its thread.
     * @param outbox writes a stanza.
     * @param clock the source of the current time.
     * @param settings the source of the probe timeout, the same for every peer server.
     */
    FMUCTransmitter( @Nonnull final String serviceName, @Nonnull final FMUCOutbox outbox, @Nonnull final Clock clock, @Nonnull final Supplier<FMUCSettings> settings )
    {
        this( serviceName, outbox, clock, FMUCSettings.Source.same( settings ) );
    }

    /**
     * Creates the sender of a service, as {@link #FMUCTransmitter(String, FMUCOutbox, Clock, Supplier)} does, with
     * settings resolved for each peer server (R86).
     *
     * @param serviceName the name of the service whose rooms send through it, used in the name of its thread.
     * @param outbox writes a stanza.
     * @param clock the source of the current time.
     * @param settings the source of the settings for each peer server, of which the probe timeout is used.
     */
    FMUCTransmitter( @Nonnull final String serviceName, @Nonnull final FMUCOutbox outbox, @Nonnull final Clock clock, @Nonnull final FMUCSettings.Source settings )
    {
        this.outbox = outbox;
        this.clock = clock;
        this.settings = settings;
        this.windowSize = FMUCLimits.WINDOW_SIZE::get;
        this.queueBound = FMUCLimits.QUEUE_BOUND::get;
        this.threadNamePrefix = THREAD_NAME_PREFIX + serviceName + "-";
        this.givenExecutor = null;
    }

    /**
     * Creates a sender whose writing is run by the given executor, which allows it to be used without a thread. Nothing
     * runs it again when a probe times out: its caller does.
     *
     * @param outbox writes a stanza.
     * @param clock the source of the current time.
     * @param settings the source of the probe timeout.
     * @param executor runs the task that writes what may be written.
     * @param windowSize how many repair stanzas are written to a peer server before a probe must be answered.
     * @param queueBound how many stanzas may wait for a peer server at most.
     */
    FMUCTransmitter( @Nonnull final FMUCOutbox outbox, @Nonnull final Clock clock, @Nonnull final Supplier<FMUCSettings> settings, @Nonnull final Executor executor, final int windowSize, final int queueBound )
    {
        this( outbox, clock, FMUCSettings.Source.same( settings ), executor, windowSize, queueBound );
    }

    /**
     * Creates a sender whose writing is run by the given executor, as
     * {@link #FMUCTransmitter(FMUCOutbox, Clock, Supplier, Executor, int, int)} does, with settings resolved for each
     * peer server (R86).
     *
     * @param outbox writes a stanza.
     * @param clock the source of the current time.
     * @param settings the source of the settings for each peer server, of which the probe timeout is used.
     * @param executor runs the task that writes what may be written.
     * @param windowSize how many repair stanzas are written to a peer server before a probe must be answered.
     * @param queueBound how many stanzas may wait for a peer server at most.
     */
    FMUCTransmitter( @Nonnull final FMUCOutbox outbox, @Nonnull final Clock clock, @Nonnull final FMUCSettings.Source settings, @Nonnull final Executor executor, final int windowSize, final int queueBound )
    {
        this( outbox, clock, settings, executor, () -> windowSize, () -> queueBound );
    }

    /**
     * Creates a sender whose writing is run by the given executor, as
     * {@link #FMUCTransmitter(FMUCOutbox, Clock, FMUCSettings.Source, Executor, int, int)} does, with a window and a
     * bound that are read each time they apply, so that a change takes effect at once.
     *
     * @param outbox writes a stanza.
     * @param clock the source of the current time.
     * @param settings the source of the settings for each peer server, of which the probe timeout is used.
     * @param executor runs the task that writes what may be written.
     * @param windowSize how many repair stanzas are written to a peer server before a probe must be answered.
     * @param queueBound how many stanzas may wait for a peer server at most.
     */
    FMUCTransmitter( @Nonnull final FMUCOutbox outbox, @Nonnull final Clock clock, @Nonnull final FMUCSettings.Source settings, @Nonnull final Executor executor, @Nonnull final IntSupplier windowSize, @Nonnull final IntSupplier queueBound )
    {
        this.outbox = outbox;
        this.clock = clock;
        this.settings = settings;
        this.windowSize = windowSize;
        this.queueBound = queueBound;
        this.threadNamePrefix = null;
        this.givenExecutor = executor;
    }

    /**
     * Has progress remembered only for the links to the domains that the given test accepts: those on which a room of
     * the service has a federation. A ping, or what looks like the answer to one, can come from any server that may
     * open a connection, and only a peer server's says anything about a link that a room waits on.
     *
     * @param isPeerDomain returns whether a room of the service has a federation with a room on a domain. Invoked on
     * the thread that received a stanza, and must take no lock of a room.
     */
    void recordLinkProgressOnlyFor( @Nonnull final Predicate<String> isPeerDomain )
    {
        this.isPeerDomain = isPeerDomain;
    }

    /**
     * Takes a stanza to be written, and has it written when its turn comes. Nothing is written by this method, as the
     * caller holds the lock of a room.
     *
     * @param stanza the stanza, fully addressed.
     * @param traffic what the stanza is.
     * @return false when the stanza was refused because too many stanzas wait for its peer server.
     */
    boolean submit( @Nonnull final Packet stanza, @Nonnull final FMUCPeerTransmit.Traffic traffic )
    {
        final boolean[] taken = new boolean[1];
        transmits.compute( domainOf( stanza.getTo() ), ( domain, existing ) -> {
            final FMUCPeerTransmit transmit = existing != null ? existing : new FMUCPeerTransmit( domain, outbox, clock, settings, windowSize, queueBound );
            taken[0] = transmit.submit( stanza, traffic );
            return transmit;
        } );
        requestRun();
        return taken[0];
    }

    @Nonnull
    private static String domainOf( @Nullable final JID address )
    {
        return address == null ? "" : address.getDomain();
    }

    /**
     * Drops what is not yet written of the answer to an earlier join request of a peer room, because the room is about
     * to answer a new request of that peer room.
     *
     * @param room the bare address of the local room.
     * @param peerRoom the bare address of the peer room.
     */
    void supersedeAnswer( @Nonnull final JID room, @Nonnull final JID peerRoom )
    {
        transmits.computeIfPresent( peerRoom.getDomain(), ( domain, transmit ) -> {
            transmit.supersedeAnswer( room, peerRoom );
            return transmit;
        } );
    }

    /**
     * Returns whether an error names, as the entity that generated it (RFC 6120 section 8.3.2), a server other than the
     * one that it comes from, as an error that Stream Management returns here for a stanza it gave up on does.
     *
     * @param error the error of the answer.
     * @param answer the answer.
     * @return true when the error was generated by a server other than its sender.
     */
    private static boolean isGeneratedByAnotherServer( @Nonnull final PacketError error, @Nonnull final Packet answer )
    {
        final String by = error.getElement().attributeValue( RequestingStreamManager.ERROR_GENERATED_BY_ATTRIBUTE );
        return by != null && ( answer.getFrom() == null || !by.equalsIgnoreCase( answer.getFrom().getDomain() ) );
    }

    /**
     * Discards every repair stanza that a room has not yet written to a peer room, because the federation that they
     * belong to was interrupted or ended, or the room is about to ask the peer room to join. The live stanzas that the
     * room sent to the peer room behind them are kept, in order, and are written on the next run.
     *
     * @param room the bare address of the local room.
     * @param peerRoom the bare address of the peer room.
     */
    void discardRepairs( @Nonnull final JID room, @Nonnull final JID peerRoom )
    {
        final boolean[] discarded = new boolean[1];
        transmits.computeIfPresent( peerRoom.getDomain(), ( domain, transmit ) -> {
            discarded[0] = transmit.discardRepairs( room, peerRoom ) > 0;
            return transmit;
        } );
        if ( discarded[0] ) {
            // The live stanzas that waited behind the repairs can be written now.
            requestRun();
        }
    }

    /**
     * Takes the answer to a probe that followed a window of repair stanzas, which is recognised by its id. An answer
     * from the peer, a result or an error, shows that the window arrived, and the next window is written. A probe that
     * this server returned because the peer could not be reached, or that another server generated an error for,
     * confirms nothing.
     *
     * @param answer a stanza that the service received.
     * @return true when the stanza is an answer to such a probe, whatever it says.
     */
    boolean confirm( @Nonnull final Packet answer )
    {
        if ( !( answer instanceof IQ ) || !( (IQ) answer ).isResponse() || answer.getID() == null || !answer.getID().startsWith( FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX ) ) {
            return false;
        }
        // The probe is sent to the peer's server, so only that server can answer it.
        if ( answer.getFrom() == null || answer.getFrom().getNode() != null || answer.getFrom().getResource() != null ) {
            return false;
        }
        final PacketError error = answer.getError();
        final PacketError.Condition condition = error == null ? null : error.getCondition();
        if ( condition == PacketError.Condition.remote_server_not_found || condition == PacketError.Condition.remote_server_timeout ) {
            Log.debug( "The probe that followed a window of repair stanzas to '{}' was returned: the server could not be reached.", answer.getFrom() );
            return true;
        }
        if ( error != null && isGeneratedByAnotherServer( error, answer ) ) {
            Log.debug( "The probe that followed a window of repair stanzas to '{}' was returned with an error that another server generated.", answer.getFrom() );
            return true;
        }
        // Whichever window the answer is to, the peer's server received repair stanzas and says so.
        noteLinkProgress( windowConfirmations, domainOf( answer.getFrom() ) );
        final FMUCPeerTransmit transmit = transmits.get( domainOf( answer.getFrom() ) );
        if ( transmit != null && transmit.confirm( answer.getID() ) ) {
            requestRun();
        }
        return true;
    }

    /**
     * Takes note of a ping that a peer server sent after a window of its own repair stanzas, which is recognised by its
     * id: the link from that server carries a repair that is paced. The ping is answered by the caller, as any ping.
     *
     * @param ping a ping request that the service received.
     * @return true when the ping is one that follows a window of repair stanzas.
     */
    boolean windowPingReceived( @Nonnull final IQ ping )
    {
        final JID from = ping.getFrom();
        if ( from == null || from.getNode() != null || ping.getID() == null || !ping.getID().startsWith( FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX ) ) {
            return false;
        }
        noteLinkProgress( windowPings, from.getDomain() );
        return true;
    }

    /**
     * Records that repair traffic moved on the link to a peer server now. Any server that may open a connection can
     * send a ping, so nothing is recorded for a domain on which no room of the service has a federation
     * ({@link #recordLinkProgressOnlyFor(Predicate)}): no room measures a deadline from it, and many such domains
     * would otherwise take the place of the peer servers. The peer servers that are remembered are bounded as well, by
     * {@link FMUCLimits#SERVERS_REMEMBERED}: when
     * there are too many, those not seen for a day (longer than any timeout) are forgotten, and a server
     * that is new is remembered only if that made room.
     *
     * @param linkProgress where the progress is recorded: the confirmations or the pings.
     * @param peerDomain the domain of the peer's service.
     */
    private void noteLinkProgress( @Nonnull final Map<String, Instant> linkProgress, @Nonnull final String peerDomain )
    {
        if ( !isPeerDomain.test( peerDomain ) ) {
            Log.trace( "Not recording progress on the link to '{}': no room of the service is federated with a room on it.", peerDomain );
            return;
        }
        final Instant now = clock.instant();
        final int limit = FMUCLimits.SERVERS_REMEMBERED.get();
        if ( linkProgress.size() >= limit && !linkProgress.containsKey( peerDomain ) ) {
            linkProgress.values().removeIf( seen -> seen.isBefore( now.minus( FMUCSettings.MAX_DURATION ) ) );
            if ( linkProgress.size() >= limit ) {
                return;
            }
        }
        linkProgress.put( peerDomain, now );
    }

    /**
     * Returns when repair traffic last moved on the link to a peer server: when that server last confirmed a window of
     * the repair stanzas that this service sent it, or sent the ping that follows a window of its own. Whatever
     * supervises a link measures its deadlines from this, as well as from what the peer room itself sends: a stanza
     * that waits behind a paced repair, in either direction, is not late while the repair moves.
     *
     * @param peerDomain the domain of the peer's group chat service.
     * @return the time, or null when the server never did either.
     */
    @Nullable
    Instant linkProgress( @Nonnull final String peerDomain )
    {
        final Instant confirmed = windowConfirmations.get( peerDomain );
        final Instant pinged = windowPings.get( peerDomain );
        return confirmed == null || ( pinged != null && pinged.isAfter( confirmed ) ) ? pinged : confirmed;
    }

    /**
     * Returns when a peer server last confirmed a window of the repair stanzas that this service sent it. The answer
     * crossed the link both ways: what this service sends arrives, and what the peer's server sends comes back.
     *
     * @param peerDomain the domain of the peer's group chat service.
     * @return the time, or null when the server never did.
     */
    @Nullable
    Instant windowConfirmedAt( @Nonnull final String peerDomain )
    {
        return windowConfirmations.get( peerDomain );
    }

    /**
     * Returns when a peer server last sent the ping that follows a window of its own repair stanzas. The ping shows
     * that the peer's server is sending repair traffic, behind which what a room awaits may wait. It does not show
     * that what this service sends arrives: the peer's server goes on sending windows, each at its probe timeout, when
     * the answers to its pings do not reach it.
     *
     * @param peerDomain the domain of the peer's group chat service.
     * @return the time, or null when the server never did.
     */
    @Nullable
    Instant windowPingAt( @Nonnull final String peerDomain )
    {
        return windowPings.get( peerDomain );
    }

    /**
     * Returns what waits to be written to a peer server.
     *
     * @param peerDomain the domain of the peer's group chat service.
     * @return the backlog, which is empty when nothing waits for that server.
     */
    @Nonnull
    FMUCPeerTransmit.Backlog backlog( @Nonnull final String peerDomain )
    {
        final FMUCPeerTransmit transmit = transmits.get( peerDomain );
        return transmit != null ? transmit.backlog() : new FMUCPeerTransmit.Backlog( 0, 0, queueBound.getAsInt(), false, 0 );
    }

    /**
     * Returns the number of peer servers for which a scheduler is kept.
     *
     * @return the number of schedulers.
     */
    int peerCount()
    {
        return transmits.size();
    }

    /**
     * Has {@link #drainAll()} run, unless a run is already submitted that has not yet started.
     */
    private void requestRun()
    {
        if ( !runRequested.compareAndSet( false, true ) ) {
            return;
        }
        try {
            final Executor executor = executor();
            if ( executor == null ) {
                // The sender is shut down. The stanza stays queued, and is written once the sender is started again.
                runRequested.set( false );
                return;
            }
            executor.execute( this::drainAll );
        } catch ( final RejectedExecutionException e ) {
            // The executor is shutting down. The stanza stays queued and is written by the next run, if any.
            runRequested.set( false );
            Log.warn( "Could not schedule the sending of FMUC stanzas: the executor is shutting down." );
        }
    }

    /**
     * Returns the executor that runs the writing: the one that the caller gave, or this sender's own thread, which is
     * created when there is none; or null when the sender is shut down, so that no thread is created after a shutdown.
     */
    @Nullable
    private synchronized Executor executor()
    {
        if ( stopped ) {
            return null;
        }
        if ( givenExecutor != null ) {
            return givenExecutor;
        }
        if ( ownExecutor == null || ownExecutor.isShutdown() ) {
            ownExecutor = new ScheduledThreadPoolExecutor( 1, new NamedThreadFactory( threadNamePrefix, true, null, null, null ) );
            // A run that was arranged for when a probe times out must not keep a shutdown waiting.
            ownExecutor.setExecuteExistingDelayedTasksAfterShutdownPolicy( false );
            ownExecutor.setRemoveOnCancelPolicy( true );
        }
        return ownExecutor;
    }

    /**
     * Writes what the scheduler of each peer server releases now, arranges to run again when a probe of one of them
     * times out, and forgets the schedulers that are idle. Never invoked on a thread that holds the lock of a room.
     *
     * The peer servers take turns: at most {@link #BATCH} stanzas are written to one before the next has its turn, and
     * the round is repeated while any of them has more. The rooms keep handing stanzas over while this runs, so a
     * peer server whose queue is never found empty would otherwise keep every other server's stanzas, their probes
     * and join requests included, from being written while their deadlines run. The order of what is written to one
     * peer server is not affected.
     */
    private void drainAll()
    {
        runRequested.set( false );
        boolean more;
        do {
            more = false;
            for ( final Map.Entry<String, FMUCPeerTransmit> entry : transmits.entrySet() ) {
                final String domain = entry.getKey();
                final FMUCPeerTransmit transmit = entry.getValue();
                try {
                    more |= transmit.drain( BATCH );
                    arrangeRunAt( domain, transmit.wakeAt() );
                } catch ( final RuntimeException e ) {
                    Log.warn( "An exception occurred while sending FMUC stanzas to '{}'.", domain, e );
                }
                if ( transmits.computeIfPresent( domain, ( key, current ) -> current.isIdle() ? null : current ) == null ) {
                    arranged.remove( domain );
                }
            }
            // A shutdown that gave up waiting interrupts the thread.
        } while ( more && !Thread.currentThread().isInterrupted() );
    }

    /**
     * Arranges for {@link #drainAll()} to run when a probe to a peer server times out. Only a sender with a thread of
     * its own does.
     *
     * The run that is arranged forgets that it was, before it asks for the drain. The time is read from the clock of
     * the system, which can be set back: the run then comes before the scheduler's time has, the scheduler asks for
     * the same time again, and that must arrange a further run, not be taken for the one that has just come.
     *
     * @param domain the domain of the peer's service.
     * @param at when the probe times out, or null when none is outstanding.
     */
    private void arrangeRunAt( @Nonnull final String domain, @Nullable final Instant at )
    {
        if ( at == null ) {
            arranged.remove( domain );
            return;
        }
        if ( givenExecutor != null || at.equals( arranged.put( domain, at ) ) ) {
            return;
        }
        final long delay = Math.max( 0, Duration.between( clock.instant(), at ).toMillis() ) + 1;
        final ScheduledThreadPoolExecutor current;
        synchronized ( this ) {
            current = ownExecutor;
        }
        try {
            if ( current != null ) {
                current.schedule( () -> {
                    arranged.remove( domain, at );
                    requestRun();
                }, delay, TimeUnit.MILLISECONDS );
            }
        } catch ( final RejectedExecutionException e ) {
            // The sender is shutting down, which drops the repairs that the probe paced.
            arranged.remove( domain );
        }
    }

    /**
     * Has the sender write again after a {@link #shutdown()}: the service was initialised again. What was handed over
     * since the shutdown is written. Does nothing for a sender that was not shut down.
     */
    void start()
    {
        synchronized ( this ) {
            if ( !stopped ) {
                return;
            }
            stopped = false;
        }
        if ( !transmits.isEmpty() ) {
            requestRun();
        }
    }

    /**
     * Stops the thread once the stanzas that were already handed over are written, waiting a few seconds for them.
     * Repair stanzas that are not yet written are dropped, as nothing can wait for the peer to confirm them; the live
     * stanzas that waited behind them (a leave, an end notice) are written. A stanza that is handed over afterwards
     * waits, and starts no thread: it is written once {@link #start()} is invoked.
     */
    void shutdown()
    {
        transmits.values().forEach( FMUCPeerTransmit::abandonRepairs );
        arranged.clear();
        final ScheduledThreadPoolExecutor current;
        synchronized ( this ) {
            stopped = true;
            current = ownExecutor;
            ownExecutor = null;
        }
        if ( givenExecutor != null ) {
            if ( !transmits.isEmpty() ) {
                try {
                    givenExecutor.execute( this::drainAll );
                } catch ( final RejectedExecutionException e ) {
                    Log.debug( "The executor that sends FMUC stanzas takes no more work." );
                }
            }
            return;
        }
        if ( current == null ) {
            return;
        }
        try {
            current.execute( this::drainAll );
        } catch ( final RejectedExecutionException e ) {
            Log.debug( "The thread that sends FMUC stanzas was already shut down." );
        }
        current.shutdown();
        try {
            if ( !current.awaitTermination( SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS ) ) {
                Log.warn( "FMUC stanzas were still being sent {} seconds after the shutdown began; they are abandoned.", SHUTDOWN_WAIT_SECONDS );
                current.shutdownNow();
            }
        } catch ( final InterruptedException e ) {
            current.shutdownNow();
            Thread.currentThread().interrupt();
        }
        // A run that was abandoned never started: the next stanza must be able to submit one.
        runRequested.set( false );
    }
}
