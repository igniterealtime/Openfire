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

import org.jivesoftware.openfire.Connection;
import org.jivesoftware.openfire.ConnectionCloseListener;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.session.DomainPair;
import org.jivesoftware.openfire.session.LocalIncomingServerSession;
import org.jivesoftware.openfire.session.LocalOutgoingServerSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.Lock;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.mock;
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
        doReturn(h.handler).when(room).getFmucHandler();
        lock = mock(Lock.class);
        roomsWithDeadlines = Set.of(ROOM);
        executor = Runnable::run;
        listener = newListener(name -> ROOM.getNode().equals(name) ? room : null);
    }

    @AfterEach
    public void switchFmucBackOn() {
        FMUCTestHarness.setFmucEnabledForServer(true);
    }

    private FederationServerSessionListener newListener(Function<String, MUCRoom> roomInMemory) {
        return new FederationServerSessionListener(ROOM.getDomain(), () -> roomsWithDeadlines, name -> lock, name -> {
            looked.add(name);
            return roomInMemory.apply(name);
        }, synced::add, task -> executor.execute(task));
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
        final Supplier<Collection<JID>> rooms = mock(Supplier.class);
        @SuppressWarnings("unchecked")
        final Function<String, Lock> locks = mock(Function.class);
        listener = new FederationServerSessionListener(ROOM.getDomain(), rooms, locks, name -> room, synced::add, Runnable::run);
        final LocalIncomingServerSession session = incomingValidatedFor(NORTH.getDomain());

        // Act
        listener.sessionDestroyed(session);
        listener.sessionCreated(session);

        // Assert
        assertTrue(h.sent().isEmpty(), "with FMUC switched off for the server, a closed session sends nothing: " + describe(h.sent()));
        verify(rooms, never().description("with FMUC off no room is looked at")).get();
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
        boolean closed;

        FakeConnection() {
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
}
