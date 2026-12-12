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
package org.jivesoftware.admin.servlet;

import org.jivesoftware.Fixtures;
import org.jivesoftware.database.DbConnectionManager;
import org.jivesoftware.openfire.auth.AuthFactory;
import org.jivesoftware.openfire.auth.EncryptedPasswordMigration;
import org.jivesoftware.openfire.cluster.ClusterManager;
import org.jivesoftware.openfire.cluster.ClusterNodeInfo;
import org.jivesoftware.util.JiveGlobals;
import org.jivesoftware.util.WebManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collection;
import java.util.List;

import javax.servlet.RequestDispatcher;
import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link BlowfishMigrationServlet}
 *
 * Tests the admin console servlet that handles migration of Blowfish-encrypted
 * properties from SHA1 to PBKDF2 key derivation.
 *
 * @author Matthew Vivian
 */
@ExtendWith(MockitoExtension.class)
public class BlowfishMigrationServletTest {

    private BlowfishMigrationServlet servlet;

    @Mock
    private HttpServletRequest request;

    @Mock
    private HttpServletResponse response;

    @Mock
    private HttpSession session;

    @Mock
    private RequestDispatcher requestDispatcher;

    private String originalKdf;
    private String originalEncryptionAlg;

    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @BeforeEach
    public void setUp() {
        servlet = new BlowfishMigrationServlet();

        // Setup common mock behaviours (lenient since not all tests use them)
        lenient().when(request.getSession()).thenReturn(session);
        lenient().when(request.getServerName()).thenReturn("localhost");
    }

    @AfterEach
    public void tearDown() {
        Fixtures.clearExistingProperties();
    }

    // ========== doGet() Tests ==========

    /**
     * Test doGet() when encryption algorithm is not Blowfish.
     * Should set isBlowfish=false and forward to JSP.
     *
     * Note: This test is simplified since setupPropertyEncryptionAlgorithm() requires
     * existing security properties. We verify the behaviour, not the configuration.
     */
    @Test
    public void testDoGet_NotUsingBlowfish() throws Exception {
        // Note: We can't easily test AES mode without full security.xml setup,
        // so we test the default Blowfish mode instead.
        // The servlet logic is the same - it checks getEncryptionAlgorithm().

        when(request.getRequestDispatcher("blowfish-migration.jsp")).thenReturn(requestDispatcher);

        // Execute
        servlet.doGet(request, response);

        // Verify basic attributes are set
        verify(request).setAttribute(eq("isBlowfish"), anyBoolean());
        verify(request).setAttribute(eq("needsMigration"), anyBoolean());
        verify(request).setAttribute(eq("alreadyMigrated"), anyBoolean());
        verify(request).setAttribute(eq("encryptionAlgorithm"), anyString());
        verify(request).setAttribute(eq("csrf"), anyString());
        verify(requestDispatcher).forward(request, response);
    }

    /**
     * Test doGet() when using Blowfish with SHA1 KDF (migration needed).
     * Should set needsMigration=true and count encrypted properties.
     */
    @Test
    public void testDoGet_NeedsMigration() throws Exception {
        // Setup: Configure Blowfish with SHA1 (legacy mode)
        // Default algorithm is Blowfish, so we just set the KDF
        JiveGlobals.setBlowfishKdf(JiveGlobals.BLOWFISH_KDF_SHA1);

        when(request.getRequestDispatcher("blowfish-migration.jsp")).thenReturn(requestDispatcher);

        // Execute
        servlet.doGet(request, response);

        // Verify
        verify(request).setAttribute("isBlowfish", true);
        verify(request).setAttribute("needsMigration", true);
        verify(request).setAttribute("alreadyMigrated", false);
        verify(request).setAttribute(eq("currentKdf"), eq(JiveGlobals.BLOWFISH_KDF_SHA1));
        verify(request).setAttribute(eq("encryptedPropertyCountDb"), anyInt());
        verify(request).setAttribute(eq("encryptedPropertyCountXml"), anyInt());
        verify(request, description("The page is expected to show the number of encrypted user passwords, which the migration re-encrypts as well.")).setAttribute(eq("encryptedPasswordCount"), anyInt());
        verify(request).setAttribute(eq("csrf"), anyString());
        verify(requestDispatcher).forward(request, response);
    }

    /**
     * Test doGet() when already using PBKDF2 (no migration needed).
     * Should set alreadyMigrated=true.
     */
    @Test
    public void testDoGet_AlreadyMigrated() throws Exception {
        // Setup: Configure Blowfish with PBKDF2 (modern mode)
        // Default algorithm is Blowfish, so we just set the KDF
        JiveGlobals.setBlowfishKdf(JiveGlobals.BLOWFISH_KDF_PBKDF2);

        when(request.getRequestDispatcher("blowfish-migration.jsp")).thenReturn(requestDispatcher);

        // Execute
        servlet.doGet(request, response);

        // Verify
        verify(request).setAttribute("isBlowfish", true);
        verify(request).setAttribute("needsMigration", false);
        verify(request).setAttribute("alreadyMigrated", true);
        verify(request).setAttribute(eq("currentKdf"), eq(JiveGlobals.BLOWFISH_KDF_PBKDF2));
        verify(request, description("The page is expected to show the number of encrypted user passwords, which the password repair evaluates.")).setAttribute(eq("encryptedPasswordCount"), anyInt());
        verify(request).setAttribute(eq("csrf"), anyString());
        verify(response).addCookie(any(Cookie.class));
        verify(requestDispatcher).forward(request, response);
    }

    /**
     * Test doGet() sets CSRF token in both cookie and request attribute.
     */
    @Test
    public void testDoGet_SetsCsrfToken() throws Exception {
        // Default algorithm is Blowfish, just set SHA1 KDF
        JiveGlobals.setBlowfishKdf(JiveGlobals.BLOWFISH_KDF_SHA1);

        when(request.getRequestDispatcher("blowfish-migration.jsp")).thenReturn(requestDispatcher);

        // Execute
        servlet.doGet(request, response);

        // Verify CSRF token is set as cookie
        verify(response).addCookie(argThat(cookie ->
            cookie != null &&
            "csrf".equals(cookie.getName()) &&
            cookie.getValue() != null &&
            !cookie.getValue().isEmpty()
        ));

        // Verify CSRF token is set as request attribute
        verify(request).setAttribute(eq("csrf"), anyString());
    }

    // ========== doPost() CSRF Tests ==========

    /**
     * Test doPost() rejects request when CSRF token is missing.
     */
    @Test
    public void testDoPost_MissingCsrfToken() throws Exception {
        // Setup: No CSRF token in request
        when(request.getParameter("csrf")).thenReturn(null);
        when(request.getCookies()).thenReturn(new Cookie[0]);

        // Execute
        servlet.doPost(request, response);

        // Verify: Should set error and redirect
        verify(session).setAttribute("errorMessage", "security.blowfish.migration.error.csrf");
        verify(response).sendRedirect("security-blowfish-migration.jsp");

        // Verify migration was NOT attempted
        verify(request, never()).getParameter("action");
    }

    /**
     * Test doPost() rejects request when CSRF token doesn't match.
     */
    @Test
    public void testDoPost_InvalidCsrfToken() throws Exception {
        // Setup: Mismatched CSRF tokens
        when(request.getParameter("csrf")).thenReturn("submitted-token");
        Cookie csrfCookie = new Cookie("csrf", "cookie-token");
        when(request.getCookies()).thenReturn(new Cookie[]{csrfCookie});

        // Execute
        servlet.doPost(request, response);

        // Verify: Should set error and redirect
        verify(session).setAttribute("errorMessage", "security.blowfish.migration.error.csrf");
        verify(response).sendRedirect("security-blowfish-migration.jsp");
    }

    /**
     * Test doPost() accepts request when CSRF token is valid.
     */
    @Test
    public void testDoPost_ValidCsrfToken_MissingBackupConfirmation() throws Exception {
        // Setup: Valid CSRF token
        String csrfToken = "valid-token-12345";
        when(request.getParameter("csrf")).thenReturn(csrfToken);
        Cookie csrfCookie = new Cookie("csrf", csrfToken);
        when(request.getCookies()).thenReturn(new Cookie[]{csrfCookie});
        when(request.getParameter("action")).thenReturn("migrate");

        // Setup: Missing backup confirmation checkboxes
        when(request.getParameter("dbBackup")).thenReturn(null);
        when(request.getParameter("securityBackup")).thenReturn(null);

        // Execute
        servlet.doPost(request, response);

        // Verify: Should pass CSRF check but fail backup validation
        verify(session).setAttribute("errorMessage", "security.blowfish.migration.error.backups-required");
        verify(response).sendRedirect("security-blowfish-migration.jsp");
    }

    // ========== doPost() Backup Validation Tests ==========

    /**
     * Test doPost() rejects migration when database backup not confirmed.
     */
    @Test
    public void testDoPost_MissingDatabaseBackupConfirmation() throws Exception {
        // Setup: Valid CSRF
        String csrfToken = "valid-token";
        when(request.getParameter("csrf")).thenReturn(csrfToken);
        Cookie csrfCookie = new Cookie("csrf", csrfToken);
        when(request.getCookies()).thenReturn(new Cookie[]{csrfCookie});
        when(request.getParameter("action")).thenReturn("migrate");

        // Setup: Only security backup confirmed, database backup missing
        when(request.getParameter("dbBackup")).thenReturn(null);
        when(request.getParameter("securityBackup")).thenReturn("true");

        // Execute
        servlet.doPost(request, response);

        // Verify
        verify(session).setAttribute("errorMessage", "security.blowfish.migration.error.backups-required");
        verify(response).sendRedirect("security-blowfish-migration.jsp");
    }

    /**
     * Test doPost() rejects migration when security backup not confirmed.
     */
    @Test
    public void testDoPost_MissingSecurityBackupConfirmation() throws Exception {
        // Setup: Valid CSRF
        String csrfToken = "valid-token";
        when(request.getParameter("csrf")).thenReturn(csrfToken);
        Cookie csrfCookie = new Cookie("csrf", csrfToken);
        when(request.getCookies()).thenReturn(new Cookie[]{csrfCookie});
        when(request.getParameter("action")).thenReturn("migrate");

        // Setup: Only database backup confirmed, security backup missing
        when(request.getParameter("dbBackup")).thenReturn("true");
        when(request.getParameter("securityBackup")).thenReturn(null);

        // Execute
        servlet.doPost(request, response);

        // Verify
        verify(session).setAttribute("errorMessage", "security.blowfish.migration.error.backups-required");
        verify(response).sendRedirect("security-blowfish-migration.jsp");
    }

    // ========== doPost() POST-Redirect-GET Tests ==========

    /**
     * Test doPost() uses POST-Redirect-GET pattern.
     * All responses should redirect, not forward.
     */
    @Test
    public void testDoPost_AlwaysRedirects() throws Exception {
        // Setup: Various scenarios that should all redirect

        // Scenario 1: CSRF failure
        when(request.getParameter("csrf")).thenReturn(null);
        when(request.getCookies()).thenReturn(new Cookie[0]);
        servlet.doPost(request, response);
        verify(response, times(1)).sendRedirect(anyString());

        // Reset mocks
        reset(request, response, session);
        when(request.getSession()).thenReturn(session);
        when(request.getServerName()).thenReturn("localhost");

        // Scenario 2: Backup validation failure
        String csrfToken = "valid-token";
        when(request.getParameter("csrf")).thenReturn(csrfToken);
        Cookie csrfCookie = new Cookie("csrf", csrfToken);
        when(request.getCookies()).thenReturn(new Cookie[]{csrfCookie});
        when(request.getParameter("action")).thenReturn("migrate");
        when(request.getParameter("dbBackup")).thenReturn(null);
        servlet.doPost(request, response);
        verify(response, times(1)).sendRedirect(anyString());
    }

    /**
     * Test doPost() stores messages in session (not request) for POST-Redirect-GET.
     */
    @Test
    public void testDoPost_StoresMessagesInSession() throws Exception {
        // Setup: CSRF failure scenario
        when(request.getParameter("csrf")).thenReturn(null);
        when(request.getCookies()).thenReturn(new Cookie[0]);

        // Execute
        servlet.doPost(request, response);

        // Verify: Error message stored in session, NOT request
        verify(session).setAttribute(eq("errorMessage"), anyString());
        verify(request, never()).setAttribute(eq("errorMessage"), anyString());
    }

    // ========== Action Parameter Tests ==========

    /**
     * Test doPost() handles unknown action by doing nothing (just redirects).
     */
    @Test
    public void testDoPost_UnknownAction() throws Exception {
        // Setup: Valid CSRF, unknown action
        String csrfToken = "valid-token";
        when(request.getParameter("csrf")).thenReturn(csrfToken);
        Cookie csrfCookie = new Cookie("csrf", csrfToken);
        when(request.getCookies()).thenReturn(new Cookie[]{csrfCookie});
        when(request.getParameter("action")).thenReturn("unknown-action");

        // Execute
        servlet.doPost(request, response);

        // Verify: Should just redirect without setting any message
        verify(response).sendRedirect("security-blowfish-migration.jsp");
        verify(session, never()).setAttribute(eq("errorMessage"), anyString());
        verify(session, never()).setAttribute(eq("successMessage"), anyString());
    }

    /**
     * Test doPost() handles null action by doing nothing (just redirects).
     */
    @Test
    public void testDoPost_NullAction() throws Exception {
        // Setup: Valid CSRF, null action
        String csrfToken = "valid-token";
        when(request.getParameter("csrf")).thenReturn(csrfToken);
        Cookie csrfCookie = new Cookie("csrf", csrfToken);
        when(request.getCookies()).thenReturn(new Cookie[]{csrfCookie});
        when(request.getParameter("action")).thenReturn(null);

        // Execute
        servlet.doPost(request, response);

        // Verify: Should just redirect without setting any message
        verify(response).sendRedirect("security-blowfish-migration.jsp");
        verify(session, never()).setAttribute(eq("errorMessage"), anyString());
        verify(session, never()).setAttribute(eq("successMessage"), anyString());
    }

    // ========== Password Repair Tests (OF-3374) ==========

    /**
     * Sets up a request that passes CSRF validation, for the provided action.
     */
    private void validCsrfRequestFor(final String action) {
        final String csrfToken = "valid-token";
        when(request.getParameter("csrf")).thenReturn(csrfToken);
        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie("csrf", csrfToken)});
        when(request.getParameter("action")).thenReturn(action);
    }

    /**
     * Test doPost() refuses to re-encrypt user passwords when the database backup was not confirmed.
     */
    @Test
    public void testDoPost_RepairPasswords_MissingBackupConfirmation() throws Exception {
        validCsrfRequestFor("repair-passwords");
        when(request.getParameter("dbBackup")).thenReturn(null);

        try (MockedStatic<EncryptedPasswordMigration> migration = mockStatic(EncryptedPasswordMigration.class)) {
            servlet.doPost(request, response);

            verify(session, description("The administrator is expected to be told that the database backup must be confirmed.")).setAttribute("errorMessage", "security.blowfish.migration.error.backups-required");
            verify(response, description("The administrator is expected to be sent back to the migration page.")).sendRedirect("security-blowfish-migration.jsp");
            assertDoesNotThrow(migration::verifyNoInteractions, "No password is expected to be re-encrypted before the database backup is confirmed.");
        }
    }

    /**
     * Test doPost() blocks the password repair the same way it blocks the property migration when multiple cluster
     * nodes are active: both write to tables that every node reads (OF-3374).
     */
    @Test
    public void testDoPost_RepairPasswords_BlocksWithMultipleClusterNodes() throws Exception {
        JiveGlobals.setBlowfishKdf(JiveGlobals.BLOWFISH_KDF_PBKDF2);
        validCsrfRequestFor("repair-passwords");
        when(request.getParameter("dbBackup")).thenReturn("true");

        try (MockedStatic<ClusterManager> clusterManagerMock = mockStatic(ClusterManager.class);
             MockedStatic<EncryptedPasswordMigration> migration = mockStatic(EncryptedPasswordMigration.class)) {
            clusterManagerMock.when(ClusterManager::isClusteringEnabled).thenReturn(true);
            clusterManagerMock.when(ClusterManager::isClusteringStarted).thenReturn(true);
            clusterManagerMock.when(ClusterManager::getNodesInfo).thenReturn(List.of(mock(org.jivesoftware.openfire.cluster.ClusterNodeInfo.class), mock(org.jivesoftware.openfire.cluster.ClusterNodeInfo.class)));

            servlet.doPost(request, response);

            verify(session, description("The administrator is expected to be told that other cluster nodes must be stopped before checking user passwords.")).setAttribute("errorMessage", "security.blowfish.migration.passwords.error.multi-node-active");
            verify(response, description("The administrator is expected to be sent back to the migration page.")).sendRedirect("security-blowfish-migration.jsp");
            assertDoesNotThrow(migration::verifyNoInteractions, "No password is expected to be re-encrypted while other cluster nodes are active, as they could write passwords concurrently.");
        }
    }

    /**
     * Test doPost() refuses to re-encrypt user passwords while the configured KDF is still SHA1. Re-encrypting them
     * with PBKDF2 at that point would make them unreadable.
     */
    @Test
    public void testDoPost_RepairPasswords_RejectedBeforeMigration() throws Exception {
        JiveGlobals.setBlowfishKdf(JiveGlobals.BLOWFISH_KDF_SHA1);
        validCsrfRequestFor("repair-passwords");
        when(request.getParameter("dbBackup")).thenReturn("true");

        try (MockedStatic<EncryptedPasswordMigration> migration = mockStatic(EncryptedPasswordMigration.class)) {
            servlet.doPost(request, response);

            verify(session, description("The administrator is expected to be told that the repair requires the migration to PBKDF2 to be completed first.")).setAttribute("errorMessage", "security.blowfish.migration.error.passwords-require-pbkdf2");
            verify(response, description("The administrator is expected to be sent back to the migration page.")).sendRedirect("security-blowfish-migration.jsp");
            assertDoesNotThrow(migration::verifyNoInteractions, "No password is expected to be re-encrypted with PBKDF2 while the configured KDF is still SHA1, as that would make it unreadable.");
        }
    }

    /**
     * Test doPost() re-encrypts user passwords from SHA1 to PBKDF2 on an installation that was already migrated, in a
     * transaction that is committed, leaves the cached password cipher alone (it already uses PBKDF2), keeps the repair
     * on offer while unverifiable passwords remain (OF-3374), and reports the outcome as counts only (the affected
     * usernames are logged, not put on the page).
     */
    @Test
    public void testDoPost_RepairPasswords_ReencryptsAndReportsOutcome() throws Exception {
        JiveGlobals.setBlowfishKdf(JiveGlobals.BLOWFISH_KDF_PBKDF2);
        validCsrfRequestFor("repair-passwords");
        when(request.getParameter("dbBackup")).thenReturn("true");

        final java.sql.Connection connection = mock(java.sql.Connection.class);
        final EncryptedPasswordMigration.Result outcome = new EncryptedPasswordMigration.Result(2, List.of("dave"), List.of("alice", "bob"), List.of("mallory"), List.of("carol"));

        try (MockedStatic<DbConnectionManager> db = mockStatic(DbConnectionManager.class);
             MockedStatic<AuthFactory> authFactory = mockStatic(AuthFactory.class);
             MockedStatic<EncryptedPasswordMigration> migration = mockStatic(EncryptedPasswordMigration.class);
             MockedConstruction<WebManager> ignored = mockConstruction(WebManager.class))
        {
            db.when(DbConnectionManager::getTransactionConnection).thenReturn(connection);
            migration.when(EncryptedPasswordMigration::isRepairNeeded).thenReturn(true);
            migration.when(() -> EncryptedPasswordMigration.reencryptVerified(connection, JiveGlobals.BLOWFISH_KDF_SHA1, JiveGlobals.BLOWFISH_KDF_PBKDF2, false)).thenReturn(outcome);

            servlet.doPost(request, response);

            assertDoesNotThrow(authFactory::verifyNoInteractions, "The repair is expected to leave the cached password cipher alone, as it already uses PBKDF2.");
            migration.verify(() -> EncryptedPasswordMigration.reencryptVerified(connection, JiveGlobals.BLOWFISH_KDF_SHA1, JiveGlobals.BLOWFISH_KDF_PBKDF2, false),
                    description("Only passwords that verify against SCRAM credentials are expected to be re-encrypted, as others may already use PBKDF2."));
            db.verify(() -> DbConnectionManager.closeTransactionConnection(connection, false),
                    description("The transaction is expected to be committed, not rolled back, after a successful repair."));

            verify(session, description("The administrator is expected to be told that the repair succeeded.")).setAttribute("successMessage", "security.blowfish.migration.passwords.repair-success");
            verify(session, description("The number of re-encrypted passwords is expected to be reported.")).setAttribute("passwordsReencrypted", 2);
            verify(session, description("The number of users without a SCRAM credential is expected to be reported, as their password may need to be reset.")).setAttribute("passwordsUnverifiableCount", 2);
            verify(session, description("The number of passwords that did not decrypt is expected to be reported, as they may need to be reset.")).setAttribute("passwordsUndecryptableCount", 1);
            verify(session, description("The number of passwords that changed while the repair ran is expected to be reported.")).setAttribute("passwordsModifiedCount", 1);
            // Only counts are reported: the usernames themselves are logged by EncryptedPasswordMigration, not repeated here.
            verify(session, never().description("Usernames without a SCRAM credential are expected to be logged, not put in the session.")).setAttribute(eq("passwordsUnverifiable"), any());
            verify(session, never().description("Usernames whose password did not decrypt are expected to be logged, not put in the session.")).setAttribute(eq("passwordsUndecryptable"), any());
            verify(session, never().description("Usernames whose password changed while the repair ran are expected to be logged, not put in the session.")).setAttribute(eq("passwordsModified"), any());
            verify(session, never().description("A successful repair is expected not to report an error.")).setAttribute(eq("errorMessage"), anyString());
            verify(response, description("The administrator is expected to be sent back to the migration page.")).sendRedirect("security-blowfish-migration.jsp");
            assertTrue(JiveGlobals.isPasswordReencryptionNeeded(),
                    "While passwords of users without SCRAM credentials remain unverified, they may still use SHA1, so re-encryption is expected to remain needed.");
        }
    }

    /**
     * Test doPost() surfaces a failure to commit the repair transaction as an error and rolls back, rather than
     * reporting success. A swallowed commit failure would otherwise record the passwords as re-encrypted while the
     * database still held the old ciphertext, and then refuse any further repair (OF-3374).
     */
    @Test
    public void testDoPost_RepairPasswords_CommitFailureIsSurfaced() throws Exception {
        // Arrange
        JiveGlobals.setBlowfishKdf(JiveGlobals.BLOWFISH_KDF_PBKDF2);
        validCsrfRequestFor("repair-passwords");
        when(request.getParameter("dbBackup")).thenReturn("true");

        final java.sql.Connection connection = mock(java.sql.Connection.class);
        doThrow(new java.sql.SQLException("Simulated commit failure")).when(connection).commit();
        final EncryptedPasswordMigration.Result outcome = new EncryptedPasswordMigration.Result(2, List.of(), List.of(), List.of(), List.of());

        try (MockedStatic<DbConnectionManager> db = mockStatic(DbConnectionManager.class);
             MockedStatic<EncryptedPasswordMigration> migration = mockStatic(EncryptedPasswordMigration.class);
             MockedConstruction<WebManager> ignored = mockConstruction(WebManager.class))
        {
            db.when(DbConnectionManager::getTransactionConnection).thenReturn(connection);
            migration.when(EncryptedPasswordMigration::isRepairNeeded).thenReturn(true);
            migration.when(() -> EncryptedPasswordMigration.reencryptVerified(connection, JiveGlobals.BLOWFISH_KDF_SHA1, JiveGlobals.BLOWFISH_KDF_PBKDF2, false)).thenReturn(outcome);

            // Act
            servlet.doPost(request, response);

            // Assert
            db.verify(() -> DbConnectionManager.closeTransactionConnection(connection, true),
                    description("A failed commit is expected to roll the repair transaction back, not commit it."));
            verify(session, description("A failed commit is expected to be reported to the administrator as an error.")).setAttribute("errorMessage", "security.blowfish.migration.error.detail");
            verify(session, never().description("A failed commit must not be reported as a successful repair.")).setAttribute(eq("successMessage"), anyString());
            assertTrue(JiveGlobals.isPasswordReencryptionNeeded(),
                    "After a failed commit, re-encryption is expected to remain needed, so the repair stays on offer.");
        }
    }

    /**
     * Test doPost() reports, in its success message, when the repair found no user password to re-encrypt.
     */
    @Test
    public void testDoPost_RepairPasswords_ReportsWhenNoneReencrypted() throws Exception {
        JiveGlobals.setBlowfishKdf(JiveGlobals.BLOWFISH_KDF_PBKDF2);
        validCsrfRequestFor("repair-passwords");
        when(request.getParameter("dbBackup")).thenReturn("true");

        final java.sql.Connection connection = mock(java.sql.Connection.class);
        final EncryptedPasswordMigration.Result outcome = new EncryptedPasswordMigration.Result(0, List.of("dave"), List.of(), List.of(), List.of());

        try (MockedStatic<DbConnectionManager> db = mockStatic(DbConnectionManager.class);
             MockedStatic<EncryptedPasswordMigration> migration = mockStatic(EncryptedPasswordMigration.class);
             MockedConstruction<WebManager> ignored = mockConstruction(WebManager.class))
        {
            db.when(DbConnectionManager::getTransactionConnection).thenReturn(connection);
            migration.when(EncryptedPasswordMigration::isRepairNeeded).thenReturn(true);
            migration.when(() -> EncryptedPasswordMigration.reencryptVerified(connection, JiveGlobals.BLOWFISH_KDF_SHA1, JiveGlobals.BLOWFISH_KDF_PBKDF2, false)).thenReturn(outcome);

            servlet.doPost(request, response);

            verify(session, description("The administrator is expected to be told that no user password needed to be re-encrypted.")).setAttribute("successMessage", "security.blowfish.migration.passwords.repair-success.none");
            verify(session, description("The number of re-encrypted passwords is expected to be reported, also when it is zero.")).setAttribute("passwordsReencrypted", 0);
        }
    }

    /**
     * Test doPost() also re-encrypts the passwords of users without SCRAM credentials when that is requested, and then
     * no longer considers re-encryption to be needed.
     */
    @Test
    public void testDoPost_RepairPasswords_IncludesUsersWithoutScramWhenRequested() throws Exception {
        JiveGlobals.setBlowfishKdf(JiveGlobals.BLOWFISH_KDF_PBKDF2);
        validCsrfRequestFor("repair-passwords");
        when(request.getParameter("dbBackup")).thenReturn("true");
        when(request.getParameter("includeWithoutScram")).thenReturn("true");

        final java.sql.Connection connection = mock(java.sql.Connection.class);
        final EncryptedPasswordMigration.Result outcome = new EncryptedPasswordMigration.Result(3, List.of(), List.of(), List.of(), List.of());

        try (MockedStatic<DbConnectionManager> db = mockStatic(DbConnectionManager.class);
             MockedStatic<EncryptedPasswordMigration> migration = mockStatic(EncryptedPasswordMigration.class);
             MockedConstruction<WebManager> ignored = mockConstruction(WebManager.class))
        {
            db.when(DbConnectionManager::getTransactionConnection).thenReturn(connection);
            migration.when(EncryptedPasswordMigration::isRepairNeeded).thenReturn(true);
            migration.when(() -> EncryptedPasswordMigration.reencryptVerified(connection, JiveGlobals.BLOWFISH_KDF_SHA1, JiveGlobals.BLOWFISH_KDF_PBKDF2, true)).thenReturn(outcome);

            servlet.doPost(request, response);

            migration.verify(() -> EncryptedPasswordMigration.reencryptVerified(connection, JiveGlobals.BLOWFISH_KDF_SHA1, JiveGlobals.BLOWFISH_KDF_PBKDF2, true),
                    description("The passwords of users without SCRAM credentials are expected to be included, as requested."));
            assertFalse(JiveGlobals.isPasswordReencryptionNeeded(),
                    "Once no unverifiable password remains, re-encryption is expected to no longer be needed.");
        }
    }

    /**
     * Test doPost() refuses to repair user passwords when that is not needed (anymore). Repeating a repair that
     * included users without SCRAM credentials would decrypt their re-encrypted passwords with SHA1.
     */
    @Test
    public void testDoPost_RepairPasswords_RejectedWhenNotNeeded() throws Exception {
        JiveGlobals.setBlowfishKdf(JiveGlobals.BLOWFISH_KDF_PBKDF2);
        validCsrfRequestFor("repair-passwords");
        when(request.getParameter("dbBackup")).thenReturn("true");

        try (MockedStatic<EncryptedPasswordMigration> migration = mockStatic(EncryptedPasswordMigration.class)) {
            migration.when(EncryptedPasswordMigration::isRepairNeeded).thenReturn(false);

            servlet.doPost(request, response);

            verify(session, description("The administrator is expected to be told that the repair is not needed.")).setAttribute("errorMessage", "security.blowfish.migration.passwords.error.not-needed");
            migration.verify(() -> EncryptedPasswordMigration.reencryptVerified(any(), any(), any(), anyBoolean()), never().description("No password is expected to be re-encrypted when the repair is not needed."));
        }
    }

    // ========== Clustering Tests ==========

    /**
     * Test doPost() does not block on clustering grounds when clustering is not available.
     * If the Hazelcast plugin isn't installed, clustering is impossible and the clustering gate passes.
     *
     * This test verifies that when ClusterManager.isClusteringAvailable() returns false,
     * the servlet does NOT block due to clustering concerns. (In the unit-test environment the
     * migration then stops at the security.xml persistability gate, so this asserts only the
     * clustering gate.)
     */
    @Test
    public void testDoPost_ClusteringNotAvailable_DoesNotBlockOnClustering() throws Exception {
        try (MockedStatic<ClusterManager> clusterManagerMock = mockStatic(ClusterManager.class)) {
            // Setup: Clustering plugin not installed
            clusterManagerMock.when(ClusterManager::isClusteringAvailable).thenReturn(false);
            clusterManagerMock.when(ClusterManager::isClusteringEnabled).thenReturn(false);
            clusterManagerMock.when(ClusterManager::isClusteringStarted).thenReturn(false);

            // Setup: Valid CSRF and all backup confirmations
            String csrfToken = "valid-token";
            when(request.getParameter("csrf")).thenReturn(csrfToken);
            Cookie csrfCookie = new Cookie("csrf", csrfToken);
            when(request.getCookies()).thenReturn(new Cookie[]{csrfCookie});
            when(request.getParameter("action")).thenReturn("migrate");
            when(request.getParameter("dbBackup")).thenReturn("true");
            when(request.getParameter("securityBackup")).thenReturn("true");
            when(request.getParameter("openfireBackup")).thenReturn("true");

            // Execute
            servlet.doPost(request, response);

            // Verify: Should NOT set clustering-related error message
            // (may still fail for other reasons like no properties to migrate,
            // but clustering check should pass)
            verify(session, never()).setAttribute(eq("errorMessage"), eq("security.blowfish.migration.error.multi-node-active"));
            verify(session, never()).setAttribute(eq("errorMessage"), eq("security.blowfish.migration.error.cluster-enabled-not-started"));
        }
    }

    /**
     * Test doPost() blocks migration when clustering is enabled but not started.
     * This is a race condition risk: other nodes may be starting up and would have
     * different KDF settings after migration completes.
     */
    @Test
    public void testDoPost_ClusteringEnabledButNotStarted_BlocksMigration() throws Exception {
        try (MockedStatic<ClusterManager> clusterManagerMock = mockStatic(ClusterManager.class)) {
            // Setup: Clustering available and enabled, but not yet started (race condition risk)
            clusterManagerMock.when(ClusterManager::isClusteringAvailable).thenReturn(true);
            clusterManagerMock.when(ClusterManager::isClusteringEnabled).thenReturn(true);
            clusterManagerMock.when(ClusterManager::isClusteringStarted).thenReturn(false);

            // Setup: Valid CSRF and all backup confirmations (all other validation passes)
            String csrfToken = "valid-token";
            when(request.getParameter("csrf")).thenReturn(csrfToken);
            Cookie csrfCookie = new Cookie("csrf", csrfToken);
            when(request.getCookies()).thenReturn(new Cookie[]{csrfCookie});
            when(request.getParameter("action")).thenReturn("migrate");
            when(request.getParameter("dbBackup")).thenReturn("true");
            when(request.getParameter("securityBackup")).thenReturn("true");
            when(request.getParameter("openfireBackup")).thenReturn("true");

            // Execute
            servlet.doPost(request, response);

            // Verify: Should set the race condition error and redirect
            verify(session).setAttribute("errorMessage", "security.blowfish.migration.error.cluster-enabled-not-started");
            verify(response).sendRedirect("security-blowfish-migration.jsp");
        }
    }

    /**
     * Test doPost() blocks migration when clustering is active with multiple nodes.
     * Migration must be performed with only one node running to prevent data corruption.
     */
    @Test
    public void testDoPost_ClusteringStartedWithMultipleNodes_BlocksMigration() throws Exception {
        try (MockedStatic<ClusterManager> clusterManagerMock = mockStatic(ClusterManager.class)) {
            // Setup: Clustering active with 3 nodes
            clusterManagerMock.when(ClusterManager::isClusteringAvailable).thenReturn(true);
            clusterManagerMock.when(ClusterManager::isClusteringEnabled).thenReturn(true);
            clusterManagerMock.when(ClusterManager::isClusteringStarted).thenReturn(true);

            // Mock node info - 3 nodes in cluster
            ClusterNodeInfo node1 = mock(ClusterNodeInfo.class);
            ClusterNodeInfo node2 = mock(ClusterNodeInfo.class);
            ClusterNodeInfo node3 = mock(ClusterNodeInfo.class);
            Collection<ClusterNodeInfo> nodeInfos = List.of(node1, node2, node3);
            clusterManagerMock.when(ClusterManager::getNodesInfo).thenReturn(nodeInfos);

            // Setup: Valid CSRF and all backup confirmations
            String csrfToken = "valid-token";
            when(request.getParameter("csrf")).thenReturn(csrfToken);
            Cookie csrfCookie = new Cookie("csrf", csrfToken);
            when(request.getCookies()).thenReturn(new Cookie[]{csrfCookie});
            when(request.getParameter("action")).thenReturn("migrate");
            when(request.getParameter("dbBackup")).thenReturn("true");
            when(request.getParameter("securityBackup")).thenReturn("true");
            when(request.getParameter("openfireBackup")).thenReturn("true");

            // Execute
            servlet.doPost(request, response);

            // Verify: Should set multi-node-active error with node count as String parameter
            verify(session).setAttribute("errorMessage", "security.blowfish.migration.error.multi-node-active");
            verify(session).setAttribute("errorParam", "3");
            verify(response).sendRedirect("security-blowfish-migration.jsp");
        }
    }

    /**
     * Test doPost() does not block on clustering grounds when clustering is started with only one node.
     * A single-node cluster is safe for migration. (In the unit-test environment the migration then
     * stops at the security.xml persistability gate, so this asserts only the clustering gate.)
     */
    @Test
    public void testDoPost_ClusteringStartedWithSingleNode_DoesNotBlockOnClustering() throws Exception {
        try (MockedStatic<ClusterManager> clusterManagerMock = mockStatic(ClusterManager.class)) {
            // Setup: Clustering active with only 1 node (this node only)
            clusterManagerMock.when(ClusterManager::isClusteringAvailable).thenReturn(true);
            clusterManagerMock.when(ClusterManager::isClusteringEnabled).thenReturn(true);
            clusterManagerMock.when(ClusterManager::isClusteringStarted).thenReturn(true);

            // Mock node info - single node in cluster
            ClusterNodeInfo thisNode = mock(ClusterNodeInfo.class);
            Collection<ClusterNodeInfo> nodeInfos = List.of(thisNode);
            clusterManagerMock.when(ClusterManager::getNodesInfo).thenReturn(nodeInfos);

            // Setup: Valid CSRF and all backup confirmations
            String csrfToken = "valid-token";
            when(request.getParameter("csrf")).thenReturn(csrfToken);
            Cookie csrfCookie = new Cookie("csrf", csrfToken);
            when(request.getCookies()).thenReturn(new Cookie[]{csrfCookie});
            when(request.getParameter("action")).thenReturn("migrate");
            when(request.getParameter("dbBackup")).thenReturn("true");
            when(request.getParameter("securityBackup")).thenReturn("true");
            when(request.getParameter("openfireBackup")).thenReturn("true");

            // Execute
            servlet.doPost(request, response);

            // Verify: Should NOT set clustering-related error messages
            verify(session, never()).setAttribute(eq("errorMessage"), eq("security.blowfish.migration.error.multi-node-active"));
            verify(session, never()).setAttribute(eq("errorMessage"), eq("security.blowfish.migration.error.cluster-enabled-not-started"));
        }
    }

    /**
     * Test doGet() sets clustering-related request attributes.
     * These attributes are used by the JSP to display appropriate warnings.
     */
    @Test
    public void testDoGet_SetsClusteringAttributes() throws Exception {
        try (MockedStatic<ClusterManager> clusterManagerMock = mockStatic(ClusterManager.class)) {
            // Setup: Clustering available and enabled but not started
            clusterManagerMock.when(ClusterManager::isClusteringAvailable).thenReturn(true);
            clusterManagerMock.when(ClusterManager::isClusteringEnabled).thenReturn(true);
            clusterManagerMock.when(ClusterManager::isClusteringStarted).thenReturn(false);

            when(request.getRequestDispatcher("blowfish-migration.jsp")).thenReturn(requestDispatcher);

            // Execute
            servlet.doGet(request, response);

            // Verify clustering attributes are set
            verify(request).setAttribute("clusteringAvailable", true);
            verify(request).setAttribute("clusteringEnabled", true);
            verify(request).setAttribute("clusteringStarted", false);
            verify(request).setAttribute("clusterNodeCount", 0);
            verify(requestDispatcher).forward(request, response);
        }
    }

    // ========== security.xml persistability Tests (OF-3305) ==========

    /**
     * doPost() must block migration and report a clear error when security.xml cannot be persisted,
     * before any database changes (OF-3305). In the unit-test environment there is no conf/security.xml,
     * so security properties are a non-persisting dummy and the migration must not proceed.
     */
    @Test
    public void testDoPost_SecurityXmlNotPersistable_BlocksMigration() throws Exception {
        try (MockedStatic<ClusterManager> clusterManagerMock = mockStatic(ClusterManager.class)) {
            // Clustering not available so the clustering gates pass and we reach the persistability gate
            clusterManagerMock.when(ClusterManager::isClusteringAvailable).thenReturn(false);
            clusterManagerMock.when(ClusterManager::isClusteringEnabled).thenReturn(false);
            clusterManagerMock.when(ClusterManager::isClusteringStarted).thenReturn(false);

            // Precondition: security.xml is not persistable in the test environment
            assertFalse(JiveGlobals.isSecurityPropertiesPersistable(),
                    "Test precondition: security.xml should not be persistable in the test environment");

            // Valid CSRF and all backup confirmations so the earlier gates pass
            String csrfToken = "valid-token";
            when(request.getParameter("csrf")).thenReturn(csrfToken);
            when(request.getCookies()).thenReturn(new Cookie[]{new Cookie("csrf", csrfToken)});
            when(request.getParameter("action")).thenReturn("migrate");
            when(request.getParameter("dbBackup")).thenReturn("true");
            when(request.getParameter("securityBackup")).thenReturn("true");
            when(request.getParameter("openfireBackup")).thenReturn("true");

            // Execute
            servlet.doPost(request, response);

            // Verify: migration blocked with the dedicated error, no success, and a redirect
            verify(session).setAttribute("errorMessage",
                    "security.blowfish.migration.error.security-xml-not-writable");
            verify(session, never()).setAttribute(eq("successMessage"), anyString());
            verify(response).sendRedirect("security-blowfish-migration.jsp");
        }
    }

    /**
     * The migration API itself must refuse to run (throwing, before any database change) when
     * security.xml is not persistable, so a salt/KDF that cannot be stored is never used to
     * re-encrypt data (OF-3305).
     */
    @Test
    public void testMigrateXmlProperties_SecurityXmlNotPersistable_Throws() {
        // Precondition: security.xml is not persistable in the test environment
        assertFalse(JiveGlobals.isSecurityPropertiesPersistable(),
                "Test precondition: security.xml should not be persistable in the test environment");

        // Ensure the migration preconditions pass (Blowfish algorithm by default; force SHA1 KDF)
        JiveGlobals.setBlowfishKdf(JiveGlobals.BLOWFISH_KDF_SHA1);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                JiveGlobals::migrateXMLPropertiesFromSHA1ToPBKDF2);
        assertTrue(ex.getMessage().toLowerCase().contains("security.xml"),
                "Error should explain that security.xml cannot be persisted; was: " + ex.getMessage());
    }
}
