/*
 * Copyright (C) 2004-2008 Jive Software, 2016-2026 Ignite Realtime Foundation. All rights reserved.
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

package org.jivesoftware.openfire.auth;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.function.IntSupplier;
import java.util.stream.Collectors;

import javax.annotation.Nonnull;
import javax.security.sasl.SaslException;
import javax.xml.bind.DatatypeConverter;

import com.google.common.annotations.VisibleForTesting;
import org.jivesoftware.database.DbConnectionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.sasl.ScramSha1SaslServer;
import org.jivesoftware.openfire.sasl.ScramSha256SaslServer;
import org.jivesoftware.openfire.sasl.ScramSha512SaslServer;
import org.jivesoftware.openfire.user.UserNotFoundException;
import org.jivesoftware.util.JiveGlobals;
import org.jivesoftware.util.SystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Default AuthProvider implementation. It authenticates against the {@code ofUser}
 * database table and supports plain text and digest authentication.
 *
 * Because each call to authenticate() makes a database connection, the
 * results of authentication should be cached whenever possible.
 *
 * @author Matt Tucker
 */
public class DefaultAuthProvider implements AuthProvider {

    /**
     * How long the set of universally-held SCRAM mechanisms is cached before it is determined again.
     *
     * The determination scans the user table, so it is not something to do per session. It is invalidated when a
     * password is stored, which is the operation that can complete a user's set of credentials. This duration bounds
     * how long a change made by any other means (notably the creation or removal of a user) goes unnoticed.
     */
    public static final SystemProperty<Duration> UNIVERSAL_SCRAM_MECHANISMS_CACHE_DURATION = SystemProperty.Builder.ofType(Duration.class)
        .setKey("provider.auth.scram.universal-mechanisms.cache-duration")
        .setChronoUnit(ChronoUnit.MINUTES)
        .setDefaultValue(Duration.ofMinutes(30))
        .setDynamic(true)
        .build();

    /**
     * Describes a SCRAM mechanism for credential derivation: its storage name, JCA algorithm names, and iteration-count source.
     */
    private record ScramMechanism(String mechanismName, String hmacAlgorithm, String digestAlgorithm, IntSupplier iterationCount) {}

    /**
     * The mechanisms that were determined to be held by every user, and the moment at which that determination goes
     * stale. Both are held in one value so that a reader cannot observe a set together with an unrelated expiry.
     */
    private record UniversalScramMechanisms(@Nonnull Instant expiry, @Nonnull Set<String> mechanisms) {}

    /**
     * The most recent determination of which mechanisms every user holds, or null when none is current.
     */
    private static volatile UniversalScramMechanisms universalScramMechanisms;

    /**
     * Incremented on every invalidation, so that a determination that was already in progress can detect that its
     * result is stale and refrain from publishing it.
     */
    private static final AtomicLong universalScramMechanismsGeneration = new AtomicLong();

    /**
     * Mechanisms supported by this AuthProvider implementation (not necessarily supported at runtime, or by other parts of Openfire).
     */
    private static final List<ScramMechanism> SCRAM_MECHANISMS = List.of(
        new ScramMechanism(ScramSha1SaslServer.MECHANISM_NAME,   ScramSha1SaslServer.HMAC_ALGORITHM_NAME,   ScramSha1SaslServer.DIGEST_ALGORITHM_NAME,   ScramSha1SaslServer.ITERATION_COUNT::getValue),
        new ScramMechanism(ScramSha256SaslServer.MECHANISM_NAME, ScramSha256SaslServer.HMAC_ALGORITHM_NAME, ScramSha256SaslServer.DIGEST_ALGORITHM_NAME, ScramSha256SaslServer.ITERATION_COUNT::getValue),
        new ScramMechanism(ScramSha512SaslServer.MECHANISM_NAME, ScramSha512SaslServer.HMAC_ALGORITHM_NAME, ScramSha512SaslServer.DIGEST_ALGORITHM_NAME, ScramSha512SaslServer.ITERATION_COUNT::getValue)
    );

    /**
     * Convenience set of all names from SCRAM_MECHANISMS.
     */
    private static final Set<String> SCRAM_MECHANISM_NAMES = SCRAM_MECHANISMS.stream().map(ScramMechanism::mechanismName).collect(Collectors.toUnmodifiableSet());

    /**
     * The length of the salt used to generate salted passwords.
     */
    public static final int SALT_LENGTH = 24;

    private static final Logger Log = LoggerFactory.getLogger(DefaultAuthProvider.class);

    private static final String LOAD_PASSWORD =
        "SELECT plainPassword,encryptedPassword FROM ofUser WHERE username=?";
    private static final String LOAD_PASSWORD_AND_SCRAM =
        "SELECT u.plainPassword, u.encryptedPassword, s.mechanism, s.iterations, s.salt, s.storedKey, s.serverKey " +
        "FROM ofUser u LEFT JOIN ofUserScram s ON u.username = s.username " +
        "WHERE u.username = ?";
    private static final String UPDATE_PASSWORD =
        "UPDATE ofUser SET plainPassword=?, encryptedPassword=? WHERE username=?";
    private static final String LOAD_SCRAM_MECHANISMS =
        "SELECT mechanism FROM ofUserScram WHERE username=?";
    private static final String LOAD_SCRAM_CREDENTIAL =
        "SELECT iterations,salt,storedKey,serverKey FROM ofUserScram WHERE username=? AND mechanism=?";
    private static final String UPDATE_SCRAM_CREDENTIAL =
        "UPDATE ofUserScram SET iterations=?, salt=?, storedKey=?, serverKey=? WHERE username=? AND mechanism=?";
    private static final String INSERT_SCRAM_CREDENTIAL =
        "INSERT INTO ofUserScram (username, mechanism, iterations, salt, storedKey, serverKey) VALUES (?, ?, ?, ?, ?, ?)";
    private static final String DELETE_SCRAM_CREDENTIAL =
        "DELETE FROM ofUserScram WHERE username=? AND mechanism=?";
    private static final String LOAD_PASSWORD_AND_SCRAM_MECHANISMS =
        "SELECT u.plainPassword, u.encryptedPassword, s.mechanism FROM ofUser u LEFT JOIN ofUserScram s ON u.username = s.username AND s.salt IS NOT NULL AND s.iterations > 0 AND s.storedKey IS NOT NULL AND s.serverKey IS NOT NULL WHERE u.username = ?";
    private static final String COUNT_USERS =
        "SELECT COUNT(*) FROM ofUser";
    private static final String COUNT_USERS_PER_SCRAM_MECHANISM =
        "SELECT s.mechanism, COUNT(DISTINCT s.username) FROM ofUserScram s JOIN ofUser u ON s.username = u.username WHERE s.salt IS NOT NULL AND s.iterations > 0 AND s.storedKey IS NOT NULL AND s.serverKey IS NOT NULL GROUP BY s.mechanism";

    private static final SecureRandom random = new SecureRandom();

    /**
     * Constructs a new DefaultAuthProvider.
     */
    public DefaultAuthProvider() {

    }

    private class UserInfo {
        String plainText;
        String encrypted;
    }

    private UserInfo getUserInfo(String username) throws UnsupportedOperationException, UserNotFoundException {
        // Keep the password cipher from being replaced between reading the stored password and decrypting it, or
        // storing credentials derived from it (OF-3374).
        final Lock cipherLock = AuthFactory.getPasswordCipherUseLock();
        cipherLock.lock();
        try {
            return getUserInfo(username, false);
        } finally {
            cipherLock.unlock();
        }
    }

    private UserInfo getUserInfo(String username, boolean recurse) throws UnsupportedOperationException, UserNotFoundException {
        if (!isScramSupported()) {
            // Reject the operation since the provider does not support SCRAM
            throw new UnsupportedOperationException();
        }
        // Determined before reading the stored password: a repair that runs meanwhile only records that passwords are
        // re-encrypted after committing them, so the password read afterwards is then known to use the configured KDF.
        final boolean reencryptionNeeded = JiveGlobals.isPasswordReencryptionNeeded();
        Connection con = null;
        PreparedStatement pstmt = null;
        ResultSet rs = null;
        try {
            con = DbConnectionManager.getConnection();
            pstmt = con.prepareStatement(LOAD_PASSWORD);
            pstmt.setString(1, username);
            rs = pstmt.executeQuery();
            if (!rs.next()) {
                throw new UserNotFoundException(username);
            }
            UserInfo userInfo = new UserInfo();
            userInfo.plainText = rs.getString(1);
            userInfo.encrypted = rs.getString(2);
            boolean decrypted = false;
            if (userInfo.encrypted != null) {
                try {
                    userInfo.plainText = AuthFactory.decryptPassword(userInfo.encrypted);
                    decrypted = true;
                }
                catch (UnsupportedOperationException uoe) {
                    // Ignore and return plain password instead.
                }
            }
            if (!recurse) {
                if (userInfo.plainText != null) {
                    // Regenerate SCRAM credentials from the plaintext when a supported mechanism's row is missing
                    // (e.g. a legacy user predating SCRAM-SHA-256). Note (OF-3322): setPassword() deletes but does not
                    // update credentials for any mechanism it recognizes, but whose derivation fails. A mechanism that
                    // can never be derived here (but _is_ supported by this class) would trigger this on every login.
                    // This is bounded by 'recurse' (no infinite loop) and accepted as a per-login cost since derivation
                    // failure for a JVM-standard mechanism isn't expected.
                    boolean scramOnly = JiveGlobals.getBooleanProperty("user.scramHashedPasswordOnly");
                    if ((scramOnly || hasIncompleteSetOfScramCredentials(username))
                        && (!decrypted || isDecryptedPasswordTrustworthy(username, userInfo.plainText, reencryptionNeeded)))
                    {
                        // If we have a password here, but we're meant to be scramOnly, we should reset it.
                        setPassword(username, userInfo.plainText);
                        // RECURSE
                        return getUserInfo(username, true);
                    }
                }
            }
            // Good to go.
            return userInfo;
        }
        catch (SQLException sqle) {
            Log.error("User SQL failure:", sqle);
            throw new UserNotFoundException(sqle);
        }
        finally {
            DbConnectionManager.closeConnection(rs, pstmt, con);
        }
    }

    /**
     * Determines whether a decrypted password can be trusted to derive credentials from. A password that is still
     * encrypted with SHA1 decrypts to a wrong value rather than failing (OF-3374); deriving credentials from that would
     * replace every credential of the user.
     *
     * It is trusted if it matches a SCRAM credential of the user or, if the user has none, if no stored password is
     * expected to still use SHA1.
     *
     * @param username           the user
     * @param decrypted          the decrypted password of the user
     * @param reencryptionNeeded {@link JiveGlobals#isPasswordReencryptionNeeded()}, as it was before the stored password was read
     * @return true if credentials can safely be derived from the decrypted password
     */
    private boolean isDecryptedPasswordTrustworthy(@Nonnull final String username, @Nonnull final String decrypted, final boolean reencryptionNeeded)
    {
        final List<ScramCredentialData> credentials;
        Connection con = null;
        try {
            con = DbConnectionManager.getConnection();
            credentials = EncryptedPasswordMigration.loadScramCredentials(con, username);
        } catch (SQLException e) {
            Log.warn("Unable to load the SCRAM credentials of user '{}' to verify their decrypted password. No credentials are derived from it.", username, e);
            return false;
        } finally {
            DbConnectionManager.closeConnection(con);
        }

        final boolean trustworthy = credentials.isEmpty()
            ? !reencryptionNeeded
            : matchesAnyScramCredential(username, decrypted, credentials);
        if (!trustworthy) {
            Log.info("The stored password of user '{}' cannot be verified to decrypt correctly, so no credentials are derived from it. It may still be encrypted using a superseded key derivation function (OF-3374).", username);
        }
        return trustworthy;
    }

    /**
     * Determines whether this user is missing a credential for any SCRAM mechanism supported by this implementation.
     *
     * @param username the user identifier
     * @return true if at least one supported mechanism has no stored credential for this user; false if all are present
     */
    @VisibleForTesting
    boolean hasIncompleteSetOfScramCredentials(String username)
    {
        final Set<String> storedScramMechanisms;
        try {
            storedScramMechanisms = loadStoredScramMechanisms(username);
        } catch (SQLException e) {
            Log.warn("Unable to determine which SCRAM credentials are available for user '{}' due to a database error.", username, e);
            return false; // treat as "not known to be missing" so a DB hiccup doesn't force a regeneration storm
        }

        return !storedScramMechanisms.containsAll(SCRAM_MECHANISM_NAMES);
    }

    @Override
    @Deprecated(forRemoval = true) // Remove in or after Openfire 5.3.0
    public String getSalt(String username) throws UserNotFoundException {
        return getScramCredential(username, ScramSha1SaslServer.MECHANISM_NAME).salt;
    }

    @Override
    @Deprecated(forRemoval = true) // Remove in or after Openfire 5.3.0
    public int getIterations(String username) throws UserNotFoundException {
        return getScramCredential(username, ScramSha1SaslServer.MECHANISM_NAME).iterations;
    }

    @Override
    @Deprecated(forRemoval = true) // Remove in or after Openfire 5.3.0
    public String getStoredKey(String username) throws UserNotFoundException {
        return getScramCredential(username, ScramSha1SaslServer.MECHANISM_NAME).storedKey;
    }

    @Override
    @Deprecated(forRemoval = true) // Remove in or after Openfire 5.3.0
    public String getServerKey(String username) throws UserNotFoundException {
        return getScramCredential(username, ScramSha1SaslServer.MECHANISM_NAME).serverKey;
    }

    /**
     * Returns SCRAM credentials for a user and mechanism.
     *
     * When SCRAM credentials are missing but a plaintext (or decryptable) password is available, the credentials are
     * regenerated (preserving the historical behavior of this provider).
     */
    @Override
    public ScramCredentialData getScramCredential(final String username, final String mechanism) throws UnsupportedOperationException, UserNotFoundException
    {
        final String normalizedMechanism = ScramCredentialData.normalizeMechanismName(mechanism);
        if (!SCRAM_MECHANISM_NAMES.contains(normalizedMechanism)) {
            throw new UnsupportedOperationException("SCRAM mechanism is not supported: " + mechanism);
        }

        // Preserve previous behavior: if SHA-1 credentials are missing while plaintext exists, regenerate.
        getUserInfo(username);

        final ScramCredentialData credential;
        try {
            credential = loadScramCredential(username, normalizedMechanism);
        } catch (SQLException sqle) {
            throw new UserNotFoundException(sqle);
        }
        if (credential == null) {
            throw new UserNotFoundException(username);
        }
        return credential;
    }

    @Override
    public void authenticate(String username, String password) throws UnauthorizedException {
        if (username == null || password == null) {
            throw new UnauthorizedException();
        }
        username = username.trim().toLowerCase();
        if (username.contains("@")) {
            // Check that the specified domain matches the server's domain
            int index = username.indexOf("@");
            String domain = username.substring(index + 1);
            if (domain.equals(XMPPServer.getInstance().getServerInfo().getXMPPDomain())) {
                username = username.substring(0, index);
            } else {
                // Unknown domain. Return authentication failed.
                throw new UnauthorizedException();
            }
        }
        try {
            if (!checkPassword(username, password)) {
                throw new UnauthorizedException();
            }
        }
        catch (UserNotFoundException unfe) {
            throw new UnauthorizedException();
        }
        // Got this far, so the user must be authorized.
    }

    @Override
    public String getPassword(String username) throws UserNotFoundException {
        // Keep the password cipher from being replaced between reading the stored password and decrypting it (OF-3374).
        final Lock cipherLock = AuthFactory.getPasswordCipherUseLock();
        cipherLock.lock();
        try {
            return loadPassword(username);
        } finally {
            cipherLock.unlock();
        }
    }

    /**
     * Implements {@link #getPassword(String)}. The caller must hold the password cipher use lock.
     *
     * @param username the user
     * @return the plain-text password of the user
     * @throws UserNotFoundException if the user does not exist
     */
    private String loadPassword(String username) throws UserNotFoundException {
        if (!supportsPasswordRetrieval()) {
            // Reject the operation since the provider is read-only
            throw new UnsupportedOperationException();
        }
        Connection con = null;
        PreparedStatement pstmt = null;
        ResultSet rs = null;
        if (username.contains("@")) {
            // Check that the specified domain matches the server's domain
            int index = username.indexOf("@");
            String domain = username.substring(index + 1);
            if (domain.equals(XMPPServer.getInstance().getServerInfo().getXMPPDomain())) {
                username = username.substring(0, index);
            } else {
                // Unknown domain.
                throw new UserNotFoundException();
            }
        }
        try {
            con = DbConnectionManager.getConnection();
            pstmt = con.prepareStatement(LOAD_PASSWORD);
            pstmt.setString(1, username);
            rs = pstmt.executeQuery();
            if (!rs.next()) {
                throw new UserNotFoundException(username);
            }
            String plainText = rs.getString(1);
            String encrypted = rs.getString(2);
            if (encrypted != null) {
                try {
                    return AuthFactory.decryptPassword(encrypted);
                }
                catch (UnsupportedOperationException uoe) {
                    // Ignore and return plain password instead.
                }
            }
            if (plainText == null) {
                throw new UnsupportedOperationException();
            }
            return plainText;
        }
        catch (SQLException sqle) {
            throw new UserNotFoundException(sqle);
        }
        finally {
            DbConnectionManager.closeConnection(rs, pstmt, con);
        }
    }

    public boolean checkPassword(String username, String testPassword) throws UserNotFoundException {
        // Keep the password cipher from being replaced between reading the stored password and decrypting it (OF-3374).
        final Lock cipherLock = AuthFactory.getPasswordCipherUseLock();
        cipherLock.lock();
        try {
            return checkStoredPassword(username, testPassword);
        } finally {
            cipherLock.unlock();
        }
    }

    /**
     * Implements {@link #checkPassword(String, String)}. The caller must hold the password cipher use lock.
     *
     * @param username     the user
     * @param testPassword the password to check
     * @return true if the password is correct
     * @throws UserNotFoundException if the user does not exist
     */
    private boolean checkStoredPassword(String username, String testPassword) throws UserNotFoundException {
        Connection con = null;
        PreparedStatement pstmt = null;
        ResultSet rs = null;
        Log.debug("Checking password for user '{}'", username);
        if (username.contains("@")) {
            // Check that the specified domain matches the server's domain
            int index = username.indexOf("@");
            String domain = username.substring(index + 1);
            if (domain.equals(XMPPServer.getInstance().getServerInfo().getXMPPDomain())) {
                username = username.substring(0, index);
            } else {
                // Unknown domain.
                throw new UserNotFoundException();
            }
        }
        try {
            con = DbConnectionManager.getConnection();
            pstmt = con.prepareStatement(LOAD_PASSWORD_AND_SCRAM);
            pstmt.setString(1, username);
            rs = pstmt.executeQuery();
            if (!rs.next()) {
                throw new UserNotFoundException(username);
            }

            String plainText = rs.getString(1);
            String encrypted = rs.getString(2);
            boolean decrypted = false;
            if (encrypted != null) {
                try {
                    plainText = AuthFactory.decryptPassword(encrypted);
                    decrypted = true;
                }
                catch (UnsupportedOperationException uoe) {
                    // Ignore and return plain password instead.
                }
            }
            if (plainText != null) {
                final boolean matches = testPassword.equals(plainText);
                boolean scramOnly = JiveGlobals.getBooleanProperty("user.scramHashedPasswordOnly");
                // Only derive credentials from a decrypted password that the user has confirmed (OF-3374).
                if (scramOnly && (!decrypted || matches)) {
                    // If we have a password here, but we're meant to be scramOnly, we should reset it.
                    setPassword(username, plainText);
                }
                return matches;
            }

            // Don't have either plain or encrypted, so test SCRAM hash.
            // LEFT JOIN result set may have multiple rows (one per SCRAM mechanism).
            final Map<String, ScramCredentialData> credentialsByMechanismName = new HashMap<>();
            do {
                final String mechanism = rs.getString(3);
                Integer iterations = rs.getInt(4);
                if (rs.wasNull()) { // correct for 'getInt' returning '0' on null values.
                    iterations = null;
                }
                final String salt = rs.getString(5);
                final String storedKey = rs.getString(6);
                final String serverKey = rs.getString(7);
                if (mechanism == null || salt == null || iterations == null || iterations == 0 || storedKey == null || serverKey == null) {
                    // Either the LEFT JOIN produced no ofUserScram row (all columns null), or a stored row is incomplete.
                    // Skip it rather than failing authentication outright: another row may hold a usable credential.
                    Log.debug("Skipping unavailable or incomplete SCRAM credential (mechanism '{}') for user {}", mechanism, username);
                    continue;
                }

                final ScramCredentialData scram = new ScramCredentialData(mechanism, salt, iterations, storedKey, serverKey);
                credentialsByMechanismName.put(scram.mechanism, scram);
            } while (rs.next());


            // We don't know what algorithm was used for the provided credentials. We'll have to try all supported ones.
            if (matchesAnyScramCredential(username, testPassword, credentialsByMechanismName.values())) {
                return true;
            }
            Log.debug("No usable SCRAM credential found for user {}", username);
            return false;
        }
        catch (SQLException sqle) {
            Log.warn("A database error occurred while authenticating user {}:", username, sqle);
            throw new UserNotFoundException(sqle);
        }
        finally {
            DbConnectionManager.closeConnection(rs, pstmt, con);
        }
    }

    /**
     * Determines whether a candidate password matches any of the provided SCRAM credentials of a user. Credentials of
     * unsupported mechanisms, or that cannot be evaluated, are skipped.
     *
     * @param username    the user that the credentials belong to (for logging only)
     * @param candidate   the password to test
     * @param credentials the stored SCRAM credentials of the user
     * @return true if the candidate matches at least one of the credentials, otherwise false
     */
    static boolean matchesAnyScramCredential(@Nonnull final String username, @Nonnull final String candidate, @Nonnull final Collection<ScramCredentialData> credentials)
    {
        for (final ScramCredentialData credential : credentials)
        {
            final ScramMechanism mech = SCRAM_MECHANISMS.stream()
                .filter(m -> m.mechanismName().equals(credential.mechanism))
                .findFirst().orElse(null);
            if (mech == null) {
                Log.debug("Skipping unsupported SCRAM mechanism '{}' for user {}", credential.mechanism, username);
                continue;
            }
            try {
                final byte[] saltShaker = DatatypeConverter.parseBase64Binary(credential.salt);
                final ScramUtils.ScramKeys keys = ScramUtils.deriveScramKeys(
                    saltShaker, candidate, credential.iterations,
                    mech.hmacAlgorithm(), mech.digestAlgorithm());
                final byte[] expectedStoredKey = DatatypeConverter.parseBase64Binary(credential.storedKey);
                if (MessageDigest.isEqual(keys.storedKey, expectedStoredKey)) {
                    return true;
                }
            } catch (SaslException | NoSuchAlgorithmException | IllegalArgumentException e) {
                Log.warn("Unable to check SCRAM values ({}) for user '{}'", credential.mechanism, username, e);
            }
        }
        return false;
    }

    @Override
    public void setPassword(String username, String password) throws UserNotFoundException {
        // Keep the password cipher from being replaced between encrypting the password and storing it (OF-3374).
        final Lock cipherLock = AuthFactory.getPasswordCipherUseLock();
        cipherLock.lock();
        try {
            storePassword(username, password);
        } finally {
            cipherLock.unlock();
        }
    }

    /**
     * Implements {@link #setPassword(String, String)}. The caller must hold the password cipher use lock.
     *
     * @param username the user
     * @param password the new plain-text password
     * @throws UserNotFoundException if the user does not exist
     */
    private void storePassword(String username, String password) throws UserNotFoundException {
        // Determine if the password should be stored as plain text or encrypted.
        boolean usePlainPassword = JiveGlobals.getBooleanProperty("user.usePlainPassword");
        boolean scramOnly = JiveGlobals.getBooleanProperty("user.scramHashedPasswordOnly");
        String encryptedPassword = null;
        if (username.contains("@")) {
            // Check that the specified domain matches the server's domain
            int index = username.indexOf("@");
            String domain = username.substring(index + 1);
            if (domain.equals(XMPPServer.getInstance().getServerInfo().getXMPPDomain())) {
                username = username.substring(0, index);
            } else {
                // Unknown domain.
                throw new UserNotFoundException();
            }
        }

        // Derive SCRAM credentials from the plaintext *before* it's nulled out below.
        final List<ScramCredentialData> scramCredentials = new ArrayList<>();
        for (final ScramMechanism mech : SCRAM_MECHANISMS) {
            final byte[] saltShaker = new byte[SALT_LENGTH];
            random.nextBytes(saltShaker);
            final int iterations = mech.iterationCount().getAsInt();
            try {
                final ScramUtils.ScramKeys keys = ScramUtils.deriveScramKeys(
                    saltShaker, password, iterations, mech.hmacAlgorithm(), mech.digestAlgorithm());
                scramCredentials.add(new ScramCredentialData(
                    mech.mechanismName(),
                    DatatypeConverter.printBase64Binary(saltShaker),
                    iterations,
                    DatatypeConverter.printBase64Binary(keys.storedKey),
                    DatatypeConverter.printBase64Binary(keys.serverKey)));
            } catch (SaslException | NoSuchAlgorithmException e) {
                Log.warn("Unable to derive SCRAM credential for {} while persisting password for user '{}'", mech.mechanismName(), username, e);
            }
        }

        String plaintextToStore = password;
        if (!scramOnly && !usePlainPassword) {
            try {
                encryptedPassword = AuthFactory.encryptPassword(password);
                // Set plaintext to null so that it's inserted that way.
                plaintextToStore = null;
            }
            catch (UnsupportedOperationException uoe) {
                Log.warn("Unable to encrypt password for user '{}' while updating password. Plain-text authentication will remain available.", username, uoe);
            }
        }
        if (scramOnly) {
            encryptedPassword = null;
            plaintextToStore = null;
        }

        if (scramOnly && scramCredentials.isEmpty()) {
            // In scramOnly mode SCRAM is the only stored credential. If none could be derived, committing would
            // leave the user with no usable credential of any kind (locked out), so refuse rather than persist that.
            Log.error("Unable to derive any SCRAM credential for user '{}' while user.scramHashedPasswordOnly is set; refusing to store a credential-less password.", username);
            throw new UserNotFoundException("No SCRAM credentials could be derived (while configured in SCRAM-only mode) for user " + username);
        }

        // Persist the ofUser password row and the ofUserScram credential row atomically: because these now live in
        // two tables, a single UPDATE is no longer sufficient to keep them consistent.
        Connection con = null;
        PreparedStatement pstmt = null;
        boolean abortTransaction = false;
        try {
            con = DbConnectionManager.getTransactionConnection();

            pstmt = con.prepareStatement(UPDATE_PASSWORD);
            if (plaintextToStore == null) {
                pstmt.setNull(1, Types.VARCHAR);
            }
            else {
                pstmt.setString(1, plaintextToStore);
            }
            if (encryptedPassword == null) {
                pstmt.setNull(2, Types.VARCHAR);
            }
            else {
                pstmt.setString(2, encryptedPassword);
            }
            pstmt.setString(3, username);
            final int updated = pstmt.executeUpdate();
            if (updated == 0) {
                abortTransaction = true;
                throw new UserNotFoundException(username);
            }
            DbConnectionManager.fastcloseStmt(pstmt);
            pstmt = null;

            // Write a credential for every supported mechanism. A mechanism whose derivation failed must have any
            // existing row removed: that row holds keys derived from the previous password and would otherwise keep
            // authenticating it after this password change.
            for (final ScramMechanism mech : SCRAM_MECHANISMS) {
                final ScramCredentialData credential = scramCredentials.stream()
                    .filter(c -> mech.mechanismName().equals(c.mechanism))
                    .findFirst()
                    .orElse(null);
                if (credential != null) {
                    upsertScramCredential(con, username, credential);
                } else {
                    deleteScramCredential(con, username, mech.mechanismName());
                }
            }

            // Rows for mechanisms that this implementation does not recognize are deliberately left untouched. They may
            // be maintained by another component, which is expected to update them in response to a password change of
            // its own accord: removing them here risks discarding a credential that was already updated externally.
            // When no such component exists (for example when these rows are remnants of a downgrade), they still hold
            // keys derived from the *previous* password, and that password can continue to authenticate through them.
            // This implementation cannot distinguish between those two cases, so it reports the situation instead of
            // acting on data that it does not own.
            final Set<String> unrecognizedMechanisms = loadStoredScramMechanisms(con, username);
            unrecognizedMechanisms.removeAll(SCRAM_MECHANISM_NAMES);
            if (!unrecognizedMechanisms.isEmpty()) {
                Log.warn("Updated the password of user '{}', but left the stored SCRAM credentials of these unrecognized mechanisms untouched: {}. " +
                    "Unless another component updates them, they still hold keys that are derived from the previous password, which can therefore " +
                    "continue to be used to authenticate through those mechanisms.", username, unrecognizedMechanisms);
            }
        }
        catch (SQLException sqle) {
            abortTransaction = true;
            throw new UserNotFoundException(sqle);
        }
        finally {
            DbConnectionManager.closeTransactionConnection(pstmt, con, abortTransaction);
        }

        // A stored password can complete a user's set of credentials, which may make a mechanism universally held.
        invalidateUniversalScramMechanisms();
    }

    @Override
    public boolean supportsPasswordRetrieval() {
        boolean scramOnly = JiveGlobals.getBooleanProperty("user.scramHashedPasswordOnly");
        return !scramOnly;
    }

    @Override
    public boolean isScramSupported() {
        return true;
    }

    /**
     * Returns the names of the SCRAM mechanisms for which credentials are available for a user.
     *
     * Implementations must not create or modify credentials as a side effect: this method is invoked before
     * authentication, with a username that is supplied by an unauthenticated peer.
     *
     * Implementations should not distinguish between a user that does not exist and one that has no credentials. Note
     * that this is why a mechanism can be reported that this user cannot actually use. That holds for a single provider
     * as much as for a chained one.
     *
     * @param username the username to check
     * @return the names of the SCRAM mechanisms for which credentials are available for the user.
     */
    @Override
    public Set<String> getScramMechanisms(@Nonnull final String username)
    {
        if (!isScramSupported()) {
            return Set.of();
        }

        // Acquire the password cipher use lock before opening a database connection, so that a lookup during a migration
        // waits for it without holding a pooled connection. Holding one while blocking could exhaust the pool and starve
        // the migration of the connection it needs to complete (OF-3374).
        final Lock cipherLock = AuthFactory.getPasswordCipherUseLock();
        cipherLock.lock();
        try {
            return loadScramMechanisms(username);
        } finally {
            cipherLock.unlock();
        }
    }

    /**
     * Implements {@link #getScramMechanisms(String)}. The caller must hold the password cipher use lock.
     *
     * @param username the user whose usable SCRAM mechanisms are to be determined
     * @return the names of the SCRAM mechanisms that are available for the user
     */
    private Set<String> loadScramMechanisms(@Nonnull final String username)
    {
        final Set<String> result = new HashSet<>();

        Connection con = null;
        PreparedStatement pstmt = null;
        ResultSet rs = null;
        try {
            con = DbConnectionManager.getConnection();
            pstmt = con.prepareStatement(LOAD_PASSWORD_AND_SCRAM_MECHANISMS);
            pstmt.setString(1, username);
            rs = pstmt.executeQuery();

            // Determined before the stored password is read, so that a repair which commits meanwhile is reflected
            // consistently with the password that is then read (OF-3374).
            final boolean reencryptionNeeded = JiveGlobals.isPasswordReencryptionNeeded();

            boolean canSupplyMissingMechanisms = false;
            boolean passwordChecked = false;
            while (rs.next()) {
                // The password columns repeat on every row of the join. A separate flag records that they have been
                // inspected: the outcome cannot serve as the sentinel, as a user without a usable password would then
                // have its columns re-inspected on every row.
                if (!passwordChecked) {
                    passwordChecked = true;
                    final String plainPassword = rs.getString(1);
                    final String encryptedPassword = rs.getString(2);
                    if (plainPassword != null && !plainPassword.isEmpty()) {
                        canSupplyMissingMechanisms = true; // A plain-text password is unambiguous.
                    } else if (encryptedPassword != null && AuthFactory.canDecryptPassword(encryptedPassword)) {
                        // While re-encryption may be pending, a decryptable password might be one that still uses SHA1,
                        // which decrypts to a wrong value under the configured KDF. Credentials cannot be derived from it
                        // (see #isDecryptedPasswordTrustworthy), so the mechanisms that would be derived from it must not
                        // be advertised either. Outside that window, any decryptable password can supply them, as before.
                        canSupplyMissingMechanisms = !reencryptionNeeded
                            || isDecryptedPasswordTrustworthy(username, AuthFactory.decryptPassword(encryptedPassword), reencryptionNeeded);
                    }
                }
                final String mechanism = rs.getString(3);
                if (mechanism != null) { // Null when the LEFT JOIN produced no ofUserScram row for this user.
                    result.add(mechanism);
                }
            }

            // A password that is stored for _this_ user, and that can be trusted, makes every mechanism derivable on
            // demand (see #getUserInfo, which regenerates a missing credential from it). The global
            // supportsPasswordRetrieval() setting is not evidence of that on its own: a user created while
            // 'user.scramHashedPasswordOnly' was set retains no password of any kind when that property is later disabled.
            if (canSupplyMissingMechanisms && supportsPasswordRetrieval()) {
                result.addAll(SCRAM_MECHANISM_NAMES);
            }
        } catch (SQLException e) {
            Log.warn("Failed to load stored SCRAM mechanisms for user '{}'", username, e);
        } finally {
            DbConnectionManager.closeConnection(rs, pstmt, con);
        }

        // Remove any mechanism that has a credential stored, but that this implementation cannot service. A mechanism
        // that this provider does not recognize cannot have its credentials retrieved through #getScramCredential, so
        // advertising it would offer the peer a mechanism that cannot complete. A component that adds a SCRAM mechanism
        // is expected to provide its own AuthProvider, which returns that mechanism here.
        result.retainAll(SCRAM_MECHANISM_NAMES);

        if (result.isEmpty()) {
            // No mechanisms could be determined: none are stored for this user (which includes a user that does not
            // exist), or the lookup failed. Fall back to the lowest common denominator: when SCRAM support was first
            // added to Openfire, SHA-1 was the only mechanism, so every user that stems from those times has
            // credentials for at least SHA-1. This assumes that SHA-1 credentials continue to be stored for every user,
            // which #setPassword does. It also keeps the result from revealing whether the claimed user exists.
            result.add(ScramSha1SaslServer.MECHANISM_NAME);
        }

        return result;
    }

    /**
     * Returns the names of the SCRAM mechanisms that can be assumed to be usable by any user.
     *
     * The inherited implementation reports SCRAM-SHA-1 only, being the sole mechanism that existed when SCRAM support
     * was first added. This implementation adds any other mechanism for which a credential is stored for <em>every</em>
     * user: where that holds, a client that does not identify itself can safely be offered the stronger mechanism.
     *
     * The result is only ever a superset of what the inherited implementation reports, and a mechanism is only added on
     * positive evidence. A failure to determine that evidence, or a determination that is not unanimous, leaves the
     * inherited answer in place.
     */
    @Override
    public Set<String> getFallbackScramMechanisms()
    {
        if (!isScramSupported()) {
            return Set.of();
        }

        final Set<String> result = new HashSet<>(AuthProvider.super.getFallbackScramMechanisms());
        result.addAll(getUniversalScramMechanisms());
        return result;
    }

    /**
     * Returns the names of the SCRAM mechanisms for which a credential is stored for every user, as most recently
     * determined.
     *
     * @return mechanism names (never null, possibly empty).
     */
    private static Set<String> getUniversalScramMechanisms()
    {
        final UniversalScramMechanisms cached = universalScramMechanisms;
        if (cached != null && Instant.now().isBefore(cached.expiry())) {
            return cached.mechanisms();
        }

        // Record the generation before reading: an invalidation that happens while the determination is in progress
        // bumps it, and the result is then discarded rather than published over the newer state.
        final long generation = universalScramMechanismsGeneration.get();
        final Set<String> determined = determineUniversalScramMechanisms();
        if (universalScramMechanismsGeneration.get() == generation) {
            universalScramMechanisms = new UniversalScramMechanisms(Instant.now().plus(UNIVERSAL_SCRAM_MECHANISMS_CACHE_DURATION.getValue()), determined);
        }
        return determined;
    }

    /**
     * Determines which SCRAM mechanisms have a stored credential for every user, by comparing the number of users that
     * hold a credential for each mechanism against the total number of users.
     *
     * The mechanism counts are read before the user count deliberately: a user that is created between the two reads
     * inflates the latter, which makes a mechanism appear not to be universal. That is the safe direction to be wrong
     * in, as it withholds a mechanism rather than advertising one that a user might not hold.
     *
     * @return mechanism names (never null, possibly empty).
     */
    private static Set<String> determineUniversalScramMechanisms()
    {
        final Map<String, Long> usersPerMechanism = new HashMap<>();
        final long userCount;

        Connection con = null;
        try {
            con = DbConnectionManager.getConnection();

            try (final PreparedStatement stmt = con.prepareStatement(COUNT_USERS_PER_SCRAM_MECHANISM);
                 final ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    usersPerMechanism.put(rs.getString(1), rs.getLong(2));
                }
            }

            try (final PreparedStatement stmt = con.prepareStatement(COUNT_USERS);
                 final ResultSet rs = stmt.executeQuery()) {
                userCount = rs.next() ? rs.getLong(1) : -1;
            }
        } catch (SQLException e) {
            Log.warn("Unable to determine which SCRAM mechanisms are held by every user. No mechanism will be assumed to be usable by a user that cannot be identified.", e);
            return Set.of();
        } finally {
            DbConnectionManager.closeConnection(con);
        }

        if (userCount <= 0) {
            // No users, or the count could not be read. Nothing can be established from that.
            return Set.of();
        }

        final Set<String> result = SCRAM_MECHANISM_NAMES.stream()
            .filter(mechanism -> usersPerMechanism.getOrDefault(mechanism, 0L) >= userCount)
            .collect(Collectors.toSet());

        Log.debug("Determined that a credential is stored for every one of the {} users for these SCRAM mechanisms: {}", userCount, result);
        return result;
    }

    /**
     * Discards the cached determination of which SCRAM mechanisms are held by every user, so that it is made again on
     * next use.
     */
    @VisibleForTesting
    static void invalidateUniversalScramMechanisms()
    {
        universalScramMechanismsGeneration.incrementAndGet();
        universalScramMechanisms = null;
    }

    /**
     * Inserts or updates the SCRAM credential for a user and mechanism, using the provided (transaction) connection.
     *
     * @param con        an open (transaction) connection to use
     * @param username   the user whose credential is being stored
     * @param credential the SCRAM credential to persist
     * @throws SQLException if the credential could not be persisted
     */
    private void upsertScramCredential(final Connection con, final String username, final ScramCredentialData credential) throws SQLException
    {
        // UPDATE first: for a password change the row already exists, which is the common case.
        if (executeScramUpdate(con, username, credential) > 0) {
            return;
        }
        // No existing row (e.g. first-time SCRAM generation after migration). Try to INSERT it.
        try {
            executeScramInsert(con, username, credential);
        } catch (final SQLException sqle) {
            // A concurrent setPassword() may have inserted the row between our UPDATE and INSERT, yielding a
            // unique/primary-key violation. The row now exists, so a single UPDATE retry resolves it.
            if (!isIntegrityConstraintViolation(sqle) || executeScramUpdate(con, username, credential) == 0) {
                throw sqle;
            }
        }
    }

    /**
     * Updates the stored SCRAM credential for a user and mechanism on the given connection.
     *
     * @param con        an open connection to use
     * @param username   the user whose credential is being updated
     * @param credential the SCRAM credential to store
     * @return the number of rows affected: zero when no matching row exists
     * @throws SQLException if the update failed
     */
    private int executeScramUpdate(final Connection con, final String username, final ScramCredentialData credential) throws SQLException
    {
        try (final PreparedStatement stmt = con.prepareStatement(UPDATE_SCRAM_CREDENTIAL)){
            stmt.setInt(1, credential.iterations);
            stmt.setString(2, credential.salt);
            stmt.setString(3, credential.storedKey);
            stmt.setString(4, credential.serverKey);
            stmt.setString(5, username);
            stmt.setString(6, credential.mechanism);
            return stmt.executeUpdate();
        }
    }

    /**
     * Inserts a new SCRAM credential for a user and mechanism on the given connection.
     *
     * @param con        an open connection to use
     * @param username   the user whose credential is being inserted
     * @param credential the SCRAM credential to store
     * @throws SQLException if the insert failed, including when a row for this user and mechanism already exists
     *                      (a unique/primary-key violation)
     */
    private void executeScramInsert(final Connection con, final String username, final ScramCredentialData credential) throws SQLException
    {
        try (final PreparedStatement stmt = con.prepareStatement(INSERT_SCRAM_CREDENTIAL)){
            stmt.setString(1, username);
            stmt.setString(2, credential.mechanism);
            stmt.setInt(3, credential.iterations);
            stmt.setString(4, credential.salt);
            stmt.setString(5, credential.storedKey);
            stmt.setString(6, credential.serverKey);
            stmt.executeUpdate();
        }
    }

    /**
     * Removes the SCRAM credential (if it exists) for a user and mechanism, using the provided (transaction) connection.
     *
     * @param con           an open (transaction) connection to use
     * @param username      the user whose credential is being deleted
     * @param mechanismName the (normalized) mechanism name for the SCRAM credential to delete
     * @return the number of rows affected: zero when no matching row exists
     * @throws SQLException if the credential could not be persisted
     */
    private int deleteScramCredential(final Connection con, final String username, final String mechanismName) throws SQLException
    {
        try (final PreparedStatement stmt = con.prepareStatement(DELETE_SCRAM_CREDENTIAL)){
            stmt.setString(1, username);
            stmt.setString(2, mechanismName);
            return stmt.executeUpdate();
        }
    }

    /**
     * Determines whether the given exception signals a unique or primary-key constraint violation, in a manner intended
     * to work across the different databases that Openfire supports.
     *
     * @param sqle the exception to inspect
     * @return {@code true} if the exception represents a unique or primary-key constraint violation
     */
    private static boolean isIntegrityConstraintViolation(final SQLException sqle)
    {
        // Walk the standard cause chain.
        for (Throwable t = sqle; t != null; t = t.getCause()) {
            if (isConstraintViolationNode(t)) {
                return true;
            }
        }
        // Walk the JDBC-specific chain (independent of getCause()).
        for (SQLException e = sqle; e != null; e = e.getNextException()) {
            if (isConstraintViolationNode(e)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tests a single exception (one node in an exception chain) for an integrity-constraint violation.
     */
    private static boolean isConstraintViolationNode(final Throwable t)
    {
        // Two signals are combined: the JDBC 4 SQLIntegrityConstraintViolationException subclass (which drivers should throw but not all do)...
        if (t instanceof SQLIntegrityConstraintViolationException) {
            return true;
        }
        // ... and an SQLState in class 23, which the SQL standard assigns to integrity-constraint violations and into which most databases map PK/unique violations.
        if (t instanceof SQLException) {
            final String sqlState = ((SQLException) t).getSQLState();
            return sqlState != null && sqlState.startsWith("23");
        }
        return false;
    }

    /**
     * Loads the SCRAM credential for a user and mechanism, or {@code null} when none is stored.
     */
    private ScramCredentialData loadScramCredential(final String username, final String mechanism) throws SQLException
    {
        Connection con = null;
        PreparedStatement pstmt = null;
        ResultSet rs = null;
        try {
            con = DbConnectionManager.getConnection();
            pstmt = con.prepareStatement(LOAD_SCRAM_CREDENTIAL);
            pstmt.setString(1, username);
            pstmt.setString(2, mechanism);
            rs = pstmt.executeQuery();
            if (!rs.next()) {
                return null;
            }
            return new ScramCredentialData(
                mechanism,
                rs.getString(2),
                rs.getInt(1),
                rs.getString(3),
                rs.getString(4)
            );
        } finally {
            DbConnectionManager.closeConnection(rs, pstmt, con);
        }
    }

    /**
     * Returns the names of all SCRAM mechanisms for which a credential is stored for a user.
     *
     * This includes mechanisms that this implementation does not recognize.
     *
     * @param username the user whose stored mechanism names are returned
     * @return every mechanism name stored for this user
     * @throws SQLException if the mechanism names could not be read
     */
    private Set<String> loadStoredScramMechanisms(final String username) throws SQLException
    {
        Connection con = null;
        try {
            con = DbConnectionManager.getConnection();
            return loadStoredScramMechanisms(con, username);
        } finally {
            DbConnectionManager.closeConnection(con);
        }
    }

    /**
     * Returns the names of all SCRAM mechanisms for which a credential is stored for a user, using the provided
     * (transaction) connection.
     *
     * This includes mechanisms that this implementation does not recognize.
     *
     * @param con      an open (transaction) connection to use
     * @param username the user whose stored mechanism names are returned
     * @return every mechanism name stored for this user
     * @throws SQLException if the mechanism names could not be read
     */
    private Set<String> loadStoredScramMechanisms(final Connection con, final String username) throws SQLException
    {
        final Set<String> result = new HashSet<>();
        try (final PreparedStatement stmt = con.prepareStatement(LOAD_SCRAM_MECHANISMS)) {
            stmt.setString(1, username);
            try (final ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    result.add(rs.getString(1));
                }
            }
        }
        return result;
    }
}
