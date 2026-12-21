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

import org.jivesoftware.Fixtures;
import org.jivesoftware.database.ConnectionProvider;
import org.jivesoftware.database.DbConnectionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.openfire.muc.cluster.MUCServicePropertyClusterEventTask;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Unit tests of where a room's high-water mark is kept across a restart (R64): the store over the properties of the
 * group chat service ({@link FMUCHighWaterMarkStore.InServiceProperties}), on a database that the test stands in for,
 * and the removal of a property on the other nodes of a cluster.
 *
 * @author Matthew Vivian
 */
public class FMUCHighWaterMarkStoreTest
{
    /** The statements sent to the database, in order. */
    private static final List<String> statements = Collections.synchronizedList(new ArrayList<>());

    /** Whether the database refuses every write. */
    private static final AtomicBoolean writesFail = new AtomicBoolean();

    private static ConnectionProvider previousProvider;

    private String serviceName;
    private FMUCHighWaterMarkStore store;

    @BeforeAll
    public static void standInForTheDatabase() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        final XMPPServer server = Fixtures.mockXMPPServer();
        final MultiUserChatManager manager = mock(MultiUserChatManager.class, withSettings().lenient());
        doReturn(1L).when(manager).getMultiUserChatServiceID(anyString());
        doReturn(manager).when(server).getMultiUserChatManager();
        //noinspection deprecation
        XMPPServer.setInstance(server);

        final Connection connection = mock(Connection.class, withSettings().lenient());
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            final String sql = invocation.getArgument(0);
            final PreparedStatement statement = mock(PreparedStatement.class, withSettings().lenient());
            final ResultSet none = mock(ResultSet.class, withSettings().lenient());
            when(statement.executeQuery()).thenReturn(none);
            when(statement.executeUpdate()).thenAnswer(update -> {
                if (writesFail.get()) {
                    throw new SQLException("The database refuses writes in this test.");
                }
                statements.add(sql);
                return 1;
            });
            return statement;
        });
        final ConnectionProvider provider = mock(ConnectionProvider.class, withSettings().lenient());
        when(provider.getConnection()).thenReturn(connection);
        previousProvider = DbConnectionManager.getConnectionProvider();
        DbConnectionManager.setConnectionProvider(provider);
    }

    @AfterAll
    public static void restoreTheDatabase() {
        DbConnectionManager.setConnectionProvider(previousProvider);
        Fixtures.clearExistingProperties();
    }

    @BeforeEach
    public void newService() {
        // A service of its own for each test: the properties of a service are kept in memory by its name.
        serviceName = "rooms-" + UUID.randomUUID();
        store = new FMUCHighWaterMarkStore.InServiceProperties(serviceName);
        writesFail.set(false);
        statements.clear();
    }

    private JID room(final String node) {
        return new JID(node, serviceName + "." + Fixtures.XMPP_DOMAIN, null);
    }

    /**
     * Forgetting the mark of one room must leave the mark of a room whose name starts with the same text, in memory
     * as in the database, so that the other room neither asks for all history nor fails to write its next mark.
     */
    @Test
    @Tag("fmuc-R64")
    public void testForgettingAMarkLeavesTheMarkOfARoomWhoseNameStartsTheSame() {
        // Arrange
        final FMUCHighWaterMarkStore.Stored ops2Mark = new FMUCHighWaterMarkStore.Stored(NORTH, Instant.parse("2026-12-01T10:00:00Z"));
        store.save(room("ops"), new FMUCHighWaterMarkStore.Stored(NORTH, Instant.parse("2026-12-01T09:00:00Z")));
        store.save(room("ops2"), ops2Mark);
        statements.clear();

        // Act
        store.delete(room("ops"));
        final boolean savedAgain = store.save(room("ops2"), new FMUCHighWaterMarkStore.Stored(NORTH, Instant.parse("2026-12-01T11:00:00Z")));

        // Assert
        assertAll(
            () -> assertNull(store.load(room("ops")), "the forgotten mark is gone"),
            () -> assertTrue(savedAgain, "the other room's next mark is written"),
            () -> assertTrue(statements.stream().noneMatch(sql -> sql.startsWith("INSERT")), "the other room's next mark replaces its stored row rather than adding one: " + statements),
            () -> assertEquals(Instant.parse("2026-12-01T11:00:00Z"), store.load(room("ops2")).mark(), "the other room keeps its own mark"));
    }

    /**
     * Two rooms whose names differ only by a trailing dot must each keep their own mark: a room that restored the
     * newer mark of the other would ask for history from a point it never reached.
     */
    @Test
    @Tag("fmuc-R64")
    public void testRoomsWhoseNamesDifferByATrailingDotKeepTheirOwnMarks() {
        // Arrange
        final FMUCHighWaterMarkStore.Stored withoutDot = new FMUCHighWaterMarkStore.Stored(NORTH, Instant.parse("2026-12-01T09:00:00Z"));
        final FMUCHighWaterMarkStore.Stored withDot = new FMUCHighWaterMarkStore.Stored(WEST, Instant.parse("2026-12-01T12:00:00Z"));

        // Act
        store.save(room("ops"), withoutDot);
        store.save(room("ops."), withDot);

        // Assert
        assertAll(
            () -> assertEquals(withoutDot, store.load(room("ops")), "the room without the dot keeps its own mark"),
            () -> assertEquals(withDot, store.load(room("ops.")), "the room with the dot reads back the mark it wrote"));
    }

    /**
     * A mark that the database does not take must be reported as not written, and must not be taken as stored in
     * memory, so that the room writes it again at the next opportunity, and that attempt adds the row.
     */
    @Test
    @Tag("fmuc-R64")
    public void testAMarkThatTheDatabaseRefusesIsReportedAndWrittenLater() {
        // Arrange
        final FMUCHighWaterMarkStore.Stored mark = new FMUCHighWaterMarkStore.Stored(NORTH, Instant.parse("2026-12-01T09:00:00Z"));
        writesFail.set(true);

        // Act
        final boolean firstAttempt = store.save(room("ops"), mark);
        final FMUCHighWaterMarkStore.Stored afterFailure = store.load(room("ops"));
        writesFail.set(false);
        final boolean secondAttempt = store.save(room("ops"), mark);

        // Assert
        assertAll(
            () -> assertFalse(firstAttempt, "a mark that the database refused is reported as not written"),
            () -> assertNull(afterFailure, "a mark that the database refused is not taken as stored"),
            () -> assertTrue(secondAttempt, "the next attempt writes the mark"),
            () -> assertEquals(List.of("INSERT"), statements.stream().map(sql -> sql.substring(0, sql.indexOf(' '))).toList(), "the next attempt adds the row that the refused write did not"),
            () -> assertEquals(mark, store.load(room("ops")), "the mark is then read back"));
    }

    /**
     * A mark whose removal the database refuses must not be taken as removed in memory: the database still holds it
     * and a restart would bring it back, and the next removal would find nothing to remove and leave the row.
     */
    @Test
    @Tag("fmuc-R64")
    public void testAMarkWhoseRemovalTheDatabaseRefusesIsKeptAndRemovedLater() {
        // Arrange
        final FMUCHighWaterMarkStore.Stored mark = new FMUCHighWaterMarkStore.Stored(NORTH, Instant.parse("2026-12-01T09:00:00Z"));
        store.save(room("ops"), mark);
        statements.clear();
        writesFail.set(true);

        // Act
        store.delete(room("ops"));
        final FMUCHighWaterMarkStore.Stored afterFailure = store.load(room("ops"));
        writesFail.set(false);
        store.delete(room("ops"));

        // Assert
        assertAll(
            () -> assertEquals(mark, afterFailure, "a mark that the database still holds is not taken as removed"),
            () -> assertEquals(List.of("DELETE"), statements.stream().map(sql -> sql.substring(0, sql.indexOf(' '))).toList(), "the next removal deletes the row that the refused removal left"),
            () -> assertNull(store.load(room("ops")), "the mark is then gone"));
    }

    /**
     * When another cluster node removes one property of the service, this node must remove only that property, not
     * those whose names start with its name (a peer server whose domain starts the same, a room whose name does).
     */
    @Test
    public void testAnExactRemovalOnAnotherClusterNodeRemovesOnlyThatProperty() {
        // Arrange
        MUCPersistenceManager.setLocalProperty(serviceName, "fmuc.peer.example.com.retry-max", "60");
        MUCPersistenceManager.setLocalProperty(serviceName, "fmuc.peer.example.com", "x");
        MUCPersistenceManager.setLocalProperty(serviceName, "fmuc.peer.example.community", "y");

        // Act
        MUCServicePropertyClusterEventTask.createExactDeleteTask(serviceName, "fmuc.peer.example.com").run();

        // Assert
        assertAll(
            () -> assertNull(MUCPersistenceManager.getProperty(serviceName, "fmuc.peer.example.com"), "the removed property is gone"),
            () -> assertEquals("y", MUCPersistenceManager.getProperty(serviceName, "fmuc.peer.example.community"), "a property whose name starts with the removed name stays"),
            () -> assertEquals("60", MUCPersistenceManager.getProperty(serviceName, "fmuc.peer.example.com.retry-max"), "a property under the removed name stays"));
    }

    /**
     * The removal of one property, as sent to another cluster node, must still remove that property only once the
     * node has read it.
     */
    @Test
    public void testAnExactRemovalStaysExactOnTheWayToAnotherClusterNode() throws Exception {
        // Arrange
        final MUCServicePropertyClusterEventTask sent = MUCServicePropertyClusterEventTask.createExactDeleteTask(serviceName, "fmuc.peer.example.com");
        final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.io.ObjectOutputStream out = new java.io.ObjectOutputStream(bytes)) {
            sent.writeExternal(out);
        }
        final MUCServicePropertyClusterEventTask received = new MUCServicePropertyClusterEventTask();
        try (java.io.ObjectInputStream in = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray()))) {
            received.readExternal(in);
        }
        MUCPersistenceManager.setLocalProperty(serviceName, "fmuc.peer.example.com", "x");
        MUCPersistenceManager.setLocalProperty(serviceName, "fmuc.peer.example.community", "y");

        // Act: the task as another node receives it.
        received.run();

        // Assert
        assertAll(
            () -> assertNull(MUCPersistenceManager.getProperty(serviceName, "fmuc.peer.example.com"), "the receiving node removes the property"),
            () -> assertEquals("y", MUCPersistenceManager.getProperty(serviceName, "fmuc.peer.example.community"), "the receiving node keeps a property whose name starts with the removed name"));
    }
}
