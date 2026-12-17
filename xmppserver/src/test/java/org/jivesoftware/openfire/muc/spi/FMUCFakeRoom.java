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
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * A room for unit tests of {@link FMUCHandler}: it holds settings, occupants, a subject and history that a test sets,
 * does what the handler asks of it, and records every request in the order received.
 *
 * It does what the contract of {@link FMUCRoom} says and nothing else: it applies no rule of its own, except that it
 * honours a request for limited history as a room does ('since' and 'seconds' against the time at which it accepted
 * each message, and 'maxstanzas'), whether the handler passes the request on or limits the history itself. An occupant is a
 * subclass of {@link MUCOccupant} that answers from a record held here, so that the room can record the node
 * through which a remote occupant is known without access to the package-private setter of that class.
 *
 * A local occupant has no FMUC node and no reported FMUC address. A remote occupant has the node that announced it,
 * and its user address and reported FMUC address are the address that the node gave for it.
 *
 * @author Matthew Vivian
 */
final class FMUCFakeRoom implements FMUCRoom
{
    /**
     * What the room holds for one occupant.
     */
    static final class Entry
    {
        final MUCOccupant occupant;
        final JID node;
        final JID user;
        String nickname;
        Role role;
        Affiliation affiliation;
        Presence presence;

        /**
         * The stanzas that were sent straight to this occupant, through {@link MUCOccupant#send(Packet)}.
         */
        final List<Packet> sentDirectly = new ArrayList<>();

        Entry(MUCOccupant occupant, JID node, JID user, String nickname, Role role, Affiliation affiliation, Presence presence) {
            this.occupant = occupant;
            this.node = node;
            this.user = user;
            this.nickname = nickname;
            this.role = role;
            this.affiliation = affiliation;
            this.presence = presence;
        }
    }

    /**
     * A remote occupant that the handler asked the room to remove.
     */
    record Removal(JID node, JID user, String nickname, Integer statusCode) {}

    /**
     * A message that the handler gave to the room, with the way in which it did so.
     */
    record Given(Message message, boolean merged, MUCOccupant author) {}

    /**
     * A private message that the handler asked the room to deliver to a local occupant.
     */
    record PrivateDelivery(Message message, MUCOccupant sender, MUCOccupant recipient) {}

    /**
     * A subject that the handler asked the room to store.
     */
    record AppliedSubject(Message subject, Instant stamp) {}

    /**
     * A local occupant that the handler asked the room to remove as kicked by a moderator of another room.
     */
    record Kick(String nickname, String actorNickname, String reason) {}

    /**
     * A local occupant that the handler asked the room to tell that another room removed it, without removing it here.
     */
    record ToldOfKick(String nickname, JID peer, String actorNickname) {}

    /**
     * A local moderator that the handler asked the room to tell that the room through which an occupant is known did not
     * carry out the moderator's kick of that occupant: it refused it, or did not report the occupant gone in time.
     */
    record ToldOfKickNotCarriedOut(String moderatorNickname, String kickedNickname, JID peer, boolean refused) {}

    private final JID jid;

    /**
     * The source of the time at which the room stores a message in its history.
     */
    private final java.time.Clock clock;

    boolean federationEnabled = true;
    JID outboundPeer;
    FMUCMode outboundMode = FMUCMode.MasterMaster;
    Set<JID> permittedNodes = new LinkedHashSet<>();
    boolean moderated;
    boolean occupantsCanChangeSubject;
    boolean semiAnonymous;

    /**
     * Whether the room has its history back after a restart, as a persistent room that logs its conversation does.
     */
    boolean keepsHistoryAcrossRestart;

    /**
     * Who may send private messages in the room: "anyone", "participants", "moderators" or "none".
     */
    String privateMessagePolicy = "anyone";

    /**
     * The number of messages that the history of the room keeps.
     */
    int historyLimit = 25;

    Message subject;
    Instant subjectTime;
    /**
     * The history of the room, oldest first. Add to it with {@link #store(Message)}.
     */
    final List<Message> history = new ArrayList<>();

    /**
     * For each message in the history, the time at which the room accepted it.
     */
    private final List<Instant> historyAcceptedAt = new ArrayList<>();

    private final List<Entry> entries = new ArrayList<>();
    private final Map<MUCOccupant, Entry> byOccupant = new IdentityHashMap<>();

    /**
     * Every request that changes the room, in the order received, as short text ("admit Ben", "remove Ben").
     */
    final List<String> events = new ArrayList<>();

    final List<Entry> admitted = new ArrayList<>();
    final List<Entry> updated = new ArrayList<>();
    final List<String> renamed = new ArrayList<>();
    final java.util.Map<String, JID> reservedNicknames = new java.util.HashMap<>();
    final List<Removal> removed = new ArrayList<>();
    final List<MUCOccupant> removedForConflict = new ArrayList<>();
    final List<Kick> kicked = new ArrayList<>();
    final List<ToldOfKick> toldOfRemoteKick = new ArrayList<>();
    final List<ToldOfKickNotCarriedOut> toldOfKickNotCarriedOut = new ArrayList<>();
    final List<Given> given = new ArrayList<>();
    final List<PrivateDelivery> privateDeliveries = new ArrayList<>();
    final List<AppliedSubject> appliedSubjects = new ArrayList<>();
    final List<HistoryRequest> historyRequests = new ArrayList<>();
    int historyReads;

    FMUCFakeRoom(JID jid, java.time.Clock clock) {
        this.jid = jid;
        this.clock = clock;
    }

    // --- What a test does to the room -------------------------------------------------------------------------------

    /**
     * Adds a user who joined the room directly.
     */
    MUCOccupant addLocalOccupant(String nickname, JID user, Role role, Affiliation affiliation, Presence presence) {
        return add(null, user, nickname, role, affiliation, presence).occupant;
    }

    /**
     * Removes an occupant without telling anyone, as the room does once a leave has been broadcast.
     */
    void removeSilently(MUCOccupant occupant) {
        final Entry entry = byOccupant.remove(occupant);
        entries.remove(entry);
    }

    /**
     * Stores a message in the history of the room, as the room does for a message that it broadcasts: a copy that
     * carries the time of storing as a delayed-delivery element, unless the message has one already.
     */
    void store(Message message) {
        final Message copy = message.createCopy();
        if (copy.getChildElement("delay", "urn:xmpp:delay") == null) {
            copy.addChildElement("delay", "urn:xmpp:delay")
                .addAttribute("stamp", clock.instant().toString())
                .addAttribute("from", jid.toBareJID());
        }
        history.add(copy);
        historyAcceptedAt.add(clock.instant());
    }

    Entry entry(MUCOccupant occupant) {
        return Objects.requireNonNull(byOccupant.get(occupant), "not an occupant of the fake room");
    }

    /**
     * The occupant with a nickname, or null when the room has none.
     */
    MUCOccupant occupant(String nickname) {
        return entries.stream().filter(entry -> entry.nickname.equals(nickname)).map(entry -> entry.occupant).findFirst().orElse(null);
    }

    /**
     * The nicknames of the occupants known through a node (null for the local occupants), sorted.
     */
    List<String> nicknamesThrough(JID node) {
        return entries.stream().filter(entry -> Objects.equals(entry.node, node)).map(entry -> entry.nickname).sorted().collect(Collectors.toList());
    }

    /**
     * Forgets the requests recorded so far. The occupants, subject and history stay.
     */
    void forgetRequests() {
        events.clear();
        admitted.clear();
        updated.clear();
        renamed.clear();
        removed.clear();
        removedForConflict.clear();
        kicked.clear();
        toldOfRemoteKick.clear();
        toldOfKickNotCarriedOut.clear();
        given.clear();
        privateDeliveries.clear();
        appliedSubjects.clear();
        historyRequests.clear();
        historyReads = 0;
        entries.forEach(entry -> entry.sentDirectly.clear());
    }

    /**
     * Adds an occupant, which answers from its entry ({@link FakeOccupant}).
     */
    private Entry add(JID node, JID user, String nickname, Role role, Affiliation affiliation, Presence presence) {
        final FakeOccupant occupant = new FakeOccupant();
        final Entry entry = new Entry(occupant, node, user, nickname, role, affiliation, inRoom(presence, nickname));
        occupant.entry = entry;
        entries.add(entry);
        byOccupant.put(occupant, entry);
        return entry;
    }

    /**
     * An occupant of the fake room: a {@link MUCOccupant} whose every public method answers from its entry, or, where
     * the entry holds nothing for it, as an unstubbed mock would (null, false, or nothing done). Two occupants are equal
     * only when they are the same object.
     *
     * It is a plain subclass rather than a Mockito mock because a test of the limits of R79 makes a thousand occupants,
     * and for each one it admits the handler looks at every occupant already in the room: about a million calls, each of
     * which costs a mock a walk of the stack, so that such a test took seconds.
     */
    private final class FakeOccupant extends MUCOccupant
    {
        private Entry entry;

        @Override
        public synchronized Presence getPresence() {
            return entry.presence.createCopy();
        }

        @Override
        public synchronized void setPresence(Presence newPresence) {
            entry.presence = inRoom(newPresence, entry.nickname);
        }

        @Override
        public Role getRole() {
            return entry.role;
        }

        @Override
        public Affiliation getAffiliation() {
            return entry.affiliation;
        }

        @Override
        public String getNickname() {
            return entry.nickname;
        }

        @Override
        public String getOccupantId() {
            return "occupant-id-of-" + entry.user;
        }

        @Override
        public void changeNickname(String nickname) {
            // As an unstubbed mock: the room renames an occupant through renameRemoteOccupant.
        }

        @Override
        public JID getOccupantJID() {
            return new JID(jid.getNode(), jid.getDomain(), entry.nickname);
        }

        @Override
        public JID getUserAddress() {
            return entry.user;
        }

        @Override
        public JID getReportedFmucAddress() {
            return entry.node != null ? entry.user : null;
        }

        @Override
        public void setReportedFmucAddress(JID reportedFmucAddress) {
            // As an unstubbed mock.
        }

        @Override
        public boolean isRemoteFmuc() {
            return entry.node != null;
        }

        @Override
        public JID getFmucNode() {
            return entry.node;
        }

        @Override
        public boolean isFmucAddressWithheld() {
            // As the room records it on admission, update and rename: withheld when the presence gives no real address.
            if (entry.node == null || entry.presence == null) {
                return false;
            }
            final org.dom4j.Element x = entry.presence.getChildElement("x", "http://jabber.org/protocol/muc#user");
            final org.dom4j.Element item = x == null ? null : x.element("item");
            return item == null || item.attributeValue("jid") == null || item.attributeValue("jid").isBlank();
        }

        @Override
        public boolean isVoiceOnly() {
            return false;
        }

        @Override
        public void send(Packet packet) {
            entry.sentDirectly.add(packet.createCopy());
        }

        @Override
        @SuppressWarnings("deprecation")
        public void augmentOutboundStanzaWithFMUCData(Packet packet) {
            // As an unstubbed mock.
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this);
        }

        @Override
        public boolean equals(Object obj) {
            return this == obj;
        }

        @Override
        public String toString() {
            return "occupant " + entry.nickname + " (" + entry.user + ")";
        }
    }

    private Presence inRoom(Presence presence, String nickname) {
        final Presence copy = presence.createCopy();
        copy.setFrom(new JID(jid.getNode(), jid.getDomain(), nickname));
        return copy;
    }

    // --- FMUCRoom ---------------------------------------------------------------------------------------------------

    @Override
    public JID getJID() {
        return jid;
    }

    @Override
    public boolean isFederationEnabled() {
        return federationEnabled;
    }

    /**
     * Whether clustering is enabled or started on the server of this room, which a test sets (R81).
     */
    boolean clusteringConfiguredOrStarted;

    /**
     * Returns whether clustering is enabled or started on the server of this room (R81). The interface gains this method
     * with R81, so it is not marked as an override here; the room of a real server answers from the cluster manager.
     *
     * @return true while clustering is enabled or started.
     */
    public boolean isClusteringConfiguredOrStarted() {
        return clusteringConfiguredOrStarted;
    }

    @Override
    public JID getOutboundPeer() {
        return outboundPeer;
    }

    @Override
    public FMUCMode getOutboundMode() {
        return outboundMode;
    }

    @Override
    public Set<JID> getPermittedNodes() {
        return permittedNodes;
    }

    @Override
    public boolean isModerated() {
        return moderated;
    }

    @Override
    public boolean canOccupantsChangeSubject() {
        return occupantsCanChangeSubject;
    }

    @Override
    public boolean isSemiAnonymous() {
        return semiAnonymous;
    }

    @Override
    public String getPrivateMessagePolicy() {
        return privateMessagePolicy;
    }

    @Override
    public Collection<MUCOccupant> getOccupants() {
        return entries.stream().map(entry -> entry.occupant).collect(Collectors.toList());
    }

    @Override
    public MUCOccupant admitRemoteOccupant(JID node, JID author, String nickname, Role role, Affiliation affiliation, Presence presence) {
        final Entry entry = add(node, author, nickname, role, affiliation, presence);
        admitted.add(entry);
        events.add("admit " + nickname);
        return entry.occupant;
    }

    @Override
    public void updateRemoteOccupant(MUCOccupant occupant, Role role, Affiliation affiliation, Presence presence) {
        final Entry entry = entry(occupant);
        entry.role = role;
        entry.affiliation = affiliation;
        entry.presence = inRoom(presence, entry.nickname);
        updated.add(entry);
        events.add("update " + entry.nickname);
    }

    @Override
    public void renameRemoteOccupant(MUCOccupant occupant, String newNickname, Presence presence) {
        final Entry entry = entry(occupant);
        renamed.add(entry.nickname + " -> " + newNickname);
        events.add("rename " + entry.nickname + " to " + newNickname);
        entry.nickname = newNickname;
        entry.presence = inRoom(presence, newNickname);
    }

    @Override
    public void removeRemoteOccupant(MUCOccupant occupant, Integer statusCodeOrNull) {
        final Entry entry = entry(occupant);
        entries.remove(entry);
        byOccupant.remove(occupant);
        removed.add(new Removal(entry.node, entry.user, entry.nickname, statusCodeOrNull));
        events.add("remove " + entry.nickname);
    }

    @Override
    public void removeLocalOccupantForConflict(MUCOccupant occupant) {
        final Entry entry = entry(occupant);
        entries.remove(entry);
        byOccupant.remove(occupant);
        removedForConflict.add(occupant);
        events.add("conflict " + entry.nickname);
    }

    @Override
    public void kickLocalOccupant(MUCOccupant occupant, String actorNickname, String reason) {
        final Entry entry = entry(occupant);
        entries.remove(entry);
        byOccupant.remove(occupant);
        kicked.add(new Kick(entry.nickname, actorNickname, reason));
        events.add("kick " + entry.nickname);
    }

    @Override
    public void tellOfRemoteKick(MUCOccupant occupant, JID peer, String actorNickname) {
        toldOfRemoteKick.add(new ToldOfKick(entry(occupant).nickname, peer, actorNickname));
        events.add("tell " + entry(occupant).nickname);
    }

    @Override
    public void tellOfKickNotCarriedOut(MUCOccupant moderator, String kickedNickname, JID peer, boolean refused) {
        toldOfKickNotCarriedOut.add(new ToldOfKickNotCarriedOut(entry(moderator).nickname, kickedNickname, peer, refused));
        events.add("tell moderator " + entry(moderator).nickname);
    }

    @Override
    public void deliverFederatedMessage(Message message, MUCOccupant author) {
        given.add(new Given(message.createCopy(), false, author));
        store(message);
        events.add("deliver " + message.getBody());
    }

    @Override
    public void deliverFederatedPrivateMessage(Message message, MUCOccupant sender, MUCOccupant recipient) {
        privateDeliveries.add(new PrivateDelivery(message.createCopy(), sender, recipient));
        events.add("private " + message.getBody());
    }

    @Override
    public boolean applyFederatedSubject(Message subject, Instant stamp) {
        final boolean changed = this.subject == null || !Objects.equals(this.subject.getSubject(), subject.getSubject());
        appliedSubjects.add(new AppliedSubject(subject.createCopy(), stamp));
        events.add("subject " + subject.getSubject());
        this.subject = subject.createCopy();
        this.subjectTime = stamp;
        return changed;
    }

    @Override
    public Message getSubjectStanza() {
        return subject == null ? null : subject.createCopy();
    }

    @Override
    public Instant getSubjectTime() {
        return subjectTime;
    }

    /**
     * Returns the number of messages that the history of the room keeps, which limits how much history a pending
     * join answer may hold. The interface gains this method after the commit that these tests were first written
     * against, so it is not marked as an override here.
     *
     * @return the number of messages that the history keeps.
     */
    public int getHistoryLimit() {
        return historyLimit;
    }

    @Override
    public boolean keepsHistoryAcrossRestart() {
        return keepsHistoryAcrossRestart;
    }

    @Override
    public List<Message> getHistory(HistoryRequest requestOrNull) {
        historyReads++;
        historyRequests.add(requestOrNull);
        final List<Message> result = new ArrayList<>();
        for (int i = 0; i < history.size(); i++) {
            // 'since' and 'seconds' are compared with the time at which the room accepted each message.
            final Instant acceptedAt = historyAcceptedAt.get(i);
            if (requestOrNull != null && requestOrNull.getSince() != null && acceptedAt.isBefore(requestOrNull.getSince().toInstant())) {
                continue;
            }
            if (requestOrNull != null && requestOrNull.getSeconds() >= 0 && acceptedAt.isBefore(clock.instant().minusSeconds(requestOrNull.getSeconds()))) {
                continue;
            }
            result.add(history.get(i).createCopy());
        }
        if (requestOrNull != null && requestOrNull.getMaxStanzas() >= 0 && result.size() > requestOrNull.getMaxStanzas()) {
            return new ArrayList<>(result.subList(result.size() - requestOrNull.getMaxStanzas(), result.size()));
        }
        return result;
    }

    @Override
    public void mergeHistory(List<Message> messages) {
        for (final Message message : messages) {
            given.add(new Given(message.createCopy(), true, null));
            store(message);
            events.add("merge " + message.getBody());
        }
    }

    @Override
    public JID getMemberForReservedNickname(String nickname) {
        return nickname == null ? null : reservedNicknames.get(nickname);
    }
}
