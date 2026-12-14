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

import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.jivesoftware.util.TaskEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import javax.annotation.Nonnull;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;

/**
 * Tells the FMUC handlers of the rooms of one group chat service that have a deadline what the time is, once a second.
 *
 * The deadlines themselves (a join that times out, a retry that is due, a link timeout) are kept by each room's
 * federations. A room registers here while it has one, and is dropped once it has none. Each service has a ticker of
 * its own, owned by its FMUC coordinator (FMUCServiceCoordinator), and one repeating task serves every room of that
 * service; it is scheduled when the first room registers and cancelled when none is left or the service shuts down,
 * so that a service on which no room has a deadline (FMUC switched off, or no federation in progress) runs no timer.
 * Once the service has shut down, no task is scheduled until the service is started again: a room that registers
 * meanwhile is kept, and is told the time from then on.
 *
 * A room registers with the domains of the rooms that it has a federation with, so that whatever acts on an event of
 * one peer server (a server-to-server session that closed) finds the rooms that the event concerns without taking
 * the lock of any other room ({@link #roomsWithPeerOn(Collection)}).
 *
 * For each registered room the task takes the room's lock, has the coordinator build an FMUC handler over the room's
 * state, calls {@link FMUCHandler#tick(Instant)}, makes the change visible to the cluster and releases the lock. A room
 * whose state the coordinator no longer keeps (it was forgotten, R1) is dropped.
 *
 * @author Matthew Vivian
 */
final class FMUCTicker
{
    private static final Logger Log = LoggerFactory.getLogger(FMUCTicker.class);

    /**
     * How often the rooms are told the time.
     */
    private static final Duration PERIOD = Duration.ofSeconds(1);

    /**
     * The service whose rooms are told the time.
     */
    private final MultiUserChatService service;

    /**
     * The coordinator that keeps the state of the rooms and builds their handlers.
     */
    private final FMUCServiceCoordinator coordinator;

    /**
     * The addresses of the rooms that have a deadline, each with the domains, in lower case, of the rooms that it has
     * a federation with. The set of domains of a room is replaced, never changed.
     */
    private final Map<JID, Set<String>> rooms = new ConcurrentHashMap<>();

    /**
     * The repeating task, or null when none is scheduled. Guarded by this.
     */
    private TimerTask task;

    /**
     * True from when the service shut down until it is started again: no task is scheduled meanwhile. Guarded by this.
     */
    private boolean stopped;

    /**
     * True while a run of the task is in progress. The task engine starts a run every period whether or not the
     * previous one has ended; a run that finds another in progress is skipped, so that runs never pile up behind one
     * slow room.
     */
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * Creates the ticker of a service. No task is scheduled until a room registers.
     *
     * @param service the service whose rooms are told the time.
     * @param coordinator the coordinator of the service, which keeps the state of its rooms.
     */
    FMUCTicker(@Nonnull final MultiUserChatService service, @Nonnull final FMUCServiceCoordinator coordinator) {
        this.service = service;
        this.coordinator = coordinator;
    }

    /**
     * Schedules the repeating task if a room is registered and none is scheduled: the service was initialised again
     * after it shut down.
     */
    void start() {
        synchronized (this) {
            stopped = false;
        }
        schedule();
    }

    /**
     * Cancels the repeating task, if one is scheduled: the service shut down. The rooms stay registered, and a room
     * can still register, but no task is scheduled until {@link #start()} is invoked.
     */
    synchronized void stop() {
        stopped = true;
        if (task != null) {
            TaskEngine.getInstance().cancelScheduledTask(task);
            task = null;
        }
    }

    /**
     * Registers a room that has a deadline, so that it is told the time, or replaces the domains that a registered
     * room has peers on.
     *
     * @param room the bare address of a room of the service.
     * @param peerDomains the domains of the addresses of the rooms that the room has a federation with, in any phase.
     */
    void register(@Nonnull final JID room, @Nonnull final Collection<String> peerDomains) {
        final Set<String> domains = new HashSet<>();
        for (final String domain : peerDomains) {
            domains.add(domain.toLowerCase(Locale.ROOT));
        }
        if (rooms.put(room.asBareJID(), Set.copyOf(domains)) == null) {
            schedule();
        }
    }

    /**
     * Stops telling a room the time, because it has no deadline left.
     *
     * @param room the bare address of the room.
     */
    void deregister(@Nonnull final JID room) {
        if (rooms.remove(room.asBareJID()) != null) {
            cancelWhenIdle();
        }
    }

    /**
     * Returns the rooms that have a deadline. Every room with a Federated federation is among them, as its link is
     * probed when idle (R58).
     *
     * @return a view of the bare addresses of the rooms, which changes as rooms register and deregister.
     */
    @Nonnull
    Set<JID> getRooms() {
        return Collections.unmodifiableSet(rooms.keySet());
    }

    /**
     * Returns the rooms that have a deadline and a federation, in any phase, with a room on one of the given domains.
     * Takes no lock, of a room or otherwise, and builds no handler, so that it can be invoked for every
     * server-to-server session that closes, by the thread that closes it.
     *
     * @param domains domains of peer servers, in any case, each compared with the domain of the address of a peer
     *                room (for example a conference service of the other server).
     * @return the bare addresses of the rooms, possibly none.
     */
    @Nonnull
    Collection<JID> roomsWithPeerOn(@Nonnull final Collection<String> domains) {
        if (rooms.isEmpty() || domains.isEmpty()) {
            return List.of();
        }
        final Set<String> wanted = new HashSet<>();
        for (final String domain : domains) {
            wanted.add(domain.toLowerCase(Locale.ROOT));
        }
        final List<JID> result = new ArrayList<>();
        for (final Map.Entry<JID, Set<String>> entry : rooms.entrySet()) {
            if (!Collections.disjoint(entry.getValue(), wanted)) {
                result.add(entry.getKey());
            }
        }
        return result;
    }

    private synchronized void schedule() {
        if (task == null && !stopped && !rooms.isEmpty()) {
            task = new TimerTask() {
                @Override
                public void run() {
                    tickAll();
                }
            };
            TaskEngine.getInstance().schedule(task, PERIOD, PERIOD);
        }
    }

    private synchronized void cancelWhenIdle() {
        if (task != null && rooms.isEmpty()) {
            TaskEngine.getInstance().cancelScheduledTask(task);
            task = null;
        }
    }

    /**
     * Tells each registered room the time once. Invoked by the repeating task.
     */
    void tickAll() {
        if (!running.compareAndSet(false, true)) {
            Log.debug("Skipping a run of the FMUC ticker: the previous run is still in progress.");
            return;
        }
        try {
            for (final JID room : rooms.keySet()) {
                try {
                    tick(room);
                } catch (final Exception e) {
                    Log.warn("An exception occurred while acting on the FMUC deadlines of room '{}'.", room, e);
                }
            }
        } finally {
            running.set(false);
        }
        cancelWhenIdle();
    }

    private void tick(@Nonnull final JID roomAddress) {
        final Lock lock = service.getChatRoomLock(roomAddress.getNode());
        lock.lock();
        try {
            if (coordinator.getStateStore().get(roomAddress) == null) {
                rooms.remove(roomAddress);
                return;
            }
            final MUCRoom room = service.getChatRoom(roomAddress.getNode());
            if (room == null) {
                rooms.remove(roomAddress);
                return;
            }
            final FMUCHandler handler = coordinator.handlerFor(room);
            // The time is read once the lock is held, so that it is never earlier than a time the handler has already used.
            if (handler.tick(Instant.now())) {
                // Make the change visible to other cluster nodes; a second in which nothing was due changes nothing.
                service.syncChatRoom(room);
            }
            if (!handler.hasDeadlines()) {
                rooms.remove(roomAddress);
            }
        } finally {
            lock.unlock();
        }
    }
}
