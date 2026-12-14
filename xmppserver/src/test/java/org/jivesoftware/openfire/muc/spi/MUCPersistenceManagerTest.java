/*
 * Copyright (C) 2025-2026 Ignite Realtime Foundation. All rights reserved.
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
import org.jivesoftware.Fixtures;
import org.jivesoftware.util.JiveGlobals;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.jivesoftware.database.DbConnectionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.mockito.MockedStatic;
import org.mockito.quality.Strictness;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Types;
import java.util.Date;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Unit tests that verify the implementation of {@link MUCPersistenceManager}
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 * @author Matthew Vivian
 */
public class MUCPersistenceManagerTest
{
    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @BeforeEach
    public void setUp() {
        Fixtures.clearExistingProperties();
    }

    @AfterEach
    public void tearDown() {
        Fixtures.clearExistingProperties();
    }

    // =====================================
    // Tests for constructRoomSubjectMessage
    // =====================================

    /**
     * Verifies that the provided stanza is a correct representation of a 'subject change' as specified by XEP-0045.
     *
     * @param stanza The stanza that is to be tested
     * @param message A (prefix for) an error message, used when the assertion fails.
     */
    public void assertValidSubjectChangeStanza(final Packet stanza, final String message)
    {
        assertNotNull(stanza, message + ": stanza was null.");
        assertNotNull(stanza.getFrom(), message + ": stanza did not have a 'from' attribute (which is expected to be the room or an authorNickname's JID");
        assertInstanceOf(Message.class, stanza, message + ": stanza is not a Message.");
        assertNotNull(stanza.getElement().element("subject"), message + ": stanza must (but did not) have a 'subject' element (even if there's no subject, in which case the element is expected to be empty).");
        assertNull(((Message) stanza).getBody(), message + ": stanza must not (but did) have a 'body'.");
    }

    /**
     * Verifies that {@link MUCPersistenceManager#constructRoomSubjectMessage(JID, String, Instant, String)}
     * successfully generates a 'subject change' stanza, when no subject is provided.
     */
    @Test
    public void testConstructRoomSubjectMessageEmptySubject()
    {
        // Setup test fixture.
        final JID roomJID = new JID("testroom@conference.example.org");
        final String subject = null;
        final Instant date = null;
        final String authorNickname = null;

        // Execute system under test.
        final Message result = MUCPersistenceManager.constructRoomSubjectMessage(roomJID, subject, date, authorNickname);

        // Verify results.
        assertValidSubjectChangeStanza(result, "Expected the generated stanza to be a valid 'subject change' stanza, but it was not");
        assertTrue(result.getSubject() == null || result.getSubject().isEmpty(), "Didn't expect the generated stanza to have a subject (but it had).");
    }

    /**
     * Verifies that {@link MUCPersistenceManager#constructRoomSubjectMessage(JID, String, Instant, String)}
     * successfully generates a 'subject change' stanza, when a subject is provided.
     */
    @Test
    public void testConstructRoomSubjectMessageNonEmptySubject()
    {
        // Setup test fixture.
        final JID roomJID = new JID("testroom@conference.example.org");
        final String subject = "A test subject";
        final Instant date = null;
        final String authorNickname = null;

        // Execute system under test.
        final Message result = MUCPersistenceManager.constructRoomSubjectMessage(roomJID, subject, date, authorNickname);

        // Verify results.
        assertValidSubjectChangeStanza(result, "Expected the generated stanza to be a valid 'subject change' stanza, but it was not");
        assertEquals(subject, result.getSubject(), "Expected the generated stanza to reflect the subject that was used in the input (but it did not).");
    }

    /**
     * Verifies that {@link MUCPersistenceManager#constructRoomSubjectMessage(JID, String, Instant, String)}
     * successfully generates a 'subject change' stanza, when a subject and an author is provided.
     */
    @Test
    public void testConstructRoomSubjectMessageAuthor()
    {
        // Setup test fixture.
        final JID roomJID = new JID("testroom@conference.example.org");
        final String subject = "A test subject";
        final Instant date = null;
        final String authorNickname = "My Nickname";

        // Execute system under test.
        final Message result = MUCPersistenceManager.constructRoomSubjectMessage(roomJID, subject, date, authorNickname);

        // Verify results.
        assertValidSubjectChangeStanza(result, "Expected the generated stanza to be a valid 'subject change' stanza, but it was not");
        assertEquals(authorNickname, result.getFrom().getResource(), "Expected the generated stanza's 'from' address to represent the nickname of the author of the subject (but it did not).");
    }

    /**
     * Verifies that {@link MUCPersistenceManager#constructRoomSubjectMessage(JID, String, Instant, String)}
     * successfully generates a 'subject change' stanza, when a subject and a subject change date is provided.
     */
    @Test
    public void testConstructRoomSubjectDate()
    {
        // Setup test fixture.
        final JID roomJID = new JID("testroom@conference.example.org");
        final String subject = "A test subject";
        final Instant date = ZonedDateTime.of(1969, 7, 21, 2, 56, 15, 123000000, ZoneOffset.UTC).toInstant();
        final String authorNickname = null;

        // Execute system under test.
        final Message result = MUCPersistenceManager.constructRoomSubjectMessage(roomJID, subject, date, authorNickname);

        // Verify results.
        assertValidSubjectChangeStanza(result, "Expected the generated stanza to be a valid 'subject change' stanza, but it was not");
        final Element delayElement = result.getChildElement("delay", "urn:xmpp:delay");

        assertEquals("1969-07-21T02:56:15.123Z", delayElement.attributeValue("stamp"), "Expected the generated stanza's 'from' address to represent the timestamp when the subject change was applied (but it did not).");
    }

    // =====================================
    // Tests for ROOM_LOADING_WORKERS property
    // =====================================

    @Test
    public void roomLoadingWorkersPropertyDefaultsToTwo() {
        // When no property is set, the default should be 2 (parallel loading with 2 workers)
        assertThat(MUCPersistenceManager.ROOM_LOADING_WORKERS.getValue(), is(2));
    }

    @Test
    public void roomLoadingWorkersPropertyAcceptsValidValues() {
        // Test that valid values within range are accepted
        JiveGlobals.setProperty("xmpp.muc.loading.workers", "3");
        assertThat(MUCPersistenceManager.ROOM_LOADING_WORKERS.getValue(), is(3));

        JiveGlobals.setProperty("xmpp.muc.loading.workers", "5");
        assertThat(MUCPersistenceManager.ROOM_LOADING_WORKERS.getValue(), is(5));
    }

    @Test
    public void roomLoadingWorkersPropertyRejectsValueBelowMinimum() {
        // Values below 1 should be rejected and default should be used
        JiveGlobals.setProperty("xmpp.muc.loading.workers", "0");
        assertThat(MUCPersistenceManager.ROOM_LOADING_WORKERS.getValue(), is(2));

        JiveGlobals.setProperty("xmpp.muc.loading.workers", "-1");
        assertThat(MUCPersistenceManager.ROOM_LOADING_WORKERS.getValue(), is(2));
    }

    @Test
    public void roomLoadingWorkersPropertyRejectsValueAboveMaximum() {
        // Values above 5 should be rejected and default should be used
        JiveGlobals.setProperty("xmpp.muc.loading.workers", "6");
        assertThat(MUCPersistenceManager.ROOM_LOADING_WORKERS.getValue(), is(2));

        JiveGlobals.setProperty("xmpp.muc.loading.workers", "10");
        assertThat(MUCPersistenceManager.ROOM_LOADING_WORKERS.getValue(), is(2));
    }

    @Test
    public void roomLoadingWorkersPropertyRejectsNonNumericValues() {
        // Non-numeric values should be rejected and default should be used
        JiveGlobals.setProperty("xmpp.muc.loading.workers", "abc");
        assertThat(MUCPersistenceManager.ROOM_LOADING_WORKERS.getValue(), is(2));
    }

    @Test
    public void roomLoadingWorkersPropertyAcceptsBoundaryValues() {
        // Test boundary values: minimum (1) and maximum (5)
        JiveGlobals.setProperty("xmpp.muc.loading.workers", "1");
        assertThat(MUCPersistenceManager.ROOM_LOADING_WORKERS.getValue(), is(1));

        JiveGlobals.setProperty("xmpp.muc.loading.workers", "5");
        assertThat(MUCPersistenceManager.ROOM_LOADING_WORKERS.getValue(), is(5));
    }

    // =====================================
    // Tests for parseFmucInboundNodes
    // =====================================

    /**
     * Verifies that the rooms that may join a federated room are read back in the order in which they were stored, one
     * on each line.
     */
    @Test
    public void testParseFmucInboundNodesKeepsTheStoredOrder()
    {
        final Set<JID> result = MUCPersistenceManager.parseFmucInboundNodes("b@conference.example.org\na@conference.example.org\nc@rooms.example.com");

        assertEquals(List.of(new JID("b@conference.example.org"), new JID("a@conference.example.org"), new JID("c@rooms.example.com")), new ArrayList<>(result),
            "the permitted rooms must be read in the order in which they were stored, so that the admin console shows them as they were entered");
    }

    /**
     * Verifies that an empty stored list (which permits no room) is read as an empty set, rather than failing the
     * loading of the room.
     */
    @Test
    public void testParseFmucInboundNodesReadsAnEmptyListAsAnEmptySet()
    {
        final Set<JID> result = MUCPersistenceManager.parseFmucInboundNodes("");

        assertNotNull(result, "an empty stored list must not be read as 'unset'");
        assertTrue(result.isEmpty(), "an empty stored list permits no room");
    }

    /**
     * Verifies that blank lines, surrounding white space and lines that are not addresses are skipped, so that one bad
     * line does not stop the room from loading.
     */
    @Test
    public void testParseFmucInboundNodesSkipsBlankAndInvalidLines()
    {
        final Set<JID> result = MUCPersistenceManager.parseFmucInboundNodes("\n  a@conference.example.org \r\n\n@\nb@conference.example.org\n");

        assertEquals(List.of(new JID("a@conference.example.org"), new JID("b@conference.example.org")), new ArrayList<>(result),
            "blank and invalid lines must be skipped, and the valid addresses kept in order");
    }

    /**
     * Verifies that a missing stored list stays unset.
     */
    @Test
    public void testParseFmucInboundNodesReadsNullAsNull()
    {
        assertNull(MUCPersistenceManager.parseFmucInboundNodes(null), "a missing stored list must stay unset");
    }

    // =====================================
    // Tests for the stored form of the permitted rooms
    // =====================================

    /**
     * Verifies that an empty list of permitted rooms is stored as no value rather than as an empty string, so that a
     * version of Openfire that reads an empty string as an error can still load the room.
     */
    @Test
    public void emptyPermittedListIsStoredAsNull()
    {
        assertNull(MUCPersistenceManager.formatFmucInboundNodes(new LinkedHashSet<>()), "an empty list must be stored as no value");
        assertNull(MUCPersistenceManager.formatFmucInboundNodes(null), "an unset list must be stored as no value");
        assertEquals("b@conference.example.org\na@conference.example.org",
            MUCPersistenceManager.formatFmucInboundNodes(new LinkedHashSet<>(List.of(new JID("b@conference.example.org"), new JID("a@conference.example.org")))),
            "a list with rooms is stored one on each line, in order");
    }

    /**
     * Verifies that a room loaded with no stored value and a room loaded with an empty stored value both permit no
     * room (R3).
     */
    @Test
    public void nullAndEmptyBothPermitNoRoomWhenLoaded()
    {
        final FMUCFakeRoom room = new FMUCFakeRoom(new JID("local@conference.example.org"), java.time.Clock.systemUTC());
        final JID peer = new JID("room@conference.example.org");
        for (final String stored : new String[] { null, "" }) {
            room.permittedNodes = MUCPersistenceManager.parseFmucInboundNodes(stored);
            assertFalse(new FMUCPeerPolicy(room).isPermitted(peer), "a room loaded with the stored value " + (stored == null ? "null" : "'" + stored + "'") + " must permit no room");
        }
        room.permittedNodes = MUCPersistenceManager.parseFmucInboundNodes(MUCPersistenceManager.formatFmucInboundNodes(new LinkedHashSet<>()));
        assertFalse(new FMUCPeerPolicy(room).isPermitted(peer), "an empty list that was stored and loaded again must permit no room");
    }

    /**
     * Verifies that saving a room writes an empty list of permitted rooms to the database as SQL NULL, both when the
     * room is updated (column 24 of the statement) and when it is inserted (column 30).
     */
    @ParameterizedTest
    @CsvSource({ "true, 24", "false, 30" })
    public void saveToDBWritesAnEmptyPermittedListAsNull(final boolean alreadySaved, final int column) throws Exception
    {
        // Arrange
        final PreparedStatement statement = mock(PreparedStatement.class);
        final MUCRoom room = savableRoom(alreadySaved, new LinkedHashSet<>());

        // Act
        saveWithStatement(room, statement);

        // Assert
        verify(statement, times(1).description("an empty list must be written as SQL NULL")).setNull(column, Types.VARCHAR);
        verify(statement, never().description("an empty list must not be written as a string")).setString(eq(column), any());
    }

    /**
     * Verifies that saving a room writes a list of permitted rooms to the database one on each line, in order, both
     * when the room is updated and when it is inserted.
     */
    @ParameterizedTest
    @CsvSource({ "true, 24", "false, 30" })
    public void saveToDBWritesAPermittedListOneOnEachLine(final boolean alreadySaved, final int column) throws Exception
    {
        // Arrange
        final PreparedStatement statement = mock(PreparedStatement.class);
        final MUCRoom room = savableRoom(alreadySaved, new LinkedHashSet<>(List.of(new JID("b@conference.example.org"), new JID("a@conference.example.org"))));

        // Act
        saveWithStatement(room, statement);

        // Assert
        verify(statement, times(1).description("the permitted rooms must be written one on each line, in order")).setString(column, "b@conference.example.org\na@conference.example.org");
    }

    private static MUCRoom savableRoom(final boolean alreadySaved, final Set<JID> inboundNodes)
    {
        final MUCRoom room = mock(MUCRoom.class, withSettings().strictness(Strictness.LENIENT));
        final Date now = new Date();
        doReturn(alreadySaved).when(room).wasSavedToDB();
        doReturn(now).when(room).getCreationDate();
        doReturn(now).when(room).getModificationDate();
        doReturn(now).when(room).getLockedDate();
        doReturn("room").when(room).getName();
        doReturn("anyone").when(room).canSendPrivateMessage();
        doReturn(inboundNodes).when(room).getFmucInboundNodes();
        final MultiUserChatService service = mock(MultiUserChatService.class, withSettings().strictness(Strictness.LENIENT));
        doReturn("conference").when(service).getServiceName();
        doReturn(service).when(room).getMUCService();
        return room;
    }

    private static void saveWithStatement(final MUCRoom room, final PreparedStatement statement) throws Exception
    {
        final XMPPServer server = Fixtures.mockXMPPServer();
        doReturn(mock(MultiUserChatManager.class, withSettings().strictness(Strictness.LENIENT))).when(server).getMultiUserChatManager();
        //noinspection deprecation
        XMPPServer.setInstance(server);
        final Connection connection = mock(Connection.class);
        doReturn(statement).when(connection).prepareStatement(anyString());
        try (final MockedStatic<DbConnectionManager> db = mockStatic(DbConnectionManager.class)) {
            db.when(DbConnectionManager::getConnection).thenReturn(connection);
            MUCPersistenceManager.saveToDB(room);
        } finally {
            //noinspection deprecation
            XMPPServer.setInstance(null);
        }
    }
}