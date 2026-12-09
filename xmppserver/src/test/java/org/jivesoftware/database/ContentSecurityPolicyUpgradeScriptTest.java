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
package org.jivesoftware.database;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Runs the HSQLDB script of database upgrade 42, which deletes a stored copy of the admin console's previous default
 * Content Security Policy, against an in-memory database.
 *
 * @author Matthew Vivian
 */
public class ContentSecurityPolicyUpgradeScriptTest
{
    private static final Path UPGRADE_SCRIPT = Paths.get("..", "distribution", "src", "database", "upgrade", "42", "openfire_hsqldb.sql");

    private static final String ADMIN_CONSOLE_KEY = "adminConsole.CSP.responsevalue";
    private static final String HTTP_BIND_KEY = "httpbind.CSP.responsevalue";

    /**
     * The default of adminConsole.CSP.responsevalue from 4.8.0 until frame-ancestors was added to it.
     */
    private static final String PREVIOUS_DEFAULT = "default-src 'self'; style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline' 'unsafe-eval'; base-uri 'self'; form-action 'self'; img-src 'self' igniterealtime.org;";

    private Connection con;

    @BeforeEach
    public void setUp() throws Exception
    {
        con = DriverManager.getConnection("jdbc:hsqldb:mem:" + UUID.randomUUID(), "SA", "");
        try (Statement stmt = con.createStatement()) {
            stmt.execute("CREATE TABLE ofProperty (name VARCHAR(100) NOT NULL, propValue VARCHAR(4000) NOT NULL, encrypted INTEGER, iv CHAR(24), CONSTRAINT ofProperty_pk PRIMARY KEY (name))");
            stmt.execute("CREATE TABLE ofVersion (name VARCHAR(50) NOT NULL, version INTEGER NOT NULL, CONSTRAINT ofVersion_pk PRIMARY KEY (name))");
            stmt.execute("INSERT INTO ofVersion (name, version) VALUES ('openfire', 41)");
        }
    }

    @AfterEach
    public void tearDown() throws Exception
    {
        try (Statement stmt = con.createStatement()) {
            stmt.execute("SHUTDOWN");
        }
        con.close();
    }

    /**
     * Verifies that a stored value that is an exact copy of the previous default is deleted, so that the current
     * default applies, and that the schema version is raised.
     */
    @Test
    public void testDeletesStoredPreviousDefault() throws Exception
    {
        // Setup test fixture.
        storeProperty(ADMIN_CONSOLE_KEY, PREVIOUS_DEFAULT);

        // Execute system under test.
        runUpgrade();

        // Verify results.
        assertNull(readProperty(ADMIN_CONSOLE_KEY), "a stored copy of the previous default must be deleted");
        assertEquals(42, readVersion(), "the upgrade must raise the schema version to 42");
    }

    /**
     * Verifies that a customised policy is kept.
     */
    @Test
    public void testKeepsCustomisedPolicy() throws Exception
    {
        // Setup test fixture.
        final String customised = "default-src 'self'; frame-ancestors https://portal.example.org;";
        storeProperty(ADMIN_CONSOLE_KEY, customised);

        // Execute system under test.
        runUpgrade();

        // Verify results.
        assertEquals(customised, readProperty(ADMIN_CONSOLE_KEY), "a customised policy must be kept");
    }

    /**
     * Verifies that a policy that differs from the previous default by one directive is kept, as only an exact copy
     * can have come from saving the page without editing.
     */
    @Test
    public void testKeepsPolicyThatIsNotAnExactCopy() throws Exception
    {
        // Setup test fixture.
        final String edited = PREVIOUS_DEFAULT + " object-src 'none';";
        storeProperty(ADMIN_CONSOLE_KEY, edited);

        // Execute system under test.
        runUpgrade();

        // Verify results.
        assertEquals(edited, readProperty(ADMIN_CONSOLE_KEY), "a policy that is not an exact copy of the previous default must be kept");
    }

    /**
     * Verifies that a policy that differs from the previous default only by a trailing space is kept. Several databases
     * ignore trailing spaces when they compare strings, so the script must also compare the lengths.
     */
    @Test
    public void testKeepsPolicyThatDiffersOnlyByTrailingSpace() throws Exception
    {
        // Setup test fixture.
        final String withTrailingSpace = PREVIOUS_DEFAULT + " ";
        storeProperty(ADMIN_CONSOLE_KEY, withTrailingSpace);

        // Execute system under test.
        runUpgrade();

        // Verify results.
        assertEquals(withTrailingSpace, readProperty(ADMIN_CONSOLE_KEY), "a policy that differs from the previous default by a trailing space must be kept");
    }

    /**
     * Verifies that the same value stored under another property is kept, as only the admin console's policy is
     * affected.
     */
    @Test
    public void testKeepsSameValueUnderOtherProperty() throws Exception
    {
        // Setup test fixture.
        storeProperty(HTTP_BIND_KEY, PREVIOUS_DEFAULT);

        // Execute system under test.
        runUpgrade();

        // Verify results.
        assertEquals(PREVIOUS_DEFAULT, readProperty(HTTP_BIND_KEY), "a property other than the admin console's policy must be kept");
    }

    private void runUpgrade() throws Exception
    {
        try (InputStream script = Files.newInputStream(UPGRADE_SCRIPT)) {
            SchemaManager.executeSQLScript(con, script, false);
        }
    }

    private void storeProperty(final String name, final String value) throws Exception
    {
        try (PreparedStatement pstmt = con.prepareStatement("INSERT INTO ofProperty (name, propValue) VALUES (?, ?)")) {
            pstmt.setString(1, name);
            pstmt.setString(2, value);
            pstmt.executeUpdate();
        }
    }

    private String readProperty(final String name) throws Exception
    {
        try (PreparedStatement pstmt = con.prepareStatement("SELECT propValue FROM ofProperty WHERE name = ?")) {
            pstmt.setString(1, name);
            try (ResultSet rs = pstmt.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private int readVersion() throws Exception
    {
        try (Statement stmt = con.createStatement(); ResultSet rs = stmt.executeQuery("SELECT version FROM ofVersion WHERE name = 'openfire'")) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
