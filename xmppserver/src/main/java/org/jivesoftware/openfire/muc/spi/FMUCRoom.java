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

import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.ForbiddenException;
import org.jivesoftware.openfire.muc.HistoryRequest;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoomHistory;
import org.jivesoftware.openfire.muc.Role;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * What {@link FMUCHandler} needs from the room that it federates. The server uses {@link MUCRoomFMUCAdapter}, which
 * implements this over a {@link org.jivesoftware.openfire.muc.MUCRoom}; tests use a small fake room.
 *
 * @author Matthew Vivian
 */
interface FMUCRoom
{
    /**
     * Returns the bare address of the room.
     *
     * @return the address of the room.
     */
    JID getJID();

    /**
     * Returns whether federation is switched on for the room.
     *
     * @return true when FMUC is enabled for the room.
     */
    boolean isFederationEnabled();

    /**
     * Returns the room that this room is configured to join.
     *
     * @return the bare address of the outbound peer, or null when there is none.
     */
    JID getOutboundPeer();

    /**
     * Returns the mode in which this room is configured to join its outbound peer.
     *
     * @return the mode, or null when none is configured.
     */
    FMUCMode getOutboundMode();

    /**
     * Returns the rooms that are permitted to join this room.
     *
     * @return the bare addresses of the permitted rooms, or null when no list is set.
     */
    Set<JID> getPermittedNodes();

    /**
     * Returns whether the room is moderated.
     *
     * @return true when only occupants with voice can send messages to the room.
     */
    boolean isModerated();

    /**
     * Returns whether participants may change the subject of the room.
     *
     * @return true when occupants that are not moderators may change the subject.
     */
    boolean canOccupantsChangeSubject();

    /**
     * Returns whether the room withholds the real addresses of its occupants from occupants that are not moderators.
     *
     * @return true when the room is semi-anonymous.
     */
    boolean isSemiAnonymous();

    /**
     * Returns every occupant of the room: its local users and the occupants known through other nodes.
     *
     * @return the occupants of the room.
     */
    Collection<MUCOccupant> getOccupants();

    /**
     * Adds to the room an occupant that is known through another node, and shows the join to the local occupants.
     *
     * @param node the bare address of the room through which the occupant is known.
     * @param author the real address of the occupant.
     * @param nickname the nickname of the occupant.
     * @param role the role that the node announced.
     * @param affiliation the affiliation that the node announced.
     * @param presence the presence of the occupant, without 'fmuc' element.
     * @return the occupant that was added.
     */
    MUCOccupant admitRemoteOccupant(JID node, JID author, String nickname, Role role, Affiliation affiliation, Presence presence);

    /**
     * Applies a new presence, role or affiliation to an occupant that is known through another node, and shows the
     * change to the local occupants.
     *
     * @param occupant the occupant.
     * @param role the role that the node announced.
     * @param affiliation the affiliation that the node announced.
     * @param presence the new presence of the occupant, without 'fmuc' element.
     */
    void updateRemoteOccupant(MUCOccupant occupant, Role role, Affiliation affiliation, Presence presence);

    /**
     * Gives an occupant that is known through another node a new nickname, and shows the change to the local
     * occupants.
     *
     * @param occupant the occupant.
     * @param newNickname the new nickname.
     * @param presence the presence of the occupant under its new nickname, without 'fmuc' element.
     */
    void renameRemoteOccupant(MUCOccupant occupant, String newNickname, Presence presence);

    /**
     * Removes from the room an occupant that is known through another node, and shows the leave to the local
     * occupants.
     *
     * @param occupant the occupant.
     * @param statusCodeOrNull a status code to include in the leave that is shown, or null for none.
     */
    void removeRemoteOccupant(MUCOccupant occupant, Integer statusCodeOrNull);

    /**
     * Removes a local occupant whose nickname another node refused, with the error that is used for a nickname that
     * is taken.
     *
     * @param occupant the local occupant.
     */
    void removeLocalOccupantForConflict(MUCOccupant occupant);

    /**
     * Delivers a groupchat message that was accepted from another node: to the local occupants, to the history and
     * conversation log of the room, and to the listeners for room events.
     *
     * @param message the message, without 'fmuc' element.
     * @param author the occupant that wrote the message.
     */
    void deliverFederatedMessage(Message message, MUCOccupant author);

    /**
     * Delivers a private message that was accepted from another node to a local occupant.
     *
     * @param message the message, without 'fmuc' element.
     * @param sender the occupant that sent the message.
     * @param recipient the local occupant that the message is for.
     */
    void deliverFederatedPrivateMessage(Message message, MUCOccupant sender, MUCOccupant recipient);

    /**
     * Stores a subject that was accepted from another node as the subject of the room, and shows it to the local
     * occupants.
     *
     * @param subject the subject change, without 'fmuc' element.
     * @param stamp the time at which the subject was set.
     * @return true when the subject of the room changed.
     */
    boolean applyFederatedSubject(Message subject, Instant stamp);

    /**
     * Returns the stanza that holds the current subject of the room.
     *
     * @return the subject stanza, or null when the room has no subject.
     */
    Message getSubjectStanza();

    /**
     * Returns the time at which the current subject of the room was set.
     *
     * @return the time, or null when the room has no subject.
     */
    Instant getSubjectTime();

    /**
     * Returns the messages in the history of the room, oldest first.
     *
     * @param requestOrNull limits on the history to return, or null to return all history that the room holds.
     * @return the history messages.
     */
    List<Message> getHistory(HistoryRequest requestOrNull);

    /**
     * Adds messages to the history of the room, in order of their original time.
     *
     * @param messages the messages to add.
     */
    void mergeHistory(List<Message> messages);

    /**
     * Returns the number of messages that the history of the room keeps. A room that keeps no history returns zero,
     * and a room that keeps all messages returns Integer.MAX_VALUE.
     *
     * @return the largest number of messages that the history of the room holds.
     */
    default int getHistoryLimit() {
        throw new UnsupportedOperationException("Not implemented.");
    }

    // The methods below give FMUCHandler the operations of MUCRoom that it used before this interface existed. Each
    // behaves as the method of MUCRoom of the same name. They are default methods so that an implementation other
    // than MUCRoomFMUCAdapter need not provide them, and are removed as the methods above take over.

    /**
     * Returns the name of the room (the node-part of its address).
     *
     * @return the name of the room.
     */
    default String getName() {
        throw new UnsupportedOperationException("Not implemented.");
    }

    /**
     * Returns the domain of the MUC service that hosts the room.
     *
     * @return the domain of the service.
     */
    default String getServiceDomain() {
        throw new UnsupportedOperationException("Not implemented.");
    }

    /**
     * Returns the occupant of the room that has the given real address.
     *
     * @param userAddress the real (full) address of a user.
     * @return the occupant, or null when the address is not that of an occupant.
     */
    default MUCOccupant getOccupantByFullJID(JID userAddress) {
        throw new UnsupportedOperationException("Not implemented.");
    }

    /**
     * Sends a stanza to the room, as MUCRoom.send(Packet, MUCOccupant) does.
     *
     * @param packet the stanza.
     * @param sender the occupant that sent the stanza.
     */
    default void send(Packet packet, MUCOccupant sender) {
        throw new UnsupportedOperationException("Not implemented.");
    }

    /**
     * Changes the subject of the room, as MUCRoom.changeSubject(Message, MUCOccupant) does.
     *
     * @param packet the subject change.
     * @param actor the occupant that changes the subject.
     * @throws ForbiddenException when the occupant is not allowed to change the subject.
     */
    default void changeSubject(Message packet, MUCOccupant actor) throws ForbiddenException {
        throw new UnsupportedOperationException("Not implemented.");
    }

    /**
     * Returns the history of the room.
     *
     * @return the history of the room.
     */
    default MUCRoomHistory getRoomHistory() {
        throw new UnsupportedOperationException("Not implemented.");
    }

    /**
     * Returns whether a user is in the room under a nickname, as MUCRoom.alreadyJoinedWithThisNick(JID, String) does.
     *
     * @param realJID the real address of the user.
     * @param nickname the nickname.
     * @return true when the user is already in the room with that nickname.
     */
    default boolean alreadyJoinedWithThisNick(JID realJID, String nickname) {
        throw new UnsupportedOperationException("Not implemented.");
    }

    /**
     * Creates the representation of an occupant of the room, without adding it to the room.
     *
     * @param nickname the nickname of the user in the room.
     * @param role the role of the user in the room.
     * @param affiliation the affiliation of the user in the room.
     * @param userJid the real address of the user.
     * @param presence the presence with which the user joins the room.
     * @return a new occupant.
     */
    default MUCOccupant createOccupant(String nickname, Role role, Affiliation affiliation, JID userJid, Presence presence) {
        throw new UnsupportedOperationException("Not implemented.");
    }

    /**
     * Creates the representation of the room itself as an occupant.
     *
     * @return a new occupant that represents the room.
     */
    default MUCOccupant createRoomSelfRepresentation() {
        throw new UnsupportedOperationException("Not implemented.");
    }

    /**
     * Adds an occupant to the room, as MUCRoom.addOccupant(MUCOccupant) does.
     *
     * @param occupant the occupant.
     */
    default void addOccupant(MUCOccupant occupant) {
        throw new UnsupportedOperationException("Not implemented.");
    }

    /**
     * Informs the occupants of the room that an occupant joined, as
     * MUCRoom.sendInitialPresenceToExistingOccupants(MUCOccupant) does.
     *
     * @param joinedOccupant the occupant that joined.
     * @return a future that completes when the presence has been broadcast.
     */
    default CompletableFuture<Void> sendInitialPresenceToExistingOccupants(MUCOccupant joinedOccupant) {
        throw new UnsupportedOperationException("Not implemented.");
    }

    /**
     * Informs the occupants of the room that an occupant left, as
     * MUCRoom.sendLeavePresenceToExistingOccupants(MUCOccupant) does.
     *
     * @param leavingOccupant the occupant that left.
     * @return a future that completes when the presence has been broadcast.
     */
    default CompletableFuture<Void> sendLeavePresenceToExistingOccupants(MUCOccupant leavingOccupant) {
        throw new UnsupportedOperationException("Not implemented.");
    }

    /**
     * Removes an occupant from the room, as MUCRoom.removeOccupant(MUCOccupant) does.
     *
     * @param occupant the occupant.
     */
    default void removeOccupant(MUCOccupant occupant) {
        throw new UnsupportedOperationException("Not implemented.");
    }
}
