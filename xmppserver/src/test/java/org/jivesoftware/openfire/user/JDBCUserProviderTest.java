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
package org.jivesoftware.openfire.user;

import org.jivesoftware.Fixtures;
import org.jivesoftware.util.JiveGlobals;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Unit tests that verify how {@link JDBCUserProvider} lists users that are stored in an external database that does
 * not hold escaped usernames.
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class JDBCUserProviderTest
{
    private static final String CONNECTION_STRING = "jdbc:hsqldb:mem:jdbcuserprovidertest;user=sa;password=";

    /**
     * Creates an in-memory database with a table of users, two of which have a username that cannot be used in an XMPP address.
     */
    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();

        try (final Connection con = DriverManager.getConnection(CONNECTION_STRING);
             final Statement stmt = con.createStatement())
        {
            stmt.execute("DROP TABLE externalusers IF EXISTS");
            stmt.execute("CREATE TABLE externalusers (username VARCHAR(64) NOT NULL)");

            // A username with a leading space cannot be escaped into the node part of an XMPP address. A username with a
            // tab can be escaped, but the result is still not a valid node part.
            stmt.execute("INSERT INTO externalusers (username) VALUES ('alice'), (' bob'), ('carol'), ('dan' || CHAR(9) || 'ny')");
        }
    }

    /**
     * Configures the provider to read the users from the in-memory database, as unescaped usernames.
     */
    @BeforeEach
    public void setUp()
    {
        JiveGlobals.setProperty("jdbcUserProvider.useConnectionProvider", "false");
        JiveGlobals.setProperty("jdbcProvider.driver", "org.hsqldb.jdbcDriver");
        JiveGlobals.setProperty("jdbcProvider.connectionString", CONNECTION_STRING);
        JiveGlobals.setProperty("jdbcUserProvider.allUsersSQL", "SELECT username FROM externalusers ORDER BY username");
        JiveGlobals.setProperty("jdbcUserProvider.userCountSQL", "SELECT COUNT(*) FROM externalusers");
        JiveGlobals.setProperty("jdbcUserProvider.isEscaped", "false");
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
     * Asserts that a username that cannot be used in an XMPP address is left out of the listing, and does not prevent
     * the other users from being listed.
     */
    @Test
    public void getUsernamesListsValidUsersWhenOneCannotBeEscaped()
    {
        // Setup test fixture.
        final JDBCUserProvider provider = new JDBCUserProvider();

        // Execute system under test.
        final Collection<String> result = provider.getUsernames();

        // Verify result.
        assertEquals(List.of("alice", "carol"), new ArrayList<>(result), "Expected exactly the users with a valid username to be listed.");
    }

    /**
     * Asserts that a username that can be escaped, but that is still not a valid node part of an XMPP address (here: one
     * that holds a tab), is left out of the listing.
     */
    @Test
    public void getUsernamesLeavesOutUsernameThatIsNotAValidNodeAfterEscaping()
    {
        // Setup test fixture.
        final JDBCUserProvider provider = new JDBCUserProvider();

        // Execute system under test.
        final Collection<String> result = provider.getUsernames();

        // Verify result.
        assertFalse(result.contains("dan\tny"), "Expected the username with a tab to be left out, as it is not a valid node part of an XMPP address.");
    }

    /**
     * Asserts that a username that cannot be used in an XMPP address is left out of a page of users, and does not
     * prevent the other users on that page from being listed.
     */
    @Test
    public void getUsersPageListsValidUsersWhenOneCannotBeEscaped()
    {
        // Setup test fixture.
        final JDBCUserProvider provider = new JDBCUserProvider();

        // Execute system under test.
        final Collection<User> result = provider.getUsers(0, 4);

        // Verify result.
        assertEquals(2, result.size(), "Expected the page to hold only the users with a valid username, leaving out both the one that cannot be escaped and the one that is not a valid node part after escaping.");
    }
}
