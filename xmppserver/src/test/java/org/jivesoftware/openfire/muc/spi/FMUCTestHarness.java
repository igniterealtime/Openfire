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

import org.apache.logging.log4j.Level;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.Property;
import org.dom4j.DocumentException;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.dom4j.QName;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.openfire.muc.Role;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/**
 * What the unit tests of {@link FMUCHandler} share: a handler on a fake room with a recording outbox and a clock that
 * the test moves, the events that a room and a peer feed into the handler, and stanzas in the wire format of the FMUC
 * profile (doc/plans/2026-11-28-fmuc-federated-muc-rework.md).
 *
 * The room under test is {@link #ROOM}. {@link #NORTH} is the room that it is configured to join (its outbound peer),
 * so towards NORTH the room under test is the joining node. {@link #WEST} and {@link #EAST} are rooms that join the
 * room under test, so towards them it is the joined node.
 *
 * Local events are fed in as MUCRoom feeds them:
 *
 * - a user joins: the occupant is added to the room, then {@code join(occupant)}, then {@code propagate} of the
 *   occupant's presence (MUCRoom.joinRoom, sendInitialPresenceToExistingOccupants);
 * - a presence update: the occupant's presence is replaced, then {@code propagate} of it;
 * - a leave: {@code propagate} of the unavailable presence with role 'none' while the occupant is still listed, after
 *   which the room removes the occupant (MUCRoom.leaveRoom);
 * - a nickname change: {@code propagate} of the unavailable presence with status 303 under the old nickname, then of
 *   the occupant's presence under the new one (MultiUserChatServiceImpl, MUCRoom.nicknameChanged);
 * - a groupchat message or a subject change: {@code propagate} of the message, from the occupant's address in the
 *   room, after which the room stores it (MUCRoom.broadcast);
 * - a private message to a remote occupant: {@code propagate} of the message, of type 'chat', from the sender's
 *   address in the room to the recipient's address in the room.
 *
 * Stanzas from another node go to {@code process}, also an error or a collision that still carries its 'fmuc'
 * element; error stanzas without that element, which is how the server-to-server layer returns what it cannot
 * deliver, go to {@code processPeerError}; answers to probes, an undeliverable probe among them, go to
 * {@code processProbeAnswer}.
 *
 * FMUC is switched on and off for the server with {@link FMUCServiceCoordinator#FMUC_ENABLED}, and for the room with
 * {@link FMUCRoom#isFederationEnabled()}. A test that changes a setting of the room, or either switch, then calls
 * {@code applyConfigurationChanges}. A room that is destroyed is {@code stop}; an administrator who stops a
 * federation is {@code stopOutbound}, {@code stopInbound(JID)} or {@code stopInbound()}.
 *
 * The executor runs the flush of queued stanzas at once, so everything that an event causes to be sent is in the
 * outbox when the event returns.
 *
 * @author Matthew Vivian
 */
final class FMUCTestHarness
{
    static final String FMUC_NS = "http://isode.com/protocol/fmuc";
    static final String MUC_NS = "http://jabber.org/protocol/muc";
    static final String MUC_USER_NS = "http://jabber.org/protocol/muc#user";
    static final String DELAY_NS = "urn:xmpp:delay";
    static final String PING_NS = "urn:xmpp:ping";
    static final String STANZA_ID_NS = "urn:xmpp:sid:0";
    static final QName FMUC = QName.get("fmuc", FMUC_NS);

    /**
     * The room under test.
     */
    static final JID ROOM = new JID("harbour@talk." + Fixtures.XMPP_DOMAIN);

    /**
     * The room that the room under test joins.
     */
    static final JID NORTH = new JID("orchard@rooms.north.example");

    /**
     * A room that joins the room under test.
     */
    static final JID WEST = new JID("quay@chat.west.example");

    /**
     * Another room that joins the room under test.
     */
    static final JID EAST = new JID("mill@chat.east.example");

    /**
     * A room that has nothing to do with the room under test.
     */
    static final JID STRANGER = new JID("cellar@muc.elsewhere.example");

    static final Instant START = Instant.parse("2026-11-28T10:00:00Z");

    private static final DateTimeFormatter XEP_0082 = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    /**
     * The longest that a test waits for what another thread does, such as the FMUC send thread sending what a room
     * handed it after the room's lock was released.
     */
    static final Duration ANOTHER_THREAD_WAIT = Duration.ofSeconds(5);

    /**
     * Waits for what another thread does: reads a value until it meets a condition, for at most
     * {@link #ANOTHER_THREAD_WAIT}, and returns the last value read, whether or not it met the condition, so that the
     * test's own assertion says what was missing.
     *
     * @param read reads the value, such as the stanzas sent so far that a test looks for.
     * @param done whether the value is what the test waits for.
     * @return the last value read.
     */
    static <T> T awaitFromAnotherThread(Supplier<T> read, Predicate<T> done) {
        final AtomicReference<T> last = new AtomicReference<>();
        try {
            Awaitility.await().atMost(ANOTHER_THREAD_WAIT).pollInSameThread().pollInterval(Duration.ofMillis(10)).until(() -> {
                final T value = read.get();
                last.set(value);
                return done.test(value);
            });
        } catch (ConditionTimeoutException e) {
            // The caller asserts on the last value, which says what did not happen in time.
        }
        return last.get();
    }

    /**
     * A clock that stands still until a test moves it.
     */
    static final class MutableClock extends Clock
    {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /**
     * An outbox that keeps a copy of every stanza it is asked to send, in order.
     */
    static final class RecordingOutbox implements FMUCOutbox
    {
        final List<Packet> sent = new ArrayList<>();

        @Override
        public void send(Packet stanza) {
            sent.add(stanza.createCopy());
        }
    }

    /**
     * The packet router of the mocked server. The handler under test sends through its outbox, so nothing must reach
     * this router.
     */
    static PacketRouter router;

    final MutableClock clock = new MutableClock(START);
    final FMUCFakeRoom room = new FMUCFakeRoom(ROOM, clock);
    final RecordingOutbox outbox = new RecordingOutbox();
    final AtomicReference<FMUCSettings> settings = new AtomicReference<>(FMUCSettings.defaults());

    /**
     * Settings for the peers of the given domains, in place of {@link #settings}, as a group chat service's overrides
     * for those peers would give them (R86).
     */
    final Map<String, FMUCSettings> peerSettings = new ConcurrentHashMap<>();

    /**
     * The state of the outgoing server-to-server session to each peer server's domain, as the handler reads it on each
     * tick (R90). A domain that is not listed has no session on this server.
     */
    final Map<String, FMUCLinkCloseSource.SessionState> outgoingSessions = new ConcurrentHashMap<>();

    /**
     * Where the handler reads the state of the outgoing session to a peer server's domain: {@link #outgoingSessions},
     * unless a test reads it from a session listener instead.
     */
    volatile Function<String, FMUCLinkCloseSource.SessionState> outgoingSessionSource = domain -> outgoingSessions.getOrDefault(domain, FMUCLinkCloseSource.SessionState.NONE);

    /**
     * A request of the handler to close the outgoing session to a peer server's domain, because a probe sent over it at
     * the given time went unanswered (R91).
     *
     * @param peerDomain the domain of the peer room's address.
     * @param probeSentAt when the probe that went unanswered was handed over for sending.
     */
    record StalledClose(String peerDomain, Instant probeSentAt) {}

    /**
     * The requests to close a stalled outgoing session that the handler made, in order, when {@link #stalledSessions}
     * is the recording default.
     */
    final List<StalledClose> stalledCloses = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Where the handler asks for a stalled outgoing session to be closed: by default, recorded in
     * {@link #stalledCloses}, unless a test closes it through a session listener instead.
     */
    volatile FMUCLinkCloseSource.StalledSessionCloser stalledSessions = (peerDomain, probeSentAt, now) -> {
        stalledCloses.add(new StalledClose(peerDomain, probeSentAt));
        return true;
    };

    /**
     * The properties of the room's group chat service, in memory.
     */
    final Map<String, String> serviceProperties = new ConcurrentHashMap<>();

    /**
     * The FMUC settings of the room's group chat service, over {@link #serviceProperties}. The handler reads from them
     * whether it carries out a kick that another room announced (R87); its timings come from {@link #settings} and
     * {@link #peerSettings}.
     */
    final FMUCServiceSettings serviceSettings = new FMUCServiceSettings(new FMUCServiceSettings.Store() {
        @Override
        public String get(String name) {
            return serviceProperties.get(name);
        }

        @Override
        public void set(String name, String value) {
            serviceProperties.put(name, value);
        }

        @Override
        public void delete(String name) {
            serviceProperties.remove(name);
        }

        @Override
        public java.util.Collection<String> names() {
            return List.copyOf(serviceProperties.keySet());
        }
    }, FMUCSettings::defaults);

    /**
     * Where the handler under test finds its settings.
     */
    private final FMUCSettings.Source source = new FMUCSettings.Source() {
        @Override
        public FMUCSettings forPeer(String peerDomain) {
            return settingsFor(peerDomain);
        }

        @Override
        public boolean carriesOutRemoteKicks(String roomName, String peerDomain) {
            return serviceSettings.carriesOutRemoteKicks(roomName, peerDomain);
        }
    };

    /**
     * The sender through which the handler under test sends. It writes on the thread that hands a stanza over, so
     * everything that may be written is in the outbox when an event returns.
     */
    final FMUCTransmitter transmitter;
    final FMUCHandler handler;

    /**
     * Creates a harness whose sender does not pace repairs: everything that an event causes to be sent is written at
     * once.
     */
    FMUCTestHarness() {
        this(Integer.MAX_VALUE, FMUCLimits.QUEUE_BOUND.property().getDefaultValue());
    }

    /**
     * Creates a harness whose sender paces repairs and holds a bounded number of stanzas, as the sender of a service
     * does.
     *
     * @param windowSize how many repair stanzas are written to a peer server before a probe must be answered.
     * @param queueBound how many stanzas may wait for a peer server at most.
     */
    FMUCTestHarness(int windowSize, int queueBound) {
        this(windowSize, queueBound, FMUCHighWaterMarkStore.NONE);
    }

    /**
     * Creates a harness whose handler keeps the room's high-water mark in the given store, so that a second harness
     * over the same store stands for the room after a restart of the server.
     *
     * @param marks where the high-water mark of the room is kept across a restart.
     */
    FMUCTestHarness(FMUCHighWaterMarkStore marks) {
        this(Integer.MAX_VALUE, FMUCLimits.QUEUE_BOUND.property().getDefaultValue(), marks);
    }

    /**
     * Creates a harness whose sender does not pace repairs and holds as many stanzas as the given bound says each time
     * a stanza is queued, so that a test can make the sender refuse stanzas for a while.
     *
     * @param queueBound how many stanzas may wait for a peer server at most.
     */
    FMUCTestHarness(java.util.function.IntSupplier queueBound) {
        this(() -> Integer.MAX_VALUE, queueBound, FMUCHighWaterMarkStore.NONE);
    }

    /**
     * Creates a harness whose sender paces repairs and holds as many stanzas as the given bound says each time a
     * stanza is queued.
     *
     * @param windowSize how many repair stanzas are written to a peer server before a probe must be answered.
     * @param queueBound how many stanzas may wait for a peer server at most.
     */
    FMUCTestHarness(int windowSize, java.util.function.IntSupplier queueBound) {
        this(() -> windowSize, queueBound, FMUCHighWaterMarkStore.NONE);
    }

    private FMUCTestHarness(int windowSize, int queueBound, FMUCHighWaterMarkStore marks) {
        this(() -> windowSize, () -> queueBound, marks);
    }

    private FMUCTestHarness(java.util.function.IntSupplier windowSize, java.util.function.IntSupplier queueBound, FMUCHighWaterMarkStore marks) {
        transmitter = new FMUCTransmitter(outbox, clock, source, Runnable::run, windowSize, queueBound);
        handler = new FMUCHandler(room, outbox, clock, source, transmitter, marks, domain -> outgoingSessionSource.apply(domain),
            (peerDomain, probeSentAt, now) -> stalledSessions.closeStalledOutgoingSession(peerDomain, probeSentAt, now));
    }

    /**
     * Returns the settings for a peer: those set for its domain in {@link #peerSettings}, otherwise {@link #settings}.
     */
    private FMUCSettings settingsFor(String peerDomain) {
        final FMUCSettings own = peerSettings.get(peerDomain);
        return own != null ? own : settings.get();
    }

    // --- The server around the handler ------------------------------------------------------------------------------

    /**
     * Prepares what the handler reads from the server: properties that can be set without a database, and a server
     * whose only domain is {@link Fixtures#XMPP_DOMAIN}. Switches FMUC on for the server.
     */
    static void startServer() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        final XMPPServer server = Fixtures.mockXMPPServer();
        doReturn(mock(MultiUserChatManager.class)).when(server).getMultiUserChatManager();
        router = mock(PacketRouter.class);
        doReturn(router).when(server).getPacketRouter();
        //noinspection deprecation
        XMPPServer.setInstance(server);
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(true);
    }

    /**
     * Sets the server-wide switch of FMUC.
     */
    static void setFmucEnabledForServer(boolean enabled) {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(enabled);
    }

    /**
     * Restores the properties that {@link #startServer()} set.
     */
    static void stopServer() {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
        Fixtures.clearExistingProperties();
    }

    // --- Time -------------------------------------------------------------------------------------------------------

    Instant now() {
        return clock.instant();
    }

    /**
     * Lets time pass, a second at a time, calling the handler's tick after each second, as the ticker of the service
     * does.
     */
    void elapse(Duration duration) {
        final Instant end = clock.instant().plus(duration);
        while (clock.instant().isBefore(end)) {
            clock.advance(Duration.ofSeconds(1));
            handler.tick(clock.instant());
        }
    }

    // --- Local events -----------------------------------------------------------------------------------------------

    /**
     * The real address of the local user with a nickname.
     */
    static JID localUser(String nickname) {
        return new JID(nickname.toLowerCase() + "@" + Fixtures.XMPP_DOMAIN + "/laptop");
    }

    /**
     * A user joins the room under test directly, with a presence that has no payload.
     */
    MUCOccupant localJoins(String nickname) {
        return localJoins(nickname, "");
    }

    /**
     * A user joins the room under test directly.
     *
     * @param payload child elements of the presence that the user joins with, as XML (for example a 'show' element).
     */
    MUCOccupant localJoins(String nickname, String payload) {
        final MUCOccupant occupant = addLocalOccupant(nickname, payload);
        handler.join(occupant);
        handler.propagate(occupant.getPresence(), occupant);
        return occupant;
    }

    /**
     * Adds a user to the room under test without telling the handler: a user who was in the room before the handler
     * was asked to do anything.
     */
    MUCOccupant addLocalOccupant(String nickname, String payload) {
        final JID user = localUser(nickname);
        return room.addLocalOccupant(nickname, user, Role.participant, Affiliation.none, localPresence(nickname, user, payload));
    }

    /**
     * A user of another server joins the room under test directly (over a server-to-server connection, not through a
     * federated node), with a presence that has no payload. The room holds this user as a local occupant whose real
     * address is on a domain that this server does not host.
     */
    MUCOccupant localJoinsFromAnotherServer(String nickname, JID user) {
        final MUCOccupant occupant = room.addLocalOccupant(nickname, user, Role.participant, Affiliation.none, localPresence(nickname, user, ""));
        handler.join(occupant);
        handler.propagate(occupant.getPresence(), occupant);
        return occupant;
    }

    private Presence localPresence(String nickname, JID user, String payload) {
        return presence("<presence to='" + ROOM + "/" + nickname + "'>" + payload
            + "<x xmlns='" + MUC_USER_NS + "'><item jid='" + user + "' affiliation='none' role='participant'/></x></presence>");
    }

    /**
     * A local occupant changes its presence.
     */
    void localUpdates(MUCOccupant occupant, String payload) {
        final FMUCFakeRoom.Entry entry = room.entry(occupant);
        final Presence updated = localPresence(entry.nickname, entry.user, payload);
        updated.setFrom(new JID(ROOM.getNode(), ROOM.getDomain(), entry.nickname));
        entry.presence = updated;
        handler.propagate(occupant.getPresence(), occupant);
    }

    /**
     * A local occupant leaves the room: the leave is propagated while the occupant is still listed, and the room then
     * removes the occupant.
     */
    void localLeaves(MUCOccupant occupant) {
        final Presence leave = occupant.getPresence();
        leave.setType(Presence.Type.unavailable);
        leave.setStatus(null);
        leave.getChildElement("x", MUC_USER_NS).element("item").addAttribute("role", "none");
        handler.propagate(leave, occupant);
        room.removeSilently(occupant);
    }

    /**
     * A local occupant changes its nickname.
     */
    void localRenames(MUCOccupant occupant, String newNickname) {
        final FMUCFakeRoom.Entry entry = room.entry(occupant);
        final Presence old = occupant.getPresence();
        old.setType(Presence.Type.unavailable);
        old.setStatus(null);
        final Element x = old.getChildElement("x", MUC_USER_NS);
        x.element("item").addAttribute("nick", newNickname);
        x.addElement("status").addAttribute("code", "303");
        handler.propagate(old, occupant);

        entry.nickname = newNickname;
        entry.presence.setFrom(new JID(ROOM.getNode(), ROOM.getDomain(), newNickname));
        handler.propagate(occupant.getPresence(), occupant);
    }

    /**
     * A local occupant sends a groupchat message, to which the room has given a stanza-id of its own.
     *
     * @return the message as the room broadcasts it.
     */
    Message localSays(MUCOccupant occupant, String id, String body) {
        return localSays(occupant, id, body, UUID.randomUUID().toString());
    }

    /**
     * A local occupant sends a groupchat message.
     *
     * @param stanzaIdOrNull the id of the stanza-id that the room gave the message, or null when stanza ids are off.
     * @return the message as the room broadcasts it.
     */
    Message localSays(MUCOccupant occupant, String id, String body, String stanzaIdOrNull) {
        final Message message = message("<message type='groupchat' from='" + occupant.getOccupantJID() + "' to='" + ROOM + "'"
            + (id == null ? "" : " id='" + id + "'") + "><body>" + body + "</body>"
            + (stanzaIdOrNull == null ? "" : "<stanza-id xmlns='" + STANZA_ID_NS + "' by='" + ROOM + "' id='" + stanzaIdOrNull + "'/>")
            + "</message>");
        handler.propagate(message.createCopy(), occupant);
        room.store(message);
        return message;
    }

    /**
     * A local occupant changes the subject of the room: the room stores the subject, then propagates the change.
     */
    void localSetsSubject(MUCOccupant occupant, String subject) {
        final Message change = message("<message type='groupchat' from='" + occupant.getOccupantJID() + "'><subject>" + subject + "</subject></message>");
        room.subject = change.createCopy();
        room.subject.addChildElement("delay", DELAY_NS).addAttribute("stamp", now().toString()).addAttribute("from", ROOM.toString());
        room.subjectTime = now();
        handler.propagate(change, occupant);
    }

    /**
     * A local occupant sends a private message to another occupant of the room.
     */
    Message localWhispers(MUCOccupant sender, MUCOccupant recipient, String body) {
        final Message message = message("<message type='chat' id='pm-" + UUID.randomUUID() + "' from='" + sender.getOccupantJID()
            + "' to='" + recipient.getOccupantJID() + "'><body>" + body + "</body></message>");
        handler.propagate(message.createCopy(), sender);
        return message;
    }

    // --- Events from other nodes ------------------------------------------------------------------------------------

    /**
     * A stanza arrives from another node.
     */
    void receive(String xml) {
        handler.process(parse(xml));
    }

    /**
     * Does something and returns what was logged meanwhile that a dropped stanza must not cause (R43, R72): any line at
     * level ERROR, and any line, at any level, that carries an exception. Each is described as its logger, level, message
     * and exception.
     */
    static List<String> errorsAndExceptionsLoggedDuring(Runnable action) {
        return loggedDuring(action, event -> event.getLevel().isMoreSpecificThan(Level.ERROR) || event.getThrown() != null);
    }

    /**
     * Does something and returns the lines at level WARN or above that the group chat code logged meanwhile, each
     * described as its logger, level, message and exception.
     */
    static List<String> warningsLoggedDuring(Runnable action) {
        return loggedDuring(action, event -> event.getLevel().isMoreSpecificThan(Level.WARN) && event.getLoggerName().startsWith("org.jivesoftware.openfire.muc"));
    }

    private static List<String> loggedDuring(Runnable action, java.util.function.Predicate<LogEvent> wanted) {
        final List<String> logged = Collections.synchronizedList(new ArrayList<>());
        final LoggerContext context = LoggerContext.getContext(false);
        final Configuration config = context.getConfiguration();
        final AbstractAppender recorder = new AbstractAppender(
            "fmuc-log-recorder-" + System.nanoTime(), null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(final LogEvent event) {
                if (wanted.test(event)) {
                    logged.add(event.getLoggerName() + " " + event.getLevel() + ": " + event.getMessage().getFormattedMessage() + ": " + event.getThrown());
                }
            }
        };
        recorder.start();
        config.addAppender(recorder);
        config.getRootLogger().addAppender(recorder, Level.ALL, null);
        context.updateLoggers();
        try {
            action.run();
        } finally {
            config.getRootLogger().removeAppender(recorder.getName());
            config.getAppenders().remove(recorder.getName());
            recorder.stop();
            context.updateLoggers();
        }
        return new ArrayList<>(logged);
    }

    /**
     * An error stanza arrives that a peer, or the server-to-server layer on its behalf, returned.
     */
    void receiveError(String xml) {
        handler.processPeerError(parse(xml));
    }

    /**
     * A stanza that the room under test sent comes back as Openfire returns one that it cannot deliver (measured
     * against a running server): a new stanza of the same kind, of type 'error', with the 'id' of the stanza that was
     * sent, from the address that the stanza was sent to, and with nothing of its content: no 'fmuc' element and no
     * other payload.
     */
    void returnUndelivered(Packet sent, PacketError.Condition condition) {
        final String addressing = " type='error' from='" + sent.getTo() + "' to='" + sent.getFrom() + "'" + (sent.getID() == null ? "" : " id='" + sent.getID() + "'");
        final String error = "<error type='cancel'><" + condition.toXMPP() + " xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error>";
        if (sent instanceof IQ) {
            handler.processProbeAnswer(iq("<iq" + addressing + ">" + error + "</iq>"));
        } else if (sent instanceof Message) {
            handler.processPeerError(parse("<message" + addressing + ">" + error + "</message>"));
        } else {
            handler.processPeerError(parse("<presence" + addressing + ">" + error + "</presence>"));
        }
    }

    /**
     * A stanza that the room under test sent comes back as Stream Management of this server returns one that the
     * peer's server did not acknowledge and that it gives up on (RequestingStreamManager): of type 'error', with the
     * 'id' of the stanza, from the address that the stanza was sent to, with the condition 'service-unavailable', and
     * with an error element that names this server as the entity that generated it. No error is returned for a
     * presence, which is dropped: see FMUCHandler#stanzaDropped(Packet).
     */
    void returnByThisServer(Packet sent) {
        final String addressing = " type='error' from='" + sent.getTo() + "' to='" + sent.getFrom() + "'" + (sent.getID() == null ? "" : " id='" + sent.getID() + "'");
        final String error = "<error type='cancel' by='" + Fixtures.XMPP_DOMAIN + "'><service-unavailable xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error>";
        if (sent instanceof IQ) {
            handler.processProbeAnswer(iq("<iq" + addressing + ">" + error + "</iq>"));
        } else if (sent instanceof Message) {
            handler.processPeerError(parse("<message" + addressing + ">" + error + "</message>"));
        } else {
            throw new IllegalArgumentException("Stream Management returns no error for a presence");
        }
    }

    /**
     * The peer answers a probe with a result.
     */
    void answerProbe(IQ probe) {
        handler.processProbeAnswer(IQ.createResultIQ(probe));
    }

    // --- Stanzas in the wire format, as another node sends them -------------------------------------------------------

    static String stamp(Instant instant) {
        return XEP_0082.format(instant);
    }

    /**
     * The address to which a node sends a stanza of one of its occupants: a joined node sends to the bare address of
     * the joining room, and a joining node to the occupant's nickname in the joined room.
     */
    private String addressFor(JID node, String nickname) {
        return node.equals(room.outboundPeer) ? ROOM.toString() : ROOM + "/" + nickname;
    }

    static String item(String role, String affiliation, String jidOrNull) {
        return "<x xmlns='" + MUC_USER_NS + "'><item" + (affiliation == null ? "" : " affiliation='" + affiliation + "'")
            + (role == null ? "" : " role='" + role + "'") + (jidOrNull == null ? "" : " jid='" + jidOrNull + "'") + "/></x>";
    }

    String fmucElement(String from) {
        return "<fmuc xmlns='" + FMUC_NS + "' from='" + from + "' sync_stamp='" + stamp(now()) + "'/>";
    }

    /**
     * A join request with the first-join marker.
     */
    String joinRequest(JID node, String nickname, String user) {
        return "<presence from='" + node + "/" + nickname + "' to='" + ROOM + "/" + nickname + "'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + user + "' initial='true' sync_stamp='" + stamp(now()) + "'/>"
            + "<x xmlns='" + MUC_NS + "'/>" + item("participant", "none", user) + "</presence>";
    }

    /**
     * A join request as the published XEP shows it: no marker and no timestamp.
     */
    String joinRequestWithoutMarker(JID node, String nickname, String user) {
        return "<presence from='" + node + "/" + nickname + "' to='" + ROOM + "/" + nickname + "'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + user + "'/>"
            + "<x xmlns='" + MUC_NS + "'/>" + item("participant", "none", user) + "</presence>";
    }

    /**
     * An available presence of an occupant of another node, as a participant without affiliation.
     */
    String peerPresence(JID node, String nickname, String user, String payload) {
        return peerPresence(node, nickname, user, payload, "participant", "none");
    }

    String peerPresence(JID node, String nickname, String user, String payload, String role, String affiliation) {
        return "<presence from='" + node + "/" + nickname + "' to='" + addressFor(node, nickname) + "'>" + payload
            + fmucElement(user) + item(role, affiliation, user) + "</presence>";
    }

    String peerLeave(JID node, String nickname, String user) {
        return "<presence type='unavailable' from='" + node + "/" + nickname + "' to='" + addressFor(node, nickname) + "'>"
            + fmucElement(user) + item("none", "none", null) + "</presence>";
    }

    /**
     * A live groupchat message of an occupant of another node.
     */
    String peerMessage(JID node, String nickname, String user, String idOrNull, String body, String originIdOrNull) {
        return "<message type='groupchat' from='" + node + "/" + nickname + "' to='" + ROOM + "'" + (idOrNull == null ? "" : " id='" + idOrNull + "'") + ">"
            + "<body>" + body + "</body>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + user + "' sync_stamp='" + stamp(now()) + "'"
            + (originIdOrNull == null ? "" : " origin_id='" + originIdOrNull + "'") + "/></message>";
    }

    /**
     * A groupchat message with its original time as a delayed-delivery element: history, or a message sent again.
     */
    String peerHistory(JID node, String nickname, String user, String idOrNull, String body, String originIdOrNull, Instant original) {
        return "<message type='groupchat' from='" + node + "/" + nickname + "' to='" + ROOM + "'" + (idOrNull == null ? "" : " id='" + idOrNull + "'") + ">"
            + "<body>" + body + "</body>"
            + "<delay xmlns='" + DELAY_NS + "' from='" + node + "' stamp='" + stamp(original) + "'/>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + user + "' sync_stamp='" + stamp(original) + "'"
            + (originIdOrNull == null ? "" : " origin_id='" + originIdOrNull + "'") + "/></message>";
    }

    /**
     * A live subject change by an occupant of another node.
     *
     * @param setAtOrNull the time at which the subject was set, or null to send no timestamp.
     */
    String peerSubject(JID node, String nickname, String user, String subject, Instant setAtOrNull) {
        return "<message type='groupchat' from='" + node + "/" + nickname + "' to='" + ROOM + "'><subject>" + subject + "</subject>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + user + "'" + (setAtOrNull == null ? "" : " sync_stamp='" + stamp(setAtOrNull) + "'") + "/></message>";
    }

    /**
     * The subject with which a joined node completes its answer to a join request: from its bare address, with the
     * time at which the subject was set.
     */
    String joinSubject(JID node, String subject, Instant setAt) {
        return "<message type='groupchat' from='" + node + "' to='" + ROOM + "'><subject>" + subject + "</subject>"
            + "<delay xmlns='" + DELAY_NS + "' from='" + node + "' stamp='" + stamp(setAt) + "'/>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + node + "' sync_stamp='" + stamp(setAt) + "'/></message>";
    }

    /**
     * An end notice.
     *
     * @param children the children of the 'fmuc' element, as XML: 'left', 'stop' or both.
     */
    static String endNotice(JID node, String children) {
        return "<presence from='" + node + "' to='" + ROOM + "'><fmuc xmlns='" + FMUC_NS + "'>" + children + "</fmuc></presence>";
    }

    static String refusal(JID node, String text) {
        return "<presence from='" + node + "' to='" + ROOM + "'><fmuc xmlns='" + FMUC_NS + "'><reject>" + text + "</reject></fmuc></presence>";
    }

    // --- Scenarios --------------------------------------------------------------------------------------------------

    /**
     * Makes the room under test a joining node that is federated with {@link #NORTH}: NORTH is its outbound peer, the
     * local user Ada joins, and NORTH answers the join request with the given stanzas followed by an empty subject.
     * What was sent and requested during the join is then forgotten.
     *
     * @param answer stanzas of the answer that precede the subject (occupants, history), as XML.
     * @return the occupant Ada.
     */
    MUCOccupant federateWithNorth(String... answer) {
        room.outboundPeer = NORTH;
        final MUCOccupant ada = localJoins("Ada");
        for (final String stanza : answer) {
            receive(stanza);
        }
        receive(joinSubject(NORTH, "", START.minusSeconds(3600)));
        final FMUCFederation federation = handler.getOutboundFederation();
        assertNotNull(federation, "scenario: the room under test must hold a federation with the room it joins once that room has answered");
        assertEquals(FMUCFederation.Phase.FEDERATED, federation.getPhase(), "scenario: the join must be complete once the subject of the answer has arrived");
        forget();
        return ada;
    }

    /**
     * Makes the room under test the joined node of a federation with a node: the node is put on the list of permitted
     * rooms and sends a join request, with the first-join marker, for one occupant. What was sent and requested
     * during the join is then forgotten.
     *
     * @param node the joining node.
     * @param nickname the nickname of the occupant that the join request is for.
     * @return the real address of that occupant.
     */
    String acceptJoinFrom(JID node, String nickname) {
        final String user = nickname.toLowerCase() + "@" + node.getDomain().substring(node.getDomain().indexOf('.') + 1) + "/phone";
        room.permittedNodes.add(node);
        receive(joinRequest(node, nickname, user));
        forget();
        return user;
    }

    /**
     * The federation with a node that joined the room under test, or null when there is none.
     */
    FMUCFederation inbound(JID node) {
        return handler.getInboundFederations().stream().filter(federation -> federation.getPeer().equals(node)).findFirst().orElse(null);
    }

    /**
     * Forgets what was sent and what the room was asked to do so far.
     */
    void forget() {
        outbox.sent.clear();
        room.forgetRequests();
    }

    // --- What was sent ----------------------------------------------------------------------------------------------

    List<Packet> sent() {
        return new ArrayList<>(outbox.sent);
    }

    /**
     * The stanzas sent to a room (its bare address or an occupant address in it), in order.
     */
    List<Packet> sentTo(JID node) {
        return outbox.sent.stream().filter(stanza -> stanza.getTo() != null && stanza.getTo().asBareJID().equals(node)).collect(Collectors.toList());
    }

    List<Presence> presencesTo(JID node) {
        return sentTo(node).stream().filter(Presence.class::isInstance).map(Presence.class::cast).collect(Collectors.toList());
    }

    List<Message> messagesTo(JID node) {
        return sentTo(node).stream().filter(Message.class::isInstance).map(Message.class::cast).collect(Collectors.toList());
    }

    /**
     * The probes (XMPP Ping requests) sent to a room, in order.
     */
    List<IQ> probesTo(JID node) {
        return sentTo(node).stream().filter(FMUCTestHarness::isProbe).map(IQ.class::cast).collect(Collectors.toList());
    }

    /**
     * The join requests sent to a room, in order.
     */
    List<Presence> joinRequestsTo(JID node) {
        return presencesTo(node).stream().filter(FMUCTestHarness::isJoinRequest).collect(Collectors.toList());
    }

    /**
     * The end notices sent to a room, in order.
     */
    List<Presence> endNoticesTo(JID node) {
        return presencesTo(node).stream().filter(FMUCTestHarness::isEndNotice).collect(Collectors.toList());
    }

    /**
     * The stanzas sent to a room that are not probes.
     */
    List<Packet> stanzasTo(JID node) {
        return sentTo(node).stream().filter(stanza -> !isProbe(stanza)).collect(Collectors.toList());
    }

    /**
     * Lets time pass until a probe has been sent to a node, for at most the given time.
     *
     * @return the probe, or null when none was sent in time.
     */
    IQ elapseUntilProbe(JID node, Duration atMost) {
        final Instant end = now().plus(atMost);
        while (probesTo(node).isEmpty() && now().isBefore(end)) {
            elapse(Duration.ofSeconds(1));
        }
        final List<IQ> probes = probesTo(node);
        return probes.isEmpty() ? null : probes.get(probes.size() - 1);
    }

    /**
     * Lets a room that is Waiting after its link went silent join again: time passes until the room probes the link,
     * for at most the given time, and the node answers that probe, at which the room sends its join request. Fails
     * when the room sends no probe in that time.
     *
     * @return the probe that was answered.
     */
    IQ elapseUntilProbeIsAnswered(JID node, Duration atMost) {
        final IQ probe = elapseUntilProbe(node, atMost);
        if (probe == null) {
            throw new AssertionError("scenario: a room whose link went silent must probe the link before it asks to join again, but sent: " + describe(sent()));
        }
        answerProbe(probe);
        return probe;
    }

    // --- Reading stanzas --------------------------------------------------------------------------------------------

    static Packet parse(String xml) {
        final Element element;
        try {
            element = DocumentHelper.parseText(xml).getRootElement();
        } catch (DocumentException e) {
            throw new IllegalArgumentException("Not XML: " + xml, e);
        }
        return switch (element.getName()) {
            case "presence" -> new Presence(element);
            case "message" -> new Message(element);
            case "iq" -> new IQ(element);
            default -> throw new IllegalArgumentException("Not a stanza: " + xml);
        };
    }

    static Presence presence(String xml) {
        return (Presence) parse(xml);
    }

    static Message message(String xml) {
        return (Message) parse(xml);
    }

    static IQ iq(String xml) {
        return (IQ) parse(xml);
    }

    /**
     * The 'fmuc' elements of a stanza.
     */
    static List<Element> fmucs(Packet stanza) {
        return stanza.getElement().elements(FMUC);
    }

    /**
     * The 'fmuc' element of a stanza, or null when it has none.
     */
    static Element fmuc(Packet stanza) {
        return stanza.getElement().element(FMUC);
    }

    /**
     * An attribute of the 'fmuc' element of a stanza, or null when the stanza has no such element or attribute.
     */
    static String fmucAttribute(Packet stanza, String name) {
        final Element fmuc = fmuc(stanza);
        return fmuc == null ? null : fmuc.attributeValue(name);
    }

    static boolean hasFmucChild(Packet stanza, String name) {
        final Element fmuc = fmuc(stanza);
        return fmuc != null && fmuc.element(name) != null;
    }

    static boolean isEndNotice(Packet stanza) {
        return stanza instanceof Presence && (hasFmucChild(stanza, "left") || hasFmucChild(stanza, "stop"));
    }

    static boolean isRefusal(Packet stanza) {
        return stanza instanceof Presence && hasFmucChild(stanza, "reject");
    }

    static boolean isJoinRequest(Packet stanza) {
        return stanza instanceof Presence presence && presence.getType() == null && presence.getChildElement("x", MUC_NS) != null;
    }

    static boolean isProbe(Packet stanza) {
        return stanza instanceof IQ iq && iq.getType() == IQ.Type.get && iq.getChildElement() != null
            && PING_NS.equals(iq.getChildElement().getNamespaceURI());
    }

    /**
     * The 'item' element of the 'muc#user' extension of a presence, or null when it has none.
     */
    static Element item(Presence presence) {
        final Element x = presence.getChildElement("x", MUC_USER_NS);
        return x == null ? null : x.element("item");
    }

    /**
     * The status codes of the 'muc#user' extension of a presence.
     */
    static List<String> statusCodes(Presence presence) {
        final Element x = presence.getChildElement("x", MUC_USER_NS);
        return x == null ? List.of() : x.elements("status").stream().map(status -> status.attributeValue("code")).collect(Collectors.toList());
    }

    /**
     * The stanzas as XML, one on each line, for failure messages.
     */
    static String describe(List<? extends Packet> stanzas) {
        return stanzas.stream().map(Packet::toXML).collect(Collectors.joining("\n", "[\n", "\n]"));
    }
}
