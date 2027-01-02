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
package org.jivesoftware.openfire.admin;

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.XMPPServerInfo;
import org.jivesoftware.util.JiveGlobals;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.xmpp.packet.JID;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests that verify how {@link JDBCAdminProvider} lists administrators that are stored in an external database,
 * when one of them cannot be used in an XMPP address.
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class JDBCAdminProviderTest
{
    private static final String CONNECTION_STRING = "jdbc:hsqldb:mem:jdbcadminprovidertest;user=sa;password=";

    /**
     * Creates an in-memory database with two tables of administrators, unescaped and escaped, each of which holds one
     * username that cannot be used in an XMPP address.
     */
    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();

        try (final Connection con = DriverManager.getConnection(CONNECTION_STRING);
             final Statement stmt = con.createStatement())
        {
            stmt.execute("DROP TABLE externaladmins IF EXISTS");
            stmt.execute("CREATE TABLE externaladmins (username VARCHAR(64) NOT NULL)");

            // A username with a leading space cannot be escaped into the node part of an XMPP address.
            stmt.execute("INSERT INTO externaladmins (username) VALUES ('alice'), (' bob'), ('carol')");

            // A table that holds escaped usernames. A tab cannot be part of the node part of an XMPP address.
            stmt.execute("DROP TABLE escapedadmins IF EXISTS");
            stmt.execute("CREATE TABLE escapedadmins (username VARCHAR(64) NOT NULL)");
            stmt.execute("INSERT INTO escapedadmins (username) VALUES ('alice'), ('a' || CHAR(9) || 'b'), ('carol')");
        }
    }

    /**
     * Configures the provider to read the administrators from the in-memory database. By default, it reads the table of
     * unescaped usernames; a test can override that.
     */
    @BeforeEach
    public void setUp()
    {
        JiveGlobals.setProperty("jdbcAdminProvider.useConnectionProvider", "false");
        JiveGlobals.setProperty("jdbcProvider.driver", "org.hsqldb.jdbcDriver");
        JiveGlobals.setProperty("jdbcProvider.connectionString", CONNECTION_STRING);
        JiveGlobals.setProperty("jdbcAdminProvider.getAdminsSQL", "SELECT username FROM externaladmins ORDER BY username");
        JiveGlobals.setProperty("jdbcAdminProvider.isEscaped", "false");
        XMPPServerInfo.XMPP_DOMAIN.setValue(Fixtures.XMPP_DOMAIN);
    }

    /**
     * Removes the properties that were set by the test.
     */
    @AfterEach
    public void tearDown()
    {
        Fixtures.clearExistingProperties();
    }

    /**
     * Asserts that an administrator whose username cannot be used in an XMPP address is left out of the list, and does
     * not prevent the other administrators from being listed.
     */
    @Test
    public void getAdminsListsValidAdminsWhenOneCannotBeEscaped()
    {
        // Setup test fixture.
        final JDBCAdminProvider provider = new JDBCAdminProvider();
        final String domain = Fixtures.XMPP_DOMAIN;

        // Execute system under test.
        final List<JID> result = provider.getAdmins();

        // Verify result.
        assertEquals(List.of(new JID("alice", domain, null), new JID("carol", domain, null)), result, "Expected exactly the administrators with a valid username to be listed.");
    }

    /**
     * Asserts that an administrator whose escaped username cannot be used in an XMPP address is left out of the list,
     * and does not prevent the other administrators from being listed.
     */
    @Test
    public void getAdminsListsValidAdminsWhenOneEscapedNameIsInvalid()
    {
        // Setup test fixture.
        JiveGlobals.setProperty("jdbcAdminProvider.getAdminsSQL", "SELECT username FROM escapedadmins ORDER BY username");
        JiveGlobals.setProperty("jdbcAdminProvider.isEscaped", "true");
        final JDBCAdminProvider provider = new JDBCAdminProvider();
        final String domain = Fixtures.XMPP_DOMAIN;

        // Execute system under test.
        final List<JID> result = provider.getAdmins();

        // Verify result.
        assertEquals(List.of(new JID("alice", domain, null), new JID("carol", domain, null)), result, "Expected exactly the administrators with a valid username to be listed.");
    }

    /**
     * Asserts that a list of administrators in which no username can be used in an XMPP address is refused, rather than
     * returned as an empty list (which would let the default 'admin' account log in).
     */
    @Test
    public void getAdminsRefusesListInWhichNoAdminCanBeUsed()
    {
        // Setup test fixture.
        JiveGlobals.setProperty("jdbcAdminProvider.getAdminsSQL", "SELECT username FROM externaladmins WHERE username = ' bob'");
        final JDBCAdminProvider provider = new JDBCAdminProvider();

        // Execute system under test.
        final Executable result = provider::getAdmins;

        // Verify result.
        assertThrows(IllegalArgumentException.class, result, "Expected a list in which no administrator can be used in an XMPP address to be refused, not returned as an empty list.");
    }

    /**
     * Asserts that a database that holds no administrators yields an empty list.
     */
    @Test
    public void getAdminsReturnsEmptyListWhenDatabaseHoldsNoAdmins()
    {
        // Setup test fixture.
        JiveGlobals.setProperty("jdbcAdminProvider.getAdminsSQL", "SELECT username FROM externaladmins WHERE username = 'nobody'");
        final JDBCAdminProvider provider = new JDBCAdminProvider();

        // Execute system under test.
        final List<JID> result = provider.getAdmins();

        // Verify result.
        assertTrue(result.isEmpty(), "Expected an empty list when the database holds no administrators.");
    }
}
