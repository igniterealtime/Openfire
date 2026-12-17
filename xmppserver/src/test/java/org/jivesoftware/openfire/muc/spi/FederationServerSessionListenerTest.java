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

import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.Connection;
import org.jivesoftware.openfire.ConnectionCloseListener;
import org.jivesoftware.openfire.RoutingTable;
import org.jivesoftware.openfire.SessionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.event.ServerSessionEventDispatcher;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.session.DomainPair;
import org.jivesoftware.openfire.session.LocalIncomingServerSession;
import org.jivesoftware.openfire.net.SASLAuthentication;
import org.jivesoftware.openfire.server.RemoteServerManager;
import org.jivesoftware.openfire.session.LocalOutgoingServerSession;
import org.jivesoftware.openfire.spi.BasicStreamIDFactory;
import org.jivesoftware.openfire.spi.ConnectionConfiguration;
import org.jivesoftware.openfire.streammanagement.RequestingStreamManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;

import java.security.cert.Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.Lock;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Verifies that a server-to-server session that closes reaches the FMUC handlers of the rooms in memory that may be
 * federated with a room on one of the domains that the session served (R58), and that nothing happens with FMUC off.
 *
 * @author Matthew Vivian
 */
public class FederationServerSessionListenerTest
{
    private FMUCTestHarness h;
    private MUCRoom room;
    private Lock lock;
    private final List<MUCRoom> synced = new ArrayList<>();
    private final List<String> looked = new ArrayList<>();
    private Collection<JID> roomsWithDeadlines;

    /**
     * The domains on which each room with a deadline has a peer, in lower case, as the ticker of the service keeps them.
     */
    private Function<JID, Set<String>> peerDomainsOf;
    private Executor executor;
    private FederationServerSessionListener listener;

    @BeforeAll
    public static void startServer() throws Exception {
        FMUCTestHarness.startServer();
    }

    @AfterAll
    public static void stopServer() {
        FMUCTestHarness.stopServer();
    }

    @BeforeEach
    public void setUp() {
        FMUCTestHarness.setFmucEnabledForServer(true);
        h = new FMUCTestHarness();
        room = mock(MUCRoom.class);
        lock = mock(Lock.class);
        roomsWithDeadlines = Set.of(ROOM);
        peerDomainsOf = address -> Set.of(NORTH.getDomain(), WEST.getDomain());
        executor = Runnable::run;
        listener = newListener(name -> ROOM.getNode().equals(name) ? room : null);
    }

    @AfterEach
    public void switchFmucBackOn() {
        FMUCTestHarness.setFmucEnabledForServer(true);
    }

    @AfterEach
    public void stopListening() {
        listener.stop();
    }

    private FederationServerSessionListener newListener(Function<String, MUCRoom> roomInMemory) {
        return new FederationServerSessionListener(ROOM.getDomain(), this::roomsWithPeerOn, name -> lock, name -> {
            looked.add(name);
            return roomInMemory.apply(name);
        }, r -> h.handler, synced::add, task -> executor.execute(task), h.clock);
    }

    /**
     * Returns the rooms with a deadline that have a peer on one of the given domains, as the ticker of the service does.
     */
    private Collection<JID> roomsWithPeerOn(Collection<String> domains) {
        final Set<String> wanted = domains.stream().map(domain -> domain.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        return roomsWithDeadlines.stream().filter(address -> !Collections.disjoint(peerDomainsOf.apply(address), wanted)).collect(Collectors.toList());
    }

    private void settle(JID node) {
        h.elapse(h.settings.get().confirmDelay().plusSeconds(2));
        for (final IQ probe : h.probesTo(node)) {
            h.answerProbe(probe);
        }
        h.forget();
    }

    private static LocalIncomingServerSession incomingValidatedFor(String... domains) {
        final LocalIncomingServerSession session = mock(LocalIncomingServerSession.class);
        doReturn(List.of(domains)).when(session).getValidatedDomains();
        return session;
    }

    private static LocalOutgoingServerSession outgoingTo(String... remoteDomains) {
        final LocalOutgoingServerSession session = mock(LocalOutgoingServerSession.class);
        final List<DomainPair> pairs = new ArrayList<>();
        for (final String remote : remoteDomains) {
            pairs.add(new DomainPair(ROOM.getDomain(), remote));
        }
        doReturn(pairs).when(session).getOutgoingDomainPairs();
        return session;
    }

    @Test
    @Tag("fmuc-R58")
    public void testClosedIncomingSessionValidatedForThePeersDomainProbesThePeer() {
        // Arrange: the peer's conference service is one of several domains that the incoming session was validated for.
        h.federateWithNorth();
        settle(NORTH);

        // Act
        listener.sessionDestroyed(incomingValidatedFor("north.example", NORTH.getDomain()));

        // Assert
        assertAll(
            () -> assertEquals(1, h.probesTo(NORTH).size(), "an incoming session validated for the peer room's domain reaches the room's handler, which probes the peer: " + describe(h.sent())),
            () -> assertEquals(List.of(room), synced, "the room is synchronised with the cluster after its handler changed"));
        verify(lock, times(1).description("the room's lock is taken before its handler is called")).lock();
        verify(lock, times(1).description("the room's lock is released afterwards")).unlock();
    }

    @Test
    @Tag("fmuc-R58")
    public void testClosedOutgoingSessionToThePeersDomainProbesThePeer() {
        // Arrange
        h.localJoins("Ada");
        h.acceptJoinFrom(WEST, "Cy");
        settle(WEST);

        // Act
        listener.sessionDestroyed(outgoingTo(WEST.getDomain()));

        // Assert
        assertEquals(1, h.probesTo(WEST).size(), "an outgoing session to the peer room's domain reaches the room's handler, which probes the peer: " + describe(h.sent()));
    }

    @Test
    @Tag("fmuc-R58")
    public void testClosedSessionHandledAfterTheListenerStoppedWhileWaitingForTheRoomLockDoesNothing() {
        // Arrange: the listener stops while the work on a closed session waits for the room's lock.
        h.localJoins("Ada");
        h.acceptJoinFrom(WEST, "Cy");
        settle(WEST);
        doAnswer(invocation -> {
            listener.stop();
            return null;
        }).when(lock).lock();

        // Act
        listener.sessionDestroyed(outgoingTo(WEST.getDomain()));

        // Assert
        assertAll(
            () -> assertEquals(0, h.probesTo(WEST).size(), "work that obtains the room's lock after the listener stopped does not reach the handler: " + describe(h.sent())),
            () -> assertTrue(synced.isEmpty(), "nothing is synchronised after the listener stopped"));
        verify(lock, times(1).description("the room's lock is released")).unlock();
    }

    @Test
    @Tag("fmuc-R58")
    public void testClosedSessionForTheParentDomainOnlyDoesNothing() {
        // Arrange: the session served the peer's server domain, but not the domain of its conference service.
        h.federateWithNorth();
        settle(NORTH);

        // Act
        listener.sessionDestroyed(incomingValidatedFor("north.example"));
        listener.sessionDestroyed(outgoingTo("north.example", "elsewhere.example"));

        // Assert
        assertAll(
            () -> assertTrue(h.sent().isEmpty(), "a session that did not serve the peer room's own domain sends nothing: " + describe(h.sent())),
            () -> assertTrue(synced.isEmpty(), "nothing changed, so the room is not synchronised"));
    }

    @Test
    @Tag("fmuc-R58")
    public void testRoomOfAnotherServiceIsNotLookedAt() {
        // Arrange
        h.federateWithNorth();
        settle(NORTH);
        roomsWithDeadlines = Set.of(new JID(ROOM.getNode(), "other-service.example", null));

        // Act
        listener.sessionDestroyed(incomingValidatedFor(NORTH.getDomain()));

        // Assert
        assertAll(
            () -> assertTrue(looked.isEmpty(), "a room of another service is left to that service's listener: " + looked),
            () -> assertTrue(h.sent().isEmpty(), "nothing is sent: " + describe(h.sent())));
        verify(lock, never().description("no lock is taken for a room of another service")).lock();
    }

    @Test
    @Tag("fmuc-R58")
    public void testClosedSessionForADomainWithoutAPeerRoomIsIgnoredByTheThreadThatReportsIt() {
        // Arrange: the room is federated, and sessions close that served only domains on which it has no peer.
        h.federateWithNorth();
        settle(NORTH);
        final List<Runnable> handedOver = new ArrayList<>();
        executor = handedOver::add;

        // Act
        listener.sessionDestroyed(incomingValidatedFor("unrelated.example", "conference.unrelated.example"));
        listener.sessionDestroyed(outgoingTo("unrelated.example"));
        final FakeConnection connection = new FakeConnection();
        listener.sessionCreated(incomingOn(connection, "unrelated.example"));
        connection.close();

        // Assert
        assertAll(
            () -> assertTrue(handedOver.isEmpty(), "a session that served no domain on which a room has a peer hands nothing to the executor: " + handedOver.size() + " task(s)"),
            () -> assertTrue(looked.isEmpty(), "no room is looked up: " + looked),
            () -> assertTrue(h.sent().isEmpty(), "nothing is sent: " + describe(h.sent())));
        verify(lock, never().description("no lock of a room is taken for a session of a domain that no room is federated with")).lock();
    }

    @Test
    @Tag("fmuc-R58")
    public void testOnlyRoomsWithAPeerOnADomainOfTheClosedSessionAreLocked() {
        // Arrange: two rooms of the service have a deadline; only one has a peer on the domain of the session.
        h.federateWithNorth();
        settle(NORTH);
        final JID other = new JID("elsewhere", ROOM.getDomain(), null);
        roomsWithDeadlines = List.of(ROOM, other);
        peerDomainsOf = address -> address.equals(ROOM) ? Set.of(NORTH.getDomain()) : Set.of(WEST.getDomain());
        final List<String> locked = new ArrayList<>();
        listener = new FederationServerSessionListener(ROOM.getDomain(), this::roomsWithPeerOn, name -> {
            locked.add(name);
            return lock;
        }, name -> ROOM.getNode().equals(name) ? room : null, r -> h.handler, synced::add, Runnable::run, h.clock);

        // Act
        listener.sessionDestroyed(incomingValidatedFor(NORTH.getDomain()));

        // Assert
        assertAll(
            () -> assertEquals(List.of(ROOM.getNode()), locked, "only the lock of the room with a peer on the session's domain is taken"),
            () -> assertEquals(1, h.probesTo(NORTH).size(), "that room probes its peer: " + describe(h.sent())));
    }

    @Test
    @Tag("fmuc-R58")
    public void testRoomThatIsNoLongerInMemoryIsSkipped() {
        // Arrange: the room was unloaded after it registered; it is not looked up anywhere else.
        listener = newListener(name -> null);

        // Act
        listener.sessionDestroyed(incomingValidatedFor(NORTH.getDomain()));

        // Assert
        assertAll(
            () -> assertEquals(List.of(ROOM.getNode()), looked, "the room is looked up in memory only, once"),
            () -> assertTrue(synced.isEmpty(), "nothing is synchronised"));
        verify(lock, times(1).description("the room is looked up while holding its lock")).lock();
        verify(lock, times(1).description("the room's lock is released also when the room is not in memory")).unlock();
    }

    @Test
    @Tag("fmuc-R1")
    public void testNothingHappensWithFmucOff() {
        // Arrange
        h.federateWithNorth();
        settle(NORTH);
        FMUCTestHarness.setFmucEnabledForServer(false);
        @SuppressWarnings("unchecked")
        final Function<Collection<String>, Collection<JID>> rooms = mock(Function.class);
        @SuppressWarnings("unchecked")
        final Function<String, Lock> locks = mock(Function.class);
        listener = new FederationServerSessionListener(ROOM.getDomain(), rooms, locks, name -> room, r -> h.handler, synced::add, Runnable::run, h.clock);
        final LocalIncomingServerSession session = incomingValidatedFor(NORTH.getDomain());

        // Act
        listener.sessionDestroyed(session);
        listener.sessionCreated(session);

        // Assert
        assertTrue(h.sent().isEmpty(), "with FMUC switched off for the server, a closed session sends nothing: " + describe(h.sent()));
        verify(rooms, never().description("with FMUC off no room is looked at")).apply(any());
        verify(locks, never().description("with FMUC off no lock is taken")).apply(anyString());
        verify(session, never().description("with FMUC off the session is not even read")).getValidatedDomains();
    }

    // --- Close listeners registered on the connection of a created session -------------------------------------------

    /**
     * A connection that records the close listeners registered on it, keyed by listener as Openfire's connections key
     * them, and runs them when it is closed. A listener registered once the connection is closed is run at once, as
     * Openfire's connections do.
     */
    private static final class FakeConnection
    {
        final Connection connection = mock(Connection.class);
        final Map<ConnectionCloseListener, Object> listeners = new LinkedHashMap<>();
        final CompletableFuture<Void> closeFuture = new CompletableFuture<>();
        boolean closed;

        FakeConnection() {
            doReturn(closeFuture).when(connection).getCloseFuture();
            doAnswer(invocation -> {
                final ConnectionCloseListener listener = invocation.getArgument(0);
                if (closed) {
                    listener.onConnectionClosing(invocation.getArgument(1)).join();
                } else {
                    listeners.put(listener, invocation.getArgument(1));
                }
                return null;
            }).when(connection).registerCloseListener(any(ConnectionCloseListener.class), any());
        }

        void close() {
            closed = true;
            for (final Map.Entry<ConnectionCloseListener, Object> entry : listeners.entrySet()) {
                entry.getKey().onConnectionClosing(entry.getValue()).join();
            }
            listeners.clear();
            closeFuture.complete(null);
        }
    }

    private static LocalOutgoingServerSession outgoingOn(FakeConnection connection, String... remoteDomains) {
        final LocalOutgoingServerSession session = outgoingTo(remoteDomains);
        doReturn(connection.connection).when(session).getConnection();
        return session;
    }

    private static LocalIncomingServerSession incomingOn(FakeConnection connection, String... domains) {
        final LocalIncomingServerSession session = incomingValidatedFor(domains);
        doReturn(connection.connection).when(session).getConnection();
        return session;
    }

    @Test
    @Tag("fmuc-R58")
    public void testCreatedOutgoingSessionWhoseConnectionClosesProbesThePeer() {
        // Arrange
        h.federateWithNorth();
        settle(NORTH);
        final FakeConnection connection = new FakeConnection();
        listener.sessionCreated(outgoingOn(connection, NORTH.getDomain()));
        assertTrue(h.sent().isEmpty(), "scenario: a created session alone sends nothing: " + describe(h.sent()));

        // Act
        connection.close();

        // Assert
        assertAll(
            () -> assertEquals(1, h.probesTo(NORTH).size(), "when the connection of an outgoing session to the peer room's domain closes, the room's handler probes the peer: " + describe(h.sent())),
            () -> assertEquals(List.of(room), synced, "the room is synchronised with the cluster after its handler changed"));
    }

    @Test
    @Tag("fmuc-R58")
    public void testCreatedIncomingDialbackSessionWhoseConnectionClosesProbesThePeer() {
        // Arrange
        h.localJoins("Ada");
        h.acceptJoinFrom(WEST, "Cy");
        settle(WEST);
        final FakeConnection connection = new FakeConnection();
        final LocalIncomingServerSession session = incomingOn(connection, WEST.getDomain());
        listener.sessionCreated(session);
        listener.sessionCreated(session);

        // Act
        connection.close();

        // Assert
        assertEquals(1, h.probesTo(WEST).size(), "when the connection of an incoming session validated for the peer room's domain closes, the room's handler probes the peer, once: " + describe(h.sent()));
        verify(connection.connection, times(1).description("a second announcement of the same session registers no second close listener")).registerCloseListener(any(ConnectionCloseListener.class), any());
    }

    @Test
    @Tag("fmuc-R58")
    public void testSecondAnnouncementOfTheSameOutgoingSessionRegistersNoSecondListener() {
        // Arrange: the outgoing session is announced again when it is reused for a domain pair it already serves.
        h.federateWithNorth();
        settle(NORTH);
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());

        // Act
        listener.sessionCreated(session);
        listener.sessionCreated(session);
        connection.close();

        // Assert
        verify(connection.connection, times(1).description("the close listener is registered on a connection once")).registerCloseListener(any(ConnectionCloseListener.class), any());
        assertEquals(1, h.probesTo(NORTH).size(), "the closed connection is acted on once: " + describe(h.sent()));
    }

    @Test
    @Tag("fmuc-R58")
    public void testSessionCreatedWhileFmucIsOffIsSeenOnceFmucIsOn() {
        // Arrange
        h.federateWithNorth();
        settle(NORTH);
        final FakeConnection connection = new FakeConnection();
        FMUCTestHarness.setFmucEnabledForServer(false);
        listener.sessionCreated(outgoingOn(connection, NORTH.getDomain()));
        FMUCTestHarness.setFmucEnabledForServer(true);

        // Act
        connection.close();

        // Assert
        assertEquals(1, h.probesTo(NORTH).size(), "a session created before FMUC was switched on is acted on when its connection closes with FMUC on: " + describe(h.sent()));
    }

    @Test
    @Tag("fmuc-R1")
    public void testConnectionThatClosesWithFmucOffDoesNothing() {
        // Arrange
        h.federateWithNorth();
        settle(NORTH);
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        listener.sessionCreated(session);
        FMUCTestHarness.setFmucEnabledForServer(false);

        // Act
        connection.close();

        // Assert
        assertAll(
            () -> assertTrue(h.sent().isEmpty(), "with FMUC switched off when the connection closes, nothing is sent: " + describe(h.sent())),
            () -> assertTrue(looked.isEmpty(), "no room is looked at: " + looked));
        verify(session, never().description("with FMUC off the closed session is not read")).getOutgoingDomainPairs();
        verify(lock, never().description("with FMUC off no lock is taken")).lock();
    }

    @Test
    @Tag("fmuc-R58")
    public void testRoomWorkOfAClosedConnectionIsHandedToAnotherThread() {
        // Arrange
        h.federateWithNorth();
        settle(NORTH);
        final List<Runnable> handedOff = new ArrayList<>();
        executor = handedOff::add;
        final FakeConnection connection = new FakeConnection();
        listener.sessionCreated(outgoingOn(connection, NORTH.getDomain()));

        // Act
        connection.close();
        final boolean lockedOnTheClosingThread = !mockingDetails(lock).getInvocations().isEmpty();
        final int probesOnTheClosingThread = h.probesTo(NORTH).size();
        handedOff.forEach(Runnable::run);

        // Assert
        assertAll(
            () -> assertFalse(lockedOnTheClosingThread, "no room lock is taken on the thread that closes the connection"),
            () -> assertEquals(0, probesOnTheClosingThread, "the room is not acted on by the thread that closes the connection"),
            () -> assertEquals(1, handedOff.size(), "the room work is handed to another thread"),
            () -> assertEquals(1, h.probesTo(NORTH).size(), "the handed-off work probes the peer: " + describe(h.sent())));
    }

    @Test
    @Tag("fmuc-R58")
    public void testSessionWhoseConnectionIsAlreadyClosedHandsItsRoomWorkToAnotherThread() {
        // Arrange
        h.federateWithNorth();
        settle(NORTH);
        final List<Runnable> handedOff = new ArrayList<>();
        executor = handedOff::add;
        final FakeConnection connection = new FakeConnection();
        connection.closed = true;

        // Act
        listener.sessionCreated(outgoingOn(connection, NORTH.getDomain()));
        final int probesOnTheAnnouncingThread = h.probesTo(NORTH).size();
        handedOff.forEach(Runnable::run);

        // Assert
        assertAll(
            () -> assertEquals(0, probesOnTheAnnouncingThread, "the thread that announces the session does no room work, even when the connection is already closed"),
            () -> assertEquals(1, h.probesTo(NORTH).size(), "the handed-off work probes the peer: " + describe(h.sent())));
    }

    // --- Sessions as Openfire announces them, and the state of the outgoing session (R90) -----------------------------

    /**
     * An outgoing session to the peer's server is detached when its connection closes, and Openfire then tries to
     * resume it. When it cannot, it ends the session and reports it as destroyed, once. The room's probe was sent
     * into the detached session and was held there; the end is treated as a close, so the room probes at once.
     */
    @Test
    @Tag("fmuc-R90")
    public void testSessionDestroyedAfterAFailedResumptionIsTreatedAsAClose() {
        // Arrange: the session is announced as Openfire announces it, and the room reads its state from the listener. A
        // resumption hold longer than the test is set, so that the probe is held while the session can be resumed.
        h.settings.set(h.settings.get().withResumptionHold(Duration.ofMinutes(10)));
        h.federateWithNorth();
        settle(NORTH);
        listener.start();
        h.outgoingSessionSource = listener::outgoingSessionTo;
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_created);

        // The connection breaks: Openfire detaches the session, which it can resume for two minutes.
        doReturn(null).when(session).getConnection();
        doReturn(true).when(session).isDetached();
        doReturn(Duration.ofMinutes(2)).when(session).getTimeLeftWhileDetached();
        connection.close();
        final IQ held = h.probesTo(NORTH).get(0);
        h.elapse(h.settings.get().probeTimeout().multipliedBy(2));
        final FMUCFederation.Phase whileDetached = h.handler.getOutboundFederation().getPhase();

        // Act: the resumption fails, and Openfire ends the session.
        doReturn(false).when(session).isDetached();
        ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_destroyed);

        // Assert
        final List<IQ> probes = h.probesTo(NORTH);
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, whileDetached, "the probe held by the detached session must not be given up while the session can be resumed"),
            () -> assertEquals(2, probes.size(), "the end of the session must make the room probe at once: " + describe(probes)),
            () -> assertNotEquals(held.getID(), probes.get(probes.size() - 1).getID(), "the new probe replaces the one that was held"),
            () -> assertEquals(FMUCLinkCloseSource.SessionState.NONE, listener.outgoingSessionTo(NORTH.getDomain()), "a destroyed session is no longer reported"));
    }

    @Test
    @Tag("fmuc-R55")
    public void testOutgoingSessionThatEndsWithAStanzaUnconfirmedInterruptsTheFederation() {
        // Arrange: the room sent a message that the peer has not confirmed.
        final MUCOccupant ada = h.federateWithNorth();
        settle(NORTH);
        h.localSays(ada, "m1", "Hello");
        h.forget();

        // Act: the outgoing session that carried it ends.
        listener.sessionDestroyed(outgoingTo(NORTH.getDomain()));

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.WAITING, h.handler.getOutboundFederation().getPhase(), "what went over a session that ended may be lost with it: the federation is interrupted, so that a join repairs it"),
            () -> assertEquals(List.of(), h.probesTo(NORTH), "no probe is sent in its place, whose answer over a new connection would confirm what was lost: " + describe(h.sent())),
            () -> assertEquals(List.of(room), synced, "the room is synchronised with the cluster after its handler changed"));
    }

    @Test
    @Tag("fmuc-R58")
    @Tag("fmuc-R90")
    public void testOutgoingConnectionThatClosesWithAStanzaUnconfirmedDoesNotInterruptTheFederation() {
        // Arrange: the room sent a message that the peer has not confirmed, over an announced session.
        final MUCOccupant ada = h.federateWithNorth();
        settle(NORTH);
        final FakeConnection connection = new FakeConnection();
        listener.sessionCreated(outgoingOn(connection, NORTH.getDomain()));
        h.localSays(ada, "m1", "Hello");
        h.forget();

        // Act: the connection closes, and the session has not ended: it may be resumed, and then delivers what it holds.
        connection.close();

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "a connection that closes does not end the session: the federation stands"),
            () -> assertEquals(1, h.probesTo(NORTH).size(), "the room probes the peer at once: " + describe(h.sent())));
    }

    @Test
    @Tag("fmuc-R55")
    public void testOutgoingSessionOfAnotherLocalDomainThatEndsDoesNotInterruptTheFederation() {
        // Arrange: the room sent a message that the peer has not confirmed. Another session to the same domain carries
        // what another domain of this server sends.
        final MUCOccupant ada = h.federateWithNorth();
        settle(NORTH);
        h.localSays(ada, "m1", "Hello");
        h.forget();
        final LocalOutgoingServerSession other = mock(LocalOutgoingServerSession.class);
        doReturn(List.of(new DomainPair("elsewhere." + ROOM.getDomain(), NORTH.getDomain()))).when(other).getOutgoingDomainPairs();

        // Act
        listener.sessionDestroyed(other);

        // Assert
        assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "a session that did not carry what the rooms of this service send loses nothing of theirs when it ends");
    }

    /**
     * An incoming session on which the peer's server authenticated its domain with dialback, inside a stream that uses
     * XMPP 1.0 stream features, is announced by Openfire as created, so its close is seen.
     */
    @Test
    @Tag("fmuc-R58")
    public void testIncomingDialbackSessionInAnXmpp10StreamIsSeenAsCreated() {
        // Arrange
        h.localJoins("Ada");
        h.acceptJoinFrom(WEST, "Cy");
        settle(WEST);
        listener.start();
        final XMPPServer server = XMPPServer.getInstance();
        final RoutingTable routingTable = Fixtures.mockRoutingTable();
        doReturn(routingTable).when(server).getRoutingTable();
        final SessionManager sessionManager = server.getSessionManager();
        doReturn(List.of()).when(sessionManager).getIncomingServerSessions(WEST.getDomain());
        final FakeConnection connection = new FakeConnection();
        final ConnectionConfiguration configuration = mock(ConnectionConfiguration.class);
        doReturn(Connection.TLSPolicy.optional).when(configuration).getTlsPolicy();
        doReturn(configuration).when(connection.connection).getConfiguration();
        doReturn(new Certificate[0]).when(connection.connection).getPeerCertificates();
        final LocalIncomingServerSession session = new LocalIncomingServerSession(Fixtures.XMPP_DOMAIN, connection.connection, new BasicStreamIDFactory().createStreamID(), WEST.getDomain());
        final Element dialbackRequest = DocumentHelper.createElement("result");
        dialbackRequest.addAttribute("from", WEST.getDomain());
        dialbackRequest.addAttribute("to", Fixtures.XMPP_DOMAIN);
        dialbackRequest.setText("key");
        try (final MockedStatic<RemoteServerManager> remoteServers = mockStatic(RemoteServerManager.class);
             final MockedStatic<SASLAuthentication> sasl = mockStatic(SASLAuthentication.class)) {
            remoteServers.when(() -> RemoteServerManager.canAccess(anyString())).thenReturn(true);
            sasl.when(() -> SASLAuthentication.verifyCertificates(any(), anyString(), anyBoolean())).thenReturn(true);
            assertTrue(session.validateSubsequentDomain(dialbackRequest), "scenario: the peer's domain must be validated with dialback");
        }

        // Act
        connection.close();

        // Assert
        assertEquals(1, h.probesTo(WEST).size(), "the close of an incoming dialback session that Openfire announced must make the room probe the peer: " + describe(h.sent()));
    }

    /**
     * The listener reports the state of the outgoing session that carries the service's stanzas to a peer server's
     * domain: attached, detached while it can still be resumed, detached once it can no longer be resumed, or none.
     */
    @Test
    @Tag("fmuc-R90")
    public void testOutgoingSessionStateIsReported() {
        // Arrange
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        listener.sessionCreated(session);
        final FMUCLinkCloseSource.SessionState attached = listener.outgoingSessionTo(NORTH.getDomain());

        // Act
        doReturn(null).when(session).getConnection();
        doReturn(true).when(session).isDetached();
        doReturn(Duration.ofSeconds(30)).when(session).getTimeLeftWhileDetached();
        final FMUCLinkCloseSource.SessionState resumable = listener.outgoingSessionTo(NORTH.getDomain());
        doReturn(Duration.ZERO).when(session).getTimeLeftWhileDetached();
        final FMUCLinkCloseSource.SessionState expired = listener.outgoingSessionTo(NORTH.getDomain());
        final FMUCLinkCloseSource.SessionState otherDomain = listener.outgoingSessionTo(WEST.getDomain());
        listener.sessionDestroyed(session);
        final FMUCLinkCloseSource.SessionState destroyed = listener.outgoingSessionTo(NORTH.getDomain());

        // Assert
        assertAll(
            () -> assertEquals(FMUCLinkCloseSource.SessionState.ATTACHED, attached, "a session with its connection is attached"),
            () -> assertEquals(FMUCLinkCloseSource.SessionState.RESUMABLE, resumable, "a detached session with time left can be resumed"),
            () -> assertEquals(FMUCLinkCloseSource.SessionState.DETACHED, expired, "a detached session with no time left can no longer be resumed"),
            () -> assertEquals(FMUCLinkCloseSource.SessionState.NONE, otherDomain, "a session to another domain is not reported for this one"),
            () -> assertEquals(FMUCLinkCloseSource.SessionState.NONE, destroyed, "a destroyed session is no longer reported"));
    }

    // --- Closing an outgoing session that a probe found stalled (R91) -----------------------------------------------

    /**
     * Closes a session as Openfire does when it is asked to: its connection closes, which tells the close listeners.
     */
    private static void closesItsConnectionWhenClosed(LocalOutgoingServerSession session, FakeConnection connection) {
        doAnswer(invocation -> {
            connection.close();
            return null;
        }).when(session).close();
    }

    @Test
    @Tag("fmuc-R91")
    public void testStalledOutgoingSessionToThePeersDomainIsClosed() {
        // Arrange
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        final FakeConnection otherConnection = new FakeConnection();
        final LocalOutgoingServerSession other = outgoingOn(otherConnection, WEST.getDomain());
        listener.sessionCreated(session);
        listener.sessionCreated(other);
        final LocalIncomingServerSession incoming = incomingValidatedFor(NORTH.getDomain());
        listener.sessionCreated(incoming);
        final Instant probeSentAt = h.now();
        h.elapse(Duration.ofSeconds(30));

        // Act
        final boolean closed = listener.closeStalledOutgoingSession(NORTH.getDomain(), probeSentAt, h.now());

        // Assert
        assertTrue(closed, "a stalled session to the peer's domain is closed");
        verify(session, times(1).description("the outgoing session to the peer's domain is closed, so that the next stanza opens a new connection")).close();
        verify(other, never().description("an outgoing session to another domain is left alone")).close();
        verify(incoming, never().description("the incoming session from the peer's server is left alone: the peer closes its own outgoing session when its probe goes unanswered")).close();
    }

    @Test
    @Tag("fmuc-R91")
    @Tag("fmuc-R90")
    public void testDetachedOutgoingSessionIsNotClosed() {
        // Arrange: Stream Management detached the session, and Openfire may still resume it.
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        listener.sessionCreated(session);
        doReturn(null).when(session).getConnection();
        doReturn(true).when(session).isDetached();
        doReturn(Duration.ofMinutes(1)).when(session).getTimeLeftWhileDetached();
        final Instant probeSentAt = h.now();
        h.elapse(Duration.ofSeconds(30));

        // Act
        final boolean closed = listener.closeStalledOutgoingSession(NORTH.getDomain(), probeSentAt, h.now());

        // Assert
        assertFalse(closed, "a detached session has no connection to stall: nothing is closed");
        verify(session, never().description("a session that Openfire may resume keeps what it holds for the resumption, which a close would discard")).close();
    }

    @Test
    @Tag("fmuc-R91")
    @Tag("fmuc-R66")
    public void testStalledSessionWithStreamManagementIsAbandonedBeforeItIsClosed() {
        // Arrange: Stream Management is enabled on the stalled session, and its stream could be resumed.
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        final RequestingStreamManager streamManager = mock(RequestingStreamManager.class);
        doReturn(streamManager).when(session).getStreamManager();
        final List<String> calls = new ArrayList<>();
        doAnswer(invocation -> calls.add("abandon")).when(streamManager).abandon();
        doAnswer(invocation -> calls.add("close")).when(session).close();
        listener.sessionCreated(session);
        final Instant probeSentAt = h.now();
        h.elapse(Duration.ofSeconds(30));

        // Act
        final boolean closed = listener.closeStalledOutgoingSession(NORTH.getDomain(), probeSentAt, h.now());

        // Assert: what was written to the stalled connection may still arrive, so it is not sent again over a new one,
        // where the peer would receive it twice; and the stream that the close ends is not resumed.
        assertTrue(closed, "scenario: the stalled session is closed");
        assertEquals(List.of("abandon", "close"), calls, "the stream of the stalled session is abandoned, so that it is not resumed "
            + "and what it did not get acknowledged is not sent again, and only then is the session closed");
    }

    /**
     * Returns a listener that records the sessions that it ends because they were detached, in the given list.
     */
    private FederationServerSessionListener listenerThatEndsDetachedSessionsInto(List<LocalOutgoingServerSession> ended) {
        return new FederationServerSessionListener(ROOM.getDomain(), this::roomsWithPeerOn, name -> lock, name -> ROOM.getNode().equals(name) ? room : null,
            r -> h.handler, synced::add, task -> executor.execute(task), h.clock, ended::add, List::of);
    }

    private static LocalOutgoingServerSession outgoingWithStreamManagementOn(FakeConnection connection, String... remoteDomains) {
        final LocalOutgoingServerSession session = outgoingOn(connection, remoteDomains);
        doReturn(mock(RequestingStreamManager.class)).when(session).getStreamManager();
        return session;
    }

    private static void detach(LocalOutgoingServerSession session) {
        doReturn(null).when(session).getConnection();
        doReturn(true).when(session).isDetached();
        doReturn(Duration.ofMinutes(1)).when(session).getTimeLeftWhileDetached();
    }

    @Test
    @Tag("fmuc-R91")
    @Tag("fmuc-R66")
    public void testStalledSessionThatWasResumedOverAnotherConnectionBeforeItCouldBeClosedIsNotClosed() {
        // Arrange: the session has a stalled connection when the room asks for the close. The close runs later, and in
        // between that connection breaks and the session is resumed over a new one.
        final List<Runnable> later = new ArrayList<>();
        executor = later::add;
        final FakeConnection stalledConnection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingWithStreamManagementOn(stalledConnection, NORTH.getDomain());
        listener.sessionCreated(session);
        final Instant probeSentAt = h.now();
        h.elapse(Duration.ofSeconds(30));
        assertTrue(listener.closeStalledOutgoingSession(NORTH.getDomain(), probeSentAt, h.now()), "scenario: the session, whose connection stalled, is to be closed");
        final FakeConnection newConnection = new FakeConnection();
        doReturn(newConnection.connection).when(session).getConnection();

        // Act
        later.forEach(Runnable::run);
        later.clear();
        final Instant laterProbe = h.now().plusSeconds(1);
        h.elapse(Duration.ofSeconds(31));
        final boolean closedLater = listener.closeStalledOutgoingSession(NORTH.getDomain(), laterProbe, h.now());

        // Assert
        verify(session.getStreamManager(), never().description("the stream of a session that now has a working connection is not abandoned")).abandon();
        verify(session, never().description("the connection that stalled is gone: the one that replaced it is not closed for it")).close();
        assertTrue(closedLater, "a later probe that goes unanswered over the new connection can still have the session closed");
    }

    @Test
    @Tag("fmuc-R91")
    @Tag("fmuc-R66")
    public void testStalledSessionThatWasDetachedBeforeItCouldBeClosedIsEnded() {
        // Arrange: the session has a connection when the room asks for the close. The close runs later, and the
        // connection breaks in between: Stream Management detaches the session, which then has no connection to close.
        final List<LocalOutgoingServerSession> ended = new ArrayList<>();
        listener = listenerThatEndsDetachedSessionsInto(ended);
        final List<Runnable> later = new ArrayList<>();
        executor = later::add;
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingWithStreamManagementOn(connection, NORTH.getDomain());
        listener.sessionCreated(session);
        final Instant probeSentAt = h.now();
        h.elapse(Duration.ofSeconds(30));
        assertTrue(listener.closeStalledOutgoingSession(NORTH.getDomain(), probeSentAt, h.now()), "scenario: the session, which has a connection, is to be closed");
        detach(session);

        // Act
        later.forEach(Runnable::run);

        // Assert
        verify(session.getStreamManager(), times(1).description("the stream is abandoned, so that it is not resumed")).abandon();
        assertEquals(List.of(session), ended, "a session that was detached before it could be closed is ended, rather than left to hold what is sent to the peer's server until its detach timeout passes");
    }

    @Test
    @Tag("fmuc-R91")
    @Tag("fmuc-R66")
    public void testStalledSessionThatAClosingConnectionDetachesAfterTheCloseIsEnded() {
        // Arrange: the connection is closing already when the session is closed, and its close listener, which found
        // the stream resumable before it was abandoned, detaches the session only afterwards.
        final List<LocalOutgoingServerSession> ended = new ArrayList<>();
        listener = listenerThatEndsDetachedSessionsInto(ended);
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingWithStreamManagementOn(connection, NORTH.getDomain());
        listener.sessionCreated(session);
        final Instant probeSentAt = h.now();
        h.elapse(Duration.ofSeconds(30));
        listener.closeStalledOutgoingSession(NORTH.getDomain(), probeSentAt, h.now());
        final List<LocalOutgoingServerSession> endedBeforeTheConnectionClosed = new ArrayList<>(ended);

        // Act
        detach(session);
        connection.close();

        // Assert
        assertAll(
            () -> assertEquals(List.of(), endedBeforeTheConnectionClosed, "scenario: the session is not detached when it is closed"),
            () -> assertEquals(List.of(session), ended, "a session that the close listener of its connection detached after it was closed is ended once that connection has closed"));
    }

    @Test
    @Tag("fmuc-R91")
    public void testStalledSessionThatClosesIsNotEndedAsADetachedOne() {
        // Arrange
        final List<LocalOutgoingServerSession> ended = new ArrayList<>();
        listener = listenerThatEndsDetachedSessionsInto(ended);
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingWithStreamManagementOn(connection, NORTH.getDomain());
        closesItsConnectionWhenClosed(session, connection);
        listener.sessionCreated(session);
        final Instant probeSentAt = h.now();
        h.elapse(Duration.ofSeconds(30));

        // Act
        listener.closeStalledOutgoingSession(NORTH.getDomain(), probeSentAt, h.now());

        // Assert
        verify(session, times(1).description("the session is closed")).close();
        assertEquals(List.of(), ended, "a session that closed, rather than being detached, ends by that close and is not ended a second time");
    }

    @Test
    @Tag("fmuc-R91")
    public void testStalledSessionIsNotClosedOnceTheServiceShutDown() {
        // Arrange: the close was handed to the executor, and the service shuts down before the executor runs it. An
        // executor that is shutting down may run the task on the thread that handed it over, which holds a room's lock.
        final List<LocalOutgoingServerSession> ended = new ArrayList<>();
        listener = listenerThatEndsDetachedSessionsInto(ended);
        final List<Runnable> later = new ArrayList<>();
        executor = later::add;
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingWithStreamManagementOn(connection, NORTH.getDomain());
        listener.sessionCreated(session);
        final Instant probeSentAt = h.now();
        h.elapse(Duration.ofSeconds(30));
        assertTrue(listener.closeStalledOutgoingSession(NORTH.getDomain(), probeSentAt, h.now()), "scenario: the session is to be closed");
        assertEquals(1, later.size(), "scenario: the close is handed to the executor");
        listener.stop();

        // Act
        later.forEach(Runnable::run);

        // Assert
        verify(session, never().description("no session is closed once the service shut down")).close();
        verify(session.getStreamManager(), never().description("its stream is left as it is")).abandon();
        assertEquals(List.of(), ended, "no session is ended");
    }

    @Test
    @Tag("fmuc-R91")
    public void testSessionIsClosedOnceForTheProbesOfSeveralRooms() {
        // Arrange: the probes of three rooms went over the same session, and went unanswered one after the other.
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        listener.sessionCreated(session);
        final Instant firstProbe = h.now();
        h.elapse(Duration.ofSeconds(1));
        final Instant secondProbe = h.now();
        h.elapse(Duration.ofSeconds(1));
        final Instant thirdProbe = h.now();
        h.elapse(Duration.ofSeconds(30));

        // Act
        final boolean first = listener.closeStalledOutgoingSession(NORTH.getDomain(), firstProbe, h.now());
        h.elapse(Duration.ofSeconds(1));
        final boolean second = listener.closeStalledOutgoingSession(NORTH.getDomain(), secondProbe, h.now());
        h.elapse(Duration.ofSeconds(1));
        final boolean third = listener.closeStalledOutgoingSession(NORTH.getDomain(), thirdProbe, h.now());

        // Assert
        assertAll(
            () -> assertTrue(first, "the first unanswered probe closes the session"),
            () -> assertFalse(second, "a probe sent before that close went over the session already closed: nothing more is closed"),
            () -> assertFalse(third, "a probe sent before that close went over the session already closed: nothing more is closed"));
        verify(session, times(1).description("the session is closed once, however many rooms' probes went over it")).close();
    }

    @Test
    @Tag("fmuc-R91")
    public void testNewSessionIsClosedWhenAProbeSentOverItGoesUnanswered() {
        // Arrange: the session was closed for a stall, and a new one opened, over which a later probe went unanswered.
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        listener.sessionCreated(session);
        final Instant firstProbe = h.now();
        h.elapse(Duration.ofSeconds(30));
        assertTrue(listener.closeStalledOutgoingSession(NORTH.getDomain(), firstProbe, h.now()), "scenario: the first session is closed");
        listener.sessionDestroyed(session);
        h.elapse(Duration.ofSeconds(5));
        final FakeConnection newConnection = new FakeConnection();
        final LocalOutgoingServerSession newSession = outgoingOn(newConnection, NORTH.getDomain());
        listener.sessionCreated(newSession);
        final Instant laterProbe = h.now();
        h.elapse(Duration.ofSeconds(30));

        // Act
        final boolean closed = listener.closeStalledOutgoingSession(NORTH.getDomain(), laterProbe, h.now());

        // Assert
        assertTrue(closed, "a probe sent after the last close went over the new session, which is closed in its turn");
        verify(newSession, times(1).description("the new session is closed")).close();
    }

    @Test
    @Tag("fmuc-R91")
    public void testProbeOfAnotherRoomOverTheClosedSessionIsSentAgainAtOnce() {
        // Arrange: the room under test is federated with NORTH and its probe awaits its answer; the probe of another
        // room with NORTH went unanswered, sent earlier over the same session.
        h.federateWithNorth();
        settle(NORTH);
        listener.start();
        h.outgoingSessionSource = listener::outgoingSessionTo;
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        closesItsConnectionWhenClosed(session, connection);
        ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_created);
        final Instant otherRoomsProbe = h.now();
        h.elapse(h.settings.get().probeInterval().plusSeconds(1));
        final List<IQ> pending = h.probesTo(NORTH);
        assertEquals(1, pending.size(), "scenario: the idle probe of the room under test awaits its answer: " + describe(pending));
        h.elapse(Duration.ofSeconds(5));

        // Act
        listener.closeStalledOutgoingSession(NORTH.getDomain(), otherRoomsProbe, h.now());

        // Assert
        final List<IQ> probes = h.probesTo(NORTH);
        assertAll(
            () -> assertEquals(2, probes.size(), "the probe that went over the closed session is lost with it, and is sent again at once: " + describe(probes)),
            () -> assertNotEquals(pending.get(0).getID(), probes.get(1).getID(), "the new probe replaces the one that was lost"),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "the room stays Federated"));
    }

    /**
     * Runs what was handed to an executor that only collects it, including what that work hands over in its turn.
     */
    private static void runAll(List<Runnable> later) {
        while (!later.isEmpty()) {
            later.remove(0).run();
        }
    }

    /**
     * Federates the room under test with NORTH over an announced outgoing session, with nothing unconfirmed, and has
     * the executor only collect what is handed to it.
     *
     * @return the room's occupant.
     */
    private MUCOccupant federateOverASession(List<Runnable> later, LocalOutgoingServerSession session) {
        final MUCOccupant ada = h.federateWithNorth();
        settle(NORTH);
        listener.start();
        h.outgoingSessionSource = listener::outgoingSessionTo;
        ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_created);
        executor = later::add;
        return ada;
    }

    @Test
    @Tag("fmuc-R91")
    @Tag("fmuc-R55")
    public void testMessageWrittenToAStalledSessionBeforeItsCloseCompletesInterruptsTheFederation() {
        // Arrange: another room's probe went unanswered, and the close of the session is handed to the executor. Before
        // the executor closes it, the room under test, which had nothing unconfirmed, relays a message: the message is
        // written to the stalled connection.
        final List<Runnable> later = new ArrayList<>();
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        closesItsConnectionWhenClosed(session, connection);
        final MUCOccupant ada = federateOverASession(later, session);
        final Instant otherRoomsProbe = h.now();
        h.clock.advance(Duration.ofSeconds(5));
        assertTrue(listener.closeStalledOutgoingSession(NORTH.getDomain(), otherRoomsProbe, h.now()), "scenario: the stalled session is to be closed");
        h.clock.advance(Duration.ofMillis(2));
        h.localSays(ada, "m1", "Hello");
        h.forget();
        h.clock.advance(Duration.ofMillis(3));

        // Act: the executor closes the session, and tells the rooms.
        runAll(later);

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.WAITING, h.handler.getOutboundFederation().getPhase(), "what was written to the stalled connection before it was closed may be lost with it: the federation is interrupted, so that a join repairs it"),
            () -> assertEquals(List.of(), h.probesTo(NORTH), "no probe is sent in its place, whose answer over a new connection would confirm what was lost: " + describe(h.sent())));
    }

    @Test
    @Tag("fmuc-R91")
    public void testProbeWrittenToAStalledSessionBeforeItsCloseCompletesIsSentAgain() {
        // Arrange: as above, and what the room under test hands over before the session is closed is its idle probe.
        final List<Runnable> later = new ArrayList<>();
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        closesItsConnectionWhenClosed(session, connection);
        federateOverASession(later, session);
        final Instant otherRoomsProbe = h.now();
        h.clock.advance(Duration.ofSeconds(1));
        assertTrue(listener.closeStalledOutgoingSession(NORTH.getDomain(), otherRoomsProbe, h.now()), "scenario: the stalled session is to be closed");
        h.elapse(h.settings.get().probeInterval().plusSeconds(1));
        final List<IQ> pending = h.probesTo(NORTH);
        assertEquals(1, pending.size(), "scenario: the idle probe is handed over while the close waits for the executor: " + describe(pending));
        h.clock.advance(Duration.ofMillis(3));

        // Act
        runAll(later);

        // Assert
        final List<IQ> probes = h.probesTo(NORTH);
        assertAll(
            () -> assertEquals(2, probes.size(), "the probe was written to the connection that was then closed: it is lost with it, and is sent again at once: " + describe(probes)),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "nothing was unconfirmed, so the room stays Federated"));
    }

    @Test
    @Tag("fmuc-R91")
    public void testProbeSentBeforeAStallCloseCompletedDoesNotCloseTheSessionThatReplacedIt() {
        // Arrange: a probe is handed over after the close of the stalled session was asked for and before the session
        // was closed, so it went over the stalled session. A new session has replaced that one since.
        final List<Runnable> later = new ArrayList<>();
        executor = later::add;
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        closesItsConnectionWhenClosed(session, connection);
        listener.sessionCreated(session);
        final Instant firstProbe = h.now();
        h.clock.advance(Duration.ofSeconds(30));
        assertTrue(listener.closeStalledOutgoingSession(NORTH.getDomain(), firstProbe, h.now()), "scenario: the stalled session is to be closed");
        h.clock.advance(Duration.ofMillis(2));
        final Instant probeOverTheStalledSession = h.now();
        h.clock.advance(Duration.ofMillis(3));
        runAll(later);
        listener.sessionDestroyed(session);
        final FakeConnection newConnection = new FakeConnection();
        final LocalOutgoingServerSession newSession = outgoingOn(newConnection, NORTH.getDomain());
        listener.sessionCreated(newSession);
        h.clock.advance(Duration.ofSeconds(30));

        // Act
        final boolean closed = listener.closeStalledOutgoingSession(NORTH.getDomain(), probeOverTheStalledSession, h.now());
        runAll(later);

        // Assert
        assertFalse(closed, "the probe went over the session that was being closed when it was handed over: nothing more is closed");
        verify(newSession, never().description("the session that replaced the stalled one is left alone")).close();
    }

    @Test
    @Tag("fmuc-R91")
    public void testSessionThatIsBeingClosedForAStallIsNotClosedASecondTime() {
        // Arrange: the close of the stalled session waits for the executor for longer than a probe timeout, and a probe
        // that was handed over after the close was asked for goes unanswered meanwhile.
        final List<Runnable> later = new ArrayList<>();
        executor = later::add;
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        closesItsConnectionWhenClosed(session, connection);
        listener.sessionCreated(session);
        final Instant firstProbe = h.now();
        h.clock.advance(Duration.ofSeconds(30));
        assertTrue(listener.closeStalledOutgoingSession(NORTH.getDomain(), firstProbe, h.now()), "scenario: the stalled session is to be closed");
        h.clock.advance(Duration.ofSeconds(1));
        final Instant laterProbe = h.now();
        h.clock.advance(Duration.ofSeconds(30));

        // Act
        final boolean closedAgain = listener.closeStalledOutgoingSession(NORTH.getDomain(), laterProbe, h.now());
        runAll(later);

        // Assert
        assertFalse(closedAgain, "the only session to the peer's domain is already being closed");
        verify(session, times(1).description("the session is closed once")).close();
    }

    /**
     * A service that is created again while this server runs (its description was changed, for example) gets a new
     * listener, while the outgoing sessions that carry what the service sends stay open, and are not announced again.
     */
    @Test
    @Tag("fmuc-R90")
    @Tag("fmuc-R91")
    public void testListenerThatStartsKnowsTheOutgoingSessionsThatExistAlready() {
        // Arrange: an outgoing session to the peer's domain exists before the listener starts.
        h.federateWithNorth();
        settle(NORTH);
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        listener = new FederationServerSessionListener(ROOM.getDomain(), this::roomsWithPeerOn, name -> lock, name -> ROOM.getNode().equals(name) ? room : null,
            r -> h.handler, synced::add, task -> executor.execute(task), h.clock, ended -> { }, () -> List.of(session));

        // Act
        listener.start();
        final FMUCLinkCloseSource.SessionState state = listener.outgoingSessionTo(NORTH.getDomain());
        final Instant probeSentAt = h.now();
        h.clock.advance(Duration.ofSeconds(30));
        final boolean closed = listener.closeStalledOutgoingSession(NORTH.getDomain(), probeSentAt, h.now());
        h.forget();
        connection.close();

        // Assert
        assertAll(
            () -> assertEquals(FMUCLinkCloseSource.SessionState.ATTACHED, state, "the state of a session that existed when the listener started is reported (R90)"),
            () -> assertTrue(closed, "such a session is closed when a probe sent over it goes unanswered (R91)"),
            () -> assertEquals(1, h.probesTo(NORTH).size(), "and the close of its connection is seen, so that the room probes at once (R58): " + describe(h.sent())));
    }

    @Test
    @Tag("fmuc-R91")
    public void testStallCloseWhoseReportComesLateIsDatedWhenTheSessionWasClosed() {
        // Arrange: the stalled session is closed, and its connection reports the close only later (the end of the
        // stream waits to be written to a connection that has stopped moving). The room under test relays a message
        // in between, which goes over a new connection.
        final List<Runnable> later = new ArrayList<>();
        final FakeConnection connection = new FakeConnection();
        final LocalOutgoingServerSession session = outgoingOn(connection, NORTH.getDomain());
        final MUCOccupant ada = federateOverASession(later, session);
        final Instant otherRoomsProbe = h.now();
        h.clock.advance(Duration.ofSeconds(5));
        assertTrue(listener.closeStalledOutgoingSession(NORTH.getDomain(), otherRoomsProbe, h.now()), "scenario: the stalled session is to be closed");
        runAll(later);
        verify(session, times(1).description("scenario: the session is closed")).close();
        h.clock.advance(Duration.ofSeconds(1));
        h.localSays(ada, "m1", "Hello");
        h.forget();
        h.clock.advance(Duration.ofSeconds(1));

        // Act: the close is reported.
        connection.close();
        runAll(later);

        // Assert
        assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.getOutboundFederation().getPhase(), "what the room sent after the session was closed did not go over it: the federation stands");
    }
}
