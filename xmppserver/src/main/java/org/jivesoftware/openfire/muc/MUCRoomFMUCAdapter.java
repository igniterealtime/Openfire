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
package org.jivesoftware.openfire.muc;

import org.dom4j.Element;
import org.dom4j.QName;
import org.jivesoftware.openfire.muc.spi.FMUCMode;
import org.jivesoftware.openfire.muc.spi.FMUCRoom;
import org.jivesoftware.openfire.muc.spi.FMUCServiceCoordinator;
import org.jivesoftware.util.XMPPDateTimeFormat;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Presence;

import javax.annotation.Nonnull;
import java.text.ParseException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Gives the FMUC handler of package {@code org.jivesoftware.openfire.muc.spi} what it needs from a {@link MUCRoom}.
 *
 * This is the one class that performs the operations of federated group chat (XEP-0289) on a room: admitting, updating,
 * renaming and removing the occupants that another node announces, and applying the messages, subjects and history
 * that another node sends. Those operations are not public methods of the room, so this class is in the room's
 * package. It is public only because the FMUC handler, in another package, obtains it; it is built only through
 * {@link #of(MUCRoom, FMUCRoom.Access)}, with a key that only that package holds.
 *
 * @author Matthew Vivian
 */
public final class MUCRoomFMUCAdapter implements FMUCRoom
{
    private final MUCRoom room;

    private MUCRoomFMUCAdapter(@Nonnull final MUCRoom room) {
        this.room = room;
    }

    /**
     * Returns the view of a room through which FMUC performs the operations of federation on it.
     *
     * @param room the room.
     * @param access the key that only the package {@code org.jivesoftware.openfire.muc.spi} holds.
     * @return the view of the room.
     * @throws NullPointerException when the key is null.
     */
    @Nonnull
    public static FMUCRoom of(@Nonnull final MUCRoom room, @Nonnull final FMUCRoom.Access access) {
        Objects.requireNonNull(access, "Only FMUC may build the federation view of a room.");
        return new MUCRoomFMUCAdapter(Objects.requireNonNull(room));
    }

    @Override
    public JID getJID() {
        return room.getJID();
    }

    @Override
    public boolean isFederationEnabled() {
        return room.isFmucEnabled();
    }

    @Override
    public boolean isClusteringConfiguredOrStarted() {
        return FMUCServiceCoordinator.isClusteringConfiguredOrStarted();
    }

    @Override
    public JID getOutboundPeer() {
        return room.getFmucOutboundNode();
    }

    @Override
    public FMUCMode getOutboundMode() {
        return room.getFmucOutboundMode();
    }

    @Override
    public Set<JID> getPermittedNodes() {
        return room.getFmucInboundNodes();
    }

    @Override
    public boolean isModerated() {
        return room.isModerated();
    }

    @Override
    public boolean canOccupantsChangeSubject() {
        return room.canOccupantsChangeSubject();
    }

    @Override
    public boolean isSemiAnonymous() {
        return !room.canAnyoneDiscoverJID();
    }

    @Override
    public String getPrivateMessagePolicy() {
        return room.canSendPrivateMessage();
    }

    @Override
    public boolean isNicknameReserved(String nickname) {
        return nickname != null && room.getMemberForReservedNickname(nickname) != null;
    }

    @Override
    public JID getMemberForReservedNickname(String nickname) {
        return nickname == null ? null : room.getMemberForReservedNickname(nickname);
    }

    @Override
    public Collection<MUCOccupant> getOccupants() {
        return room.getOccupants();
    }

    @Override
    public MUCOccupant admitRemoteOccupant(JID node, JID author, String nickname, Role role, Affiliation affiliation, Presence presence) {
        return room.admitRemoteOccupant(node, author, nickname, role, affiliation, presence);
    }

    @Override
    public void updateRemoteOccupant(MUCOccupant occupant, Role role, Affiliation affiliation, Presence presence) {
        room.updateRemoteOccupant(occupant, role, affiliation, presence);
    }

    @Override
    public void renameRemoteOccupant(MUCOccupant occupant, String newNickname, Presence presence) {
        room.renameRemoteOccupant(occupant, newNickname, presence);
    }

    @Override
    public void removeRemoteOccupant(MUCOccupant occupant, Integer statusCodeOrNull) {
        room.removeRemoteOccupant(occupant, statusCodeOrNull);
    }

    @Override
    public void removeLocalOccupantForConflict(MUCOccupant occupant) {
        room.removeLocalOccupantForConflict(occupant);
    }

    @Override
    public void kickLocalOccupant(MUCOccupant occupant, String actorNickname, String reason) {
        room.kickLocalOccupantForFederation(occupant, actorNickname, reason);
    }

    @Override
    public void tellOfRemoteKick(MUCOccupant occupant, JID peer, String actorNickname) {
        room.tellOfFederatedKick(occupant, peer, actorNickname);
    }

    @Override
    public void tellOfKickNotCarriedOut(MUCOccupant moderator, String kickedNickname, JID peer, boolean refused) {
        room.tellOfRelayedKickNotCarriedOut(moderator, kickedNickname, peer, refused);
    }

    @Override
    public void deliverFederatedMessage(Message message, MUCOccupant author) {
        // Broadcast locally and store in the history and conversation log, as MUCRoom.send does for any message (FMUC
        // passes it on itself), then fire the event that MUCRoom.sendPublicMessage fires for a local message, so that
        // plugins see a federated message as they see a local one.
        room.send(message, author);
        MUCEventDispatcher.messageReceived(room.getJID(), author.getUserAddress(), author.getNickname(), message);
    }

    @Override
    public void deliverFederatedPrivateMessage(Message message, MUCOccupant sender, MUCOccupant recipient) {
        room.deliverFederatedPrivateMessage(message, sender, recipient);
    }

    @Override
    public boolean applyFederatedSubject(Message subject, Instant stamp) {
        // The subject comes from the occupant address, in the local room, of the remote occupant that set it.
        final JID from = subject.getFrom();
        if (from != null && from.getResource() == null) {
            // The subject with which another node completes its answer to a join request, sent from its bare address.
            final String before = room.getSubject();
            room.applyFederatedJoinSubject(subject, from, stamp);
            return !Objects.equals(before, subject.getSubject());
        }
        MUCOccupant actor = null;
        if (from != null && from.getResource() != null) {
            for (final MUCOccupant occupant : room.getOccupants()) {
                if (occupant.isRemoteFmuc() && from.equals(occupant.getOccupantJID())) {
                    actor = occupant;
                    break;
                }
            }
        }
        if (actor == null) {
            return false;
        }
        final String before = room.getSubject();
        room.applyFederatedSubject(subject, actor, stamp);
        return !Objects.equals(before, subject.getSubject());
    }

    @Override
    public void restampSubject(Instant setAt) {
        room.restampFederatedSubject(setAt);
    }

    @Override
    public Message getSubjectStanza() {
        return room.getSubjectStanza();
    }

    @Override
    public Instant getSubjectTime() {
        final Message subject = room.getSubjectStanza();
        if (subject == null) {
            return null;
        }
        // The room's own delay element, which it adds last; one from elsewhere can come before it.
        Element delay = null;
        for (final Element candidate : subject.getElement().elements(QName.get("delay", "urn:xmpp:delay"))) {
            if (room.getJID().toBareJID().equals(candidate.attributeValue("from"))) {
                delay = candidate;
            }
        }
        if (delay == null || delay.attributeValue("stamp") == null) {
            return null;
        }
        try {
            final Date time = new XMPPDateTimeFormat().parseString(delay.attributeValue("stamp"));
            return time == null ? null : time.toInstant();
        } catch (ParseException e) {
            return null;
        }
    }

    @Override
    public List<Message> getHistory(HistoryRequest requestOrNull) {
        // The whole history is returned. FMUCHandler asks for all of it and applies a request itself, because it
        // compares 'since' and 'seconds' with the time at which the room accepted each message, not the time the
        // sender's server gave it, so that the clocks of other servers do not decide what a joiner is sent.
        final List<Message> result = new ArrayList<>();
        final Iterator<Message> history = room.getRoomHistory().getMessageHistory();
        while (history.hasNext()) {
            result.add(history.next().createCopy());
        }
        return result;
    }

    @Override
    public void mergeHistory(List<Message> messages) {
        // Without the authors, each message is attributed to its occupant address in the room.
        final List<JID> authors = new ArrayList<>();
        for (final Message message : messages) {
            authors.add(message.getFrom());
        }
        room.mergeFederatedHistory(messages, authors);
    }

    @Override
    public void mergeHistory(List<Message> messages, List<JID> authors) {
        room.mergeFederatedHistory(messages, authors);
    }

    @Override
    public int getHistoryLimit() {
        // The history strategy of a room defers to that of its service, which is the one that holds the settings.
        final HistoryStrategy strategy = room.getMUCService().getHistoryStrategy();
        switch (strategy.getType()) {
            case all:
                return Integer.MAX_VALUE;
            case number:
                return strategy.getMaxNumber();
            default:
                return 0;
        }
    }

    @Override
    public boolean keepsHistoryAcrossRestart() {
        // MUCPersistenceManager.loadHistory reloads the history of a persistent room from its conversation log.
        return room.isPersistent() && room.isLogEnabled();
    }
}
