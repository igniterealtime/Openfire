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
import org.jivesoftware.openfire.muc.HistoryRequest;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.Role;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Presence;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * What {@link FMUCHandler} needs from the room that it federates. The server uses
 * {@link org.jivesoftware.openfire.muc.MUCRoomFMUCAdapter}, which implements this over a
 * {@link org.jivesoftware.openfire.muc.MUCRoom}; tests use a small fake room. It is public only because that adapter
 * is in the room's package, where the operations that FMUC performs on a room are visible. The adapter is built only
 * with {@link Access}, which only this package holds, so code elsewhere cannot obtain this view of a room.
 *
 * @author Matthew Vivian
 */
public interface FMUCRoom
{
    /**
     * The key with which the adapter of a {@link org.jivesoftware.openfire.muc.MUCRoom} is built. Its one instance is
     * visible only in this package, so only FMUC can perform the operations of federation on a room.
     */
    final class Access
    {
        /**
         * The one instance of the key.
         */
        static final Access GRANTED = new Access();

        private Access()
        {
        }
    }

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
     * Returns whether clustering is enabled in the configuration of the server of this room, or started on it. While
     * it is, the room does not federate (R81).
     *
     * @return true while clustering is enabled or started.
     */
    boolean isClusteringConfiguredOrStarted();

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
    /**
     * Returns who may send private messages in the room: "anyone", "participants", "moderators" or "none".
     *
     * @return the room's setting.
     */
    String getPrivateMessagePolicy();

    /**
     * Returns whether a nickname is reserved for a member of the room, which other users may not take.
     *
     * @param nickname the nickname, or null.
     * @return true when a member has reserved it. A room that does not say has none reserved.
     */
    default boolean isNicknameReserved(String nickname) {
        return false;
    }

    /**
     * Returns the member of the room for whom a nickname is reserved.
     *
     * @param nickname the nickname, or null.
     * @return the bare address of the member, or null when the nickname is reserved for none. A room that does not say
     * has none reserved.
     */
    default JID getMemberForReservedNickname(String nickname) {
        return null;
    }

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
     * Removes a local occupant that a moderator of another node kicked there (R87), showing the kick to the user and
     * to the local occupants.
     *
     * @param occupant the local occupant.
     * @param actorNickname the nickname of the moderator, or null.
     * @param reason the reason that the moderator gave, or null.
     */
    void kickLocalOccupant(MUCOccupant occupant, String actorNickname, String reason);

    /**
     * Tells a local occupant, in a message from the room, that a moderator of another node removed it there and that
     * this room did not carry out that kick (R87).
     *
     * @param occupant the local occupant.
     * @param peer the bare address of the node.
     * @param actorNickname the nickname of the moderator, or null.
     */
    void tellOfRemoteKick(MUCOccupant occupant, JID peer, String actorNickname);

    /**
     * Tells a local moderator, in a message from the room, that the node through which an occupant is known did not
     * carry out the moderator's kick of that occupant, which therefore stays in the room (R88).
     *
     * @param moderator the local occupant who kicked.
     * @param kickedNickname the nickname of the occupant that was kicked.
     * @param peer the bare address of the node.
     * @param refused true when the node refused the kick; false when it did not report the occupant gone in time.
     */
    void tellOfKickNotCarriedOut(MUCOccupant moderator, String kickedNickname, JID peer, boolean refused);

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
     * Records a new time for the subject that the room holds, without changing it and without showing anything to the
     * occupants (R34, R61). The default does nothing.
     *
     * @param setAt the time at which the subject was set.
     */
    default void restampSubject(Instant setAt) {
    }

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
     * Merges history that was accepted from another node (R36): adds the messages to the history of the room in order
     * of their original time, writes them to the conversation log, announces them to the listeners for room events and
     * delivers them to the local occupants as delayed messages. The default only adds them, as
     * {@link #mergeHistory(List)} does.
     *
     * @param messages the messages, without 'fmuc' element, each with a delayed-delivery element that states its
     * original time, in order of that time.
     * @param authors the real address of the author of each message, in the same order.
     */
    default void mergeHistory(List<Message> messages, List<JID> authors) {
        mergeHistory(messages);
    }

    /**
     * Returns the number of messages that the history of the room keeps. A room that keeps no history returns zero,
     * and a room that keeps all messages returns Integer.MAX_VALUE.
     *
     * @return the largest number of messages that the history of the room holds.
     */
    int getHistoryLimit();

    /**
     * Returns whether the room has its history back after a restart of the server: it is persistent and logs its
     * conversation, from which its history is reloaded. Only such a room can ask, after a restart, for the history
     * since the latest timestamp it received before (R64); another asks for all of it.
     *
     * @return true when the room's history is reloaded after a restart.
     */
    default boolean keepsHistoryAcrossRestart() {
        return false;
    }
}
