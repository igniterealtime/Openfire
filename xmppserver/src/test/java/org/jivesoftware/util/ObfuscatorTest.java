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
package org.jivesoftware.util;

import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for the Obfuscator class, which provides deterministic obfuscation
 * using hardcoded constants (not cryptographically secure).
 *
 * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3074">OF-3074: Prevent hardcoded IV when encrypting parameters</a>
 */
public class ObfuscatorTest {

    /**
     * A plaintext and its obfuscated form, as written by earlier versions of Openfire (the same value is used in
     * AesEncryptorTest).
     */
    private static final String LOREM = "Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod";
    private static final String OBFUSCATED_LOREM = "PwwA2Ejt1HDS0xwbEg4qMzk/E9fDA1aA6TdL2zBPMVtwW9C2UnUafAmm/twRZxY89euheVg0rxoQVfo5to825asMcx/bJNPY136oZstULDU=";

    @Test
    public void testObfuscationRoundTrip() {
        String test = UUID.randomUUID().toString();

        Obfuscator obfuscator = new Obfuscator();

        String obfuscated = obfuscator.obfuscate(test);
        assertNotEquals(test, obfuscated, "Obfuscated value should differ from plaintext");

        assertEquals(test, obfuscator.deobfuscate(obfuscated),
                     "Deobfuscated value should match original plaintext");
    }

    @Test
    public void testObfuscationForEmptyString() {
        String test = "";

        Obfuscator obfuscator = new Obfuscator();

        String obfuscated = obfuscator.obfuscate(test);
        assertNotEquals(test, obfuscated, "Obfuscated empty string should not be empty");

        assertEquals(test, obfuscator.deobfuscate(obfuscated),
                     "Deobfuscated value should be empty string");
    }

    @Test
    public void testObfuscationForNullString() {
        Obfuscator obfuscator = new Obfuscator();

        String obfuscated = obfuscator.obfuscate(null);

        assertNull(obfuscated, "Obfuscating null should return null");
    }

    @Test
    public void testObfuscationIsDeterministic() {
        // This test verifies that obfuscation is deterministic (same input = same output).
        // This is expected behaviour for the Obfuscator class, as it uses hardcoded constants.
        // This is NOT cryptographically secure, but that's the point - it's for obfuscation,
        // not encryption.

        String plaintext = "test-value-123";
        Obfuscator obfuscator = new Obfuscator();

        String obfuscated1 = obfuscator.obfuscate(plaintext);
        String obfuscated2 = obfuscator.obfuscate(plaintext);

        assertEquals(obfuscated1, obfuscated2,
                     "Obfuscation should be deterministic with hardcoded constants");
    }

    @Test
    public void testDeobfuscationForNullString() {
        Obfuscator obfuscator = new Obfuscator();

        String deobfuscated = obfuscator.deobfuscate(null);

        assertNull(deobfuscated, "Deobfuscating null should return null");
    }

    /**
     * Tests that Obfuscator can deobfuscate values encrypted by AesEncryptor
     * with hardcoded IV (backward compatibility).
     * This is important for reading security.xml files from older Openfire versions.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3074">OF-3074: Prevent hardcoded IV when encrypting parameters</a>
     */
    @Test
    @SuppressWarnings("deprecation")
    public void testBackwardCompatibilityWithAesEncryptor() {
        String plaintext = "test-encryption-key-123";

        // Encrypt with deprecated AesEncryptor (simulating old Openfire version)
        AesEncryptor aesEncryptor = new AesEncryptor();
        String encryptedWithAes = aesEncryptor.encrypt(plaintext);

        // Deobfuscate with Obfuscator (should work since they use same constants)
        Obfuscator obfuscator = new Obfuscator();
        String deobfuscated = obfuscator.deobfuscate(encryptedWithAes);

        assertEquals(plaintext, deobfuscated,
                     "Obfuscator should be able to deobfuscate values encrypted by AesEncryptor with hardcoded IV");
    }

    /**
     * Asserts that a value obfuscated by an earlier version of Openfire, such as the master encryption key in
     * security.xml, can be deobfuscated on a JVM where the Bouncy Castle provider is not registered.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3488">OF-3488: Legacy property encryption depends on a cipher name that only Bouncy Castle provides</a>
     */
    @Test
    public void testDeobfuscateWithoutBouncyCastle() throws Throwable {
        // Setup test fixture.
        final Obfuscator obfuscator = new Obfuscator();

        WithoutBouncyCastle.run(() -> {
            // Execute system under test.
            final String result = obfuscator.deobfuscate(OBFUSCATED_LOREM);

            // Verify results.
            assertEquals(LOREM, result, "A value obfuscated by an earlier version of Openfire is expected to be deobfuscated without the Bouncy Castle provider.");
        });
    }

    /**
     * Asserts that obfuscation works on a JVM where the Bouncy Castle provider is not registered, and produces the same
     * value as earlier versions of Openfire.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3488">OF-3488: Legacy property encryption depends on a cipher name that only Bouncy Castle provides</a>
     */
    @Test
    public void testObfuscateWithoutBouncyCastle() throws Throwable {
        // Setup test fixture.
        final Obfuscator obfuscator = new Obfuscator();

        WithoutBouncyCastle.run(() -> {
            // Execute system under test.
            final String result = obfuscator.obfuscate(LOREM);

            // Verify results.
            assertEquals(OBFUSCATED_LOREM, result, "Obfuscation without the Bouncy Castle provider is expected to produce the same value as earlier versions of Openfire.");
        });
    }

    /**
     * Asserts that an empty or whitespace-only stored value cannot be deobfuscated, as in earlier versions of Openfire,
     * with or without the Bouncy Castle provider registered. Deobfuscation removes whitespace first, so these values
     * reach the cipher as zero bytes.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3488">OF-3488: Legacy property encryption depends on a cipher name that only Bouncy Castle provides</a>
     */
    @Test
    public void testDeobfuscateEmptyValueReturnsNull() throws Throwable {
        // Setup test fixture.
        final Obfuscator obfuscator = new Obfuscator();

        // Execute system under test and verify results, with the Bouncy Castle provider registered.
        assertNull(obfuscator.deobfuscate(""), "An empty value is expected to be unreadable.");
        assertNull(obfuscator.deobfuscate("  \n "), "A whitespace-only value is expected to be unreadable.");

        WithoutBouncyCastle.run(() -> {
            // Execute system under test and verify results, without the Bouncy Castle provider.
            assertNull(obfuscator.deobfuscate(""), "An empty value is expected to be unreadable without the Bouncy Castle provider.");
            assertNull(obfuscator.deobfuscate("  \n "), "A whitespace-only value is expected to be unreadable without the Bouncy Castle provider.");
        });
    }

    /**
     * Asserts that obfuscation produces the same bytes as AES/CBC/PKCS7Padding from the Bouncy Castle provider, which
     * earlier versions of Openfire used, for every padding length.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3488">OF-3488: Legacy property encryption depends on a cipher name that only Bouncy Castle provides</a>
     */
    @Test
    public void testObfuscationMatchesBouncyCastlePkcs7() throws Exception {
        // Setup test fixture: plaintexts of 0 to 33 bytes cover every padding length, including a full padding block.
        final Obfuscator obfuscator = new Obfuscator();
        final String source = "abcdefghijklmnopqrstuvwxyz0123456";

        for (int length = 0; length <= source.length(); length++) {
            final String plaintext = source.substring(0, length);
            final Cipher reference = Cipher.getInstance("AES/CBC/PKCS7Padding", new BouncyCastleProvider());
            reference.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(LegacyEncryptionConstants.LEGACY_KEY, "AES"), new IvParameterSpec(LegacyEncryptionConstants.LEGACY_IV));
            final String expected = Base64.getEncoder().encodeToString(reference.doFinal(plaintext.getBytes(StandardCharsets.UTF_8)));

            // Execute system under test.
            final String result = obfuscator.obfuscate(plaintext);

            // Verify results.
            assertEquals(expected, result, "Obfuscating a " + length + "-byte value is expected to produce the same bytes as Bouncy Castle's AES/CBC/PKCS7Padding.");
        }
    }
}