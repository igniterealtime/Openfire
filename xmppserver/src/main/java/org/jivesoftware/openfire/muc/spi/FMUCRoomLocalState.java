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

import org.xmpp.packet.Presence;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What the coordinator of a group chat service keeps for one room on this server only, beside the room's federation
 * state: when an end notice was last sent to each room that is not
 * federated with it, whether two warnings were logged, what was last written of its high-water mark, and the kicks of
 * remote occupants that its local moderators relayed and that are not yet confirmed, and the private messages that it
 * recently relayed to a node. None of it is federation state: it is not shared, and losing it costs at most a repeated
 * notice or log line, a moderator who is not told that a kick was not carried out and whose request is not answered, or
 * a sender who is not told that a private message could not be delivered.
 *
 * The FMUC handlers that the coordinator builds for the room, one for each call, all use the same instance.
 *
 * @author Matthew Vivian
 */
final class FMUCRoomLocalState
{
    /**
     * Until when no further end notice is sent to each room, after one was sent in answer to a stanza or a ping from a
     * room with which this room is not federated (R48, R60). Only permitted rooms and the outbound peer are answered, so this holds few entries.
     * Used while holding the lock of the room.
     */
    final Map<JID, Instant> strayEndNoticeUntil = new HashMap<>();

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

    /**
     * Whether it has been logged that the room has federation on and permits no room to join it (R3). Cleared whenever
     * the room is seen to have a permitted room, or to have federation off, so that the warning is logged once each
     * time the room starts in that state.
     */
    volatile boolean noPermittedRoomsWarned;

    /**
     * The phase of the federation with the outbound peer when the room's high-water mark was last considered for
     * writing, or null when there was no such federation. The mark is written only when this phase changes (R64).
     * Used while holding the lock of the room.
     */
    FMUCFederation.Phase highWaterMarkPhase;

    /**
     * The high-water mark that was last written for the room, or read back after a restart, or null when none is
     * known. Used while holding the lock of the room.
     */
    Instant storedHighWaterMark;

    /**
     * A local moderator's kick of an occupant known through a node, relayed to that node, that the node has not yet
     * confirmed by reporting the occupant gone, nor refused (R88).
     *
     * @param id the 'id' of the kick that was sent, by which a refusal is matched to it.
     * @param node the bare address of the node through which the occupant is known.
     * @param user the real address of the kicked occupant.
     * @param nickname the nickname of the kicked occupant.
     * @param moderator the real address of the local moderator who kicked, who is told when the kick is not carried out.
     * @param deadline when the moderator is told that the kick was not carried out, unless the node confirms it first.
     * @param answers the answers to the moderators' requests that wait on the kick (XEP-0045 section 8.2): one for each
     *                request that kicked the occupant while the kick was pending.
     */
    record PendingKick(String id, JID node, JID user, String nickname, JID moderator, Instant deadline, List<FMUCKickAnswer> answers) {}

    /**
     * The relayed kicks that are not yet confirmed or refused, in the order sent. Used while holding the lock of the room.
     */
    final List<PendingKick> pendingKicks = new ArrayList<>();

    /**
     * A kick that a node announced for an occupant known through a third node, which the room passed on to that third
     * node (R87), remembered until the link timeout so that a refusal by the third node is returned to the node that
     * sent the kick (R88).
     *
     * @param id the 'id' of the kick that was passed on, by which a refusal is matched to it.
     * @param node the bare address of the node that the kick was passed to.
     * @param user the real address of the kicked occupant.
     * @param origin the bare address of the node that sent the kick.
     * @param kick the kick as that node sent it, to which a refusal is returned.
     * @param deadline when the kick is forgotten.
     */
    record PassedKick(String id, JID node, JID user, JID origin, Presence kick, Instant deadline) {}

    /**
     * The kicks passed on to a third node that are not yet confirmed, refused or forgotten. Used while holding the lock
     * of the room.
     */
    final List<PassedKick> passedKicks = new ArrayList<>();

    /**
     * Forgets every relayed kick, which can no longer be confirmed (the room is destroyed, or FMUC is switched off for
     * it), and answers the moderators' requests that wait on them with 'not-allowed'.
     */
    void abandonKicks()
    {
        final List<PendingKick> abandoned = List.copyOf( pendingKicks );
        pendingKicks.clear();
        passedKicks.clear();
        abandoned.forEach( kick -> kick.answers().forEach( FMUCKickAnswer::notCarriedOut ) );
    }

    /**
     * A private message that the room relayed to an occupant known through a node (R30, R31): to the occupant's
     * nickname in that node's room, for the occupant that sent it.
     *
     * @param node the bare address of the node that it was sent to.
     * @param nickname the nickname that it was sent to.
     * @param sender the real address of the occupant that sent it.
     * @param senderNode the bare address of the node through which the room knows the occupant that sent it, or null
     *                   when that occupant joined the room directly. With the real address it identifies the one
     *                   occupant that an error is given back to.
     * @param senderNickname the nickname that the occupant had when it sent the message, which is the address that an
     *                       error without an 'fmuc' element is returned to.
     * @param id the 'id' of the message, or null when it had none.
     * @param sentAt when it was sent.
     */
    record RelayedPrivateMessage(JID node, String nickname, JID sender, JID senderNode, String senderNickname, String id, Instant sentAt) {}

    /**
     * The most private messages that are remembered as relayed; the oldest is forgotten first.
     */
    static final int MAX_RELAYED_PRIVATE_MESSAGES = 1000;

    /**
     * The private messages that the room relayed to a node, oldest first, so that an error that a node returns for one
     * is given to its sender, and an error for anything else is not (R31). Used while holding the lock of the room.
     */
    final Deque<RelayedPrivateMessage> relayedPrivateMessages = new ArrayDeque<>();
}
