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

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * What the coordinator of a group chat service keeps for one room on this server only, beside the room's federation
 * state: the stanzas waiting to be sent to other nodes, when an end notice was last sent to each room that is not
 * federated with it, and whether two warnings were logged. None of it is federation state: it is not shared, and
 * losing it costs at most a repeated notice or log line.
 *
 * The FMUC handlers that the coordinator builds for the room, one for each call, all use the same instance.
 *
 * @author Matthew Vivian
 */
final class FMUCRoomLocalState
{
    /**
     * The stanzas waiting to be sent to other nodes, in order.
     */
    final Queue<Packet> queue = new ConcurrentLinkedQueue<>();

    /**
     * Held while the queue is sent, so that only one thread sends at a time and the order is kept.
     */
    final Object sendLock = new Object();

    /**
     * True while a flush of the queue is scheduled or running, so that one task at most is submitted for the room.
     */
    final AtomicBoolean flushScheduled = new AtomicBoolean(false);

    /**
     * When an end notice was last sent to each room in answer to a stanza or a ping from a room with which this room
     * is not federated (R48, R60). Only permitted rooms and the outbound peer are answered, so this holds few entries.
     * Used while holding the lock of the room.
     */
    final Map<JID, Instant> lastStrayEndNotice = new HashMap<>();

    /**
     * Whether it has been logged that the room does not federate because its stored outbound mode is primary-replica.
     */
    volatile boolean primaryReplicaLogged;

    /**
     * Whether it has been logged, since clustering last started to keep the room from federating, that it does (R81).
     * Cleared whenever the room is seen not to be kept off by clustering, so that the warning is logged once each time
     * this takes effect.
     */
    volatile boolean clusteringWarned;
}
