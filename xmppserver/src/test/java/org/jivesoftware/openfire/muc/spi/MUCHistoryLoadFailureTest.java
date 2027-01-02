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
import org.jivesoftware.openfire.muc.HistoryStrategy;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MUCRoomHistory;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Verifies that a room whose history could not be read from the database in full is not taken to have its history in
 * memory: the next read loads it again, instead of finding an empty history that a merge of older messages (as FMUC
 * does with the history that another node sends) would then put in the place of what the database holds.
 *
 * @author Matthew Vivian
 */
public class MUCHistoryLoadFailureTest
{
    /** How many history queries were sent to the database. */
    private static final AtomicInteger queries = new AtomicInteger();

    private static ConnectionProvider previousProvider;

    private static MultiUserChatManager manager;

    /**
     * Stands in for a database whose first history query fails while its rows are read, and whose later queries
     * return one message.
     */
    @BeforeAll
    public static void standInForTheDatabase() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        final XMPPServer server = Fixtures.mockXMPPServer();
        manager = mock(MultiUserChatManager.class, withSettings().lenient());
        doReturn(manager).when(server).getMultiUserChatManager();
        //noinspection deprecation
        XMPPServer.setInstance(server);

        final Connection connection = mock(Connection.class, withSettings().lenient());
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            final PreparedStatement statement = mock(PreparedStatement.class, withSettings().lenient());
            when(statement.executeQuery()).thenAnswer(query -> {
                final ResultSet rows = mock(ResultSet.class, withSettings().lenient());
                if (queries.incrementAndGet() == 1) {
                    when(rows.next()).thenThrow(new SQLException("The connection is lost while the rows are read in this test."));
                } else {
                    when(rows.next()).thenReturn(true, false);
                    when(rows.getString("sender")).thenReturn("ada@example.org/desk");
                    when(rows.getString("nickname")).thenReturn("Ada");
                    when(rows.getString("logTime")).thenReturn("001765000000000");
                    when(rows.getString("body")).thenReturn("Hello");
                }
                return rows;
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

    @Test
    public void testHistoryThatCouldNotBeReadInFullIsLoadedAgainAtTheNextRead() {
        // Arrange: a room that logs its conversation, on a service that finds it by name.
        final JID roomJID = new JID("lobby-" + UUID.randomUUID(), "conference." + Fixtures.XMPP_DOMAIN, null);
        final MUCRoom room = mock(MUCRoom.class, withSettings().lenient());
        doReturn(roomJID).when(room).getJID();
        doReturn(1L).when(room).getID();
        doReturn(true).when(room).isLogEnabled();
        final MUCOccupant self = mock(MUCOccupant.class, withSettings().lenient());
        doReturn(roomJID).when(self).getOccupantJID();
        doReturn(self).when(room).getSelfRepresentation();
        final HistoryStrategy strategy = new HistoryStrategy(roomJID, null);
        strategy.setType(HistoryStrategy.Type.all);
        final MUCRoomHistory history = new MUCRoomHistory(room, strategy);
        doReturn(history).when(room).getRoomHistory();
        final MultiUserChatService service = mock(MultiUserChatService.class, withSettings().lenient());
        doReturn(room).when(service).getChatRoom(roomJID.getNode());
        doReturn(service).when(manager).getMultiUserChatService(any(JID.class));
        queries.set(0);

        // Act: the first load fails while the rows are read. The history is then read.
        assertThrows(SQLException.class, () -> MUCPersistenceManager.loadHistory(room), "scenario: the first load must fail");
        final List<String> bodies = new ArrayList<>();
        for (final Iterator<Message> messages = history.getMessageHistory(); messages.hasNext(); ) {
            bodies.add(messages.next().getBody());
        }

        // Assert
        assertAll(
            () -> assertEquals(2, queries.get(), "a history that could not be read in full is not taken as loaded: the next read asks the database again"),
            () -> assertEquals(List.of("Hello"), bodies, "the read that follows a failed load returns what the database holds, not an empty history"));
    }
}
