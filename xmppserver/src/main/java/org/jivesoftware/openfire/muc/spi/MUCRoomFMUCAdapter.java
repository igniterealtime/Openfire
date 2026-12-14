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

import org.dom4j.Element;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.ForbiddenException;
import org.jivesoftware.openfire.muc.HistoryRequest;
import org.jivesoftware.openfire.muc.HistoryStrategy;
import org.jivesoftware.openfire.muc.MUCEventDispatcher;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MUCRoomHistory;
import org.jivesoftware.openfire.muc.Role;
import org.jivesoftware.util.XMPPDateTimeFormat;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import javax.annotation.Nonnull;
import java.text.ParseException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Gives {@link FMUCHandler} what it needs from a {@link MUCRoom}.
 *
 * @author Matthew Vivian
 */
final class MUCRoomFMUCAdapter implements FMUCRoom
{
    private final MUCRoom room;

    /**
     * Creates an adapter for a room.
     *
     * @param room the room.
     */
    MUCRoomFMUCAdapter(@Nonnull final MUCRoom room) {
        this.room = room;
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
        throw new UnsupportedOperationException("Not implemented yet.");
    }

    @Override
    public void removeRemoteOccupant(MUCOccupant occupant, Integer statusCodeOrNull) {
        room.removeRemoteOccupant(occupant, statusCodeOrNull);
    }

    @Override
    public void removeLocalOccupantForConflict(MUCOccupant occupant) {
        throw new UnsupportedOperationException("Not implemented yet.");
    }

    @Override
    public void deliverFederatedMessage(Message message, MUCOccupant author) {
        // Broadcast locally, store in the history and conversation log and pass on, as MUCRoom.send does for any
        // message, then fire the event that MUCRoom.sendPublicMessage fires for a local message (R68).
        room.send(message, author);
        MUCEventDispatcher.messageReceived(room.getJID(), author.getUserAddress(), author.getNickname(), message);
    }

    @Override
    public void deliverFederatedPrivateMessage(Message message, MUCOccupant sender, MUCOccupant recipient) {
        throw new UnsupportedOperationException("Not implemented yet.");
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
    public Message getSubjectStanza() {
        return room.getSubjectStanza();
    }

    @Override
    public Instant getSubjectTime() {
        final Message subject = room.getSubjectStanza();
        if (subject == null) {
            return null;
        }
        final Element delay = subject.getChildElement("delay", "urn:xmpp:delay");
        if (delay == null || delay.attributeValue("stamp") == null) {
            return null;
        }
        try {
            return new XMPPDateTimeFormat().parseString(delay.attributeValue("stamp")).toInstant();
        } catch (ParseException e) {
            return null;
        }
    }

    @Override
    public List<Message> getHistory(HistoryRequest requestOrNull) {
        // The whole history is returned: limiting it by the request (R35) is not applied yet.
        final List<Message> result = new ArrayList<>();
        final Iterator<Message> history = room.getRoomHistory().getMessageHistory();
        while (history.hasNext()) {
            result.add(history.next().createCopy());
        }
        return result;
    }

    @Override
    public void mergeHistory(List<Message> messages) {
        throw new UnsupportedOperationException("Not implemented yet.");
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
    public String getName() {
        return room.getName();
    }

    @Override
    public String getServiceDomain() {
        return room.getMUCService().getServiceDomain();
    }

    @Override
    public MUCOccupant getOccupantByFullJID(JID userAddress) {
        return room.getOccupantByFullJID(userAddress);
    }

    @Override
    public void send(Packet packet, MUCOccupant sender) {
        room.send(packet, sender);
    }

    @Override
    public void changeSubject(Message packet, MUCOccupant actor) throws ForbiddenException {
        room.changeSubject(packet, actor);
    }

    @Override
    public MUCRoomHistory getRoomHistory() {
        return room.getRoomHistory();
    }

    @Override
    public boolean alreadyJoinedWithThisNick(JID realJID, String nickname) {
        return room.alreadyJoinedWithThisNick(realJID, nickname);
    }

    @Override
    public MUCOccupant createOccupant(String nickname, Role role, Affiliation affiliation, JID userJid, Presence presence) {
        return new MUCOccupant(room, nickname, role, affiliation, userJid, presence);
    }

    @Override
    public MUCOccupant createRoomSelfRepresentation() {
        return MUCOccupant.createRoomSelfRepresentation(room);
    }

    @Override
    public void addOccupant(MUCOccupant occupant) {
        room.addOccupant(occupant);
    }

    @Override
    public CompletableFuture<Void> sendInitialPresenceToExistingOccupants(MUCOccupant joinedOccupant) {
        return room.sendInitialPresenceToExistingOccupants(joinedOccupant);
    }

    @Override
    public CompletableFuture<Void> sendLeavePresenceToExistingOccupants(MUCOccupant leavingOccupant) {
        return room.sendLeavePresenceToExistingOccupants(leavingOccupant);
    }

    @Override
    public void removeOccupant(MUCOccupant occupant) {
        room.removeOccupant(occupant);
    }
}
