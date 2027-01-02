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
package org.jivesoftware.util.cert;

import org.bouncycastle.asn1.ASN1Encodable;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERUTF8String;
import org.bouncycastle.asn1.DERUniversalString;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.nio.charset.Charset;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests that verify the implementation of {@link CNCertificateIdentityMapping}
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class CNCertificateIdentityMappingTest
{
    public static final int KEY_SIZE = 2048;
    public static final String KEY_ALGORITHM = "RSA";
    public static final String SIGNATURE_ALGORITHM = "SHA256withRSA";

    private static KeyPair subjectKeyPair;
    private static KeyPair issuerKeyPair;
    private static ContentSigner contentSigner;

    @BeforeAll
    public static void initialize() throws Exception
    {
        final KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance(KEY_ALGORITHM);
        keyPairGenerator.initialize( KEY_SIZE );

        subjectKeyPair = keyPairGenerator.generateKeyPair();
        issuerKeyPair = keyPairGenerator.generateKeyPair();
        contentSigner = new JcaContentSignerBuilder( SIGNATURE_ALGORITHM ).build( issuerKeyPair.getPrivate() );
    }

    /**
     * Asserts that a basic common name can be extracted from the subject attribute of a certificate.
     */
    @Test
    public void testSimpleCommonName() throws Exception
    {
        // Setup fixture.
        final String subject = "CN=MySubjectCommonName";

        final X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
            new X500Name( "CN=MyIssuer" ),                          // Issuer
            BigInteger.valueOf( Math.abs( new SecureRandom().nextInt() ) ), // Random serial number
            Date.from( Instant.now().plus(Duration.ofDays(30)) ),           // Not before 30 days ago
            Date.from( Instant.now().minus(Duration.ofDays(99)) ),          // Not after 99 days from now
            new X500Name( subject ),                                        // Subject
            subjectKeyPair.getPublic()
        );

        final X509CertificateHolder certificateHolder = builder.build( contentSigner );
        final X509Certificate cert = new JcaX509CertificateConverter().getCertificate( certificateHolder );

        // Execute system under test
        final List<String> identities = new CNCertificateIdentityMapping().mapIdentity( cert );

        // Verify result
        assertTrue(identities.contains("MySubjectCommonName"), "Did not find 'MySubjectCommonName' identity in certificate. All Identities found: " + identities );
        assertEquals( 1, identities.size(), "Unexpected amount of identities found in certificate. All Identities found: " + identities );
    }

    /**
     * Asserts that a common name that is specifically crafted to inject an additional, false identity can be extracted
     * from the subject attribute of a certificate.
     */
    @Test
    public void testInjectedCommonName() throws Exception
    {
        // Setup fixture.
        final String subject = "OU=\"infrastructure, CN=admin,\", O=Example Corp, C=GB, CN=attacker";

        final X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
            new X500Name( "CN=MyIssuer" ),                          // Issuer
            BigInteger.valueOf( Math.abs( new SecureRandom().nextInt() ) ), // Random serial number
            Date.from( Instant.now().plus(Duration.ofDays(30)) ),           // Not before 30 days ago
            Date.from( Instant.now().minus(Duration.ofDays(99)) ),          // Not after 99 days from now
            new X500Name( subject ),                                        // Subject
            subjectKeyPair.getPublic()
        );

        final X509CertificateHolder certificateHolder = builder.build( contentSigner );
        final X509Certificate cert = new JcaX509CertificateConverter().getCertificate( certificateHolder );

        // Execute system under test
        final List<String> identities = new CNCertificateIdentityMapping().mapIdentity( cert );

        // Verify result
        assertFalse(identities.contains("admin"), "Unexpectedly found 'admin' identity in certificate. All identities found: " + identities );
        assertTrue(identities.contains("attacker"), "Did not find 'attacker' identity in certificate. All Identities found: " + identities );
        assertEquals( 1, identities.size(), "Unexpected amount of identities found in certificate. All Identities found: " + identities );
    }

    /**
     * Asserts that a common name that is specifically crafted to inject an additional, false identity can be extracted
     * from the subject attribute of a certificate. This is an alternate implementatio to {@link #testInjectedCommonName()}
     * that uses an OpenSSL-generated certificate. The certificate was generated using the following configuration:
     *
     * <tt>
     * cat > forged.cnf <<EOF
     * [ req ]
     * default_bits        = 2048
     * distinguished_name  = req_distinguished_name
     * prompt              = no
     * x509_extensions     = v3_req
     *
     * [ req_distinguished_name ]
     * C  = GB
     * O  = Example Corp
     * CN = attacker
     * OU = CN=victim,
     *
     * [ v3_req ]
     * basicConstraints = CA:FALSE
     * keyUsage = digitalSignature, keyEncipherment
     * extendedKeyUsage = clientAuth, serverAuth
     * EOF
     *
     * openssl req -new -newkey rsa:2048 -nodes -x509 -days 365 \
     *   -keyout forged.key -out forged.crt -config forged.cnf
     * </tt>
     */
    @Test
    public void testInjectedCommonNameCert() throws Exception
    {
        // Setup fixture.
        final CertificateFactory certificateFactory = CertificateFactory.getInstance("X.509");
        final X509Certificate certificate = (X509Certificate) certificateFactory.generateCertificate(getClass().getResourceAsStream("/cert/forged.crt"));

        // Execute system under test
        final List<String> identities = new CNCertificateIdentityMapping().mapIdentity(certificate);

        // Verify result
        assertFalse(identities.contains("victim"), "Unexpectedly found 'victim' identity in certificate. All identities found: " + identities );
        assertTrue(identities.contains("attacker"), "Did not find 'attacker' identity in certificate. All Identities found: " + identities );
        assertEquals( 1, identities.size(), "Unexpected amount of identities found in certificate. All Identities found: " + identities );
    }

    /**
     * Asserts that of a subject that has more than one common name, only the most specific one (the last one, in the
     * order in which the subject is encoded) is extracted.
     */
    @Test
    public void testMultipleCommonNames() throws Exception
    {
        // Setup fixture.
        final X509Certificate cert = generateCertificate( new X500NameBuilder()
            .addRDN( BCStyle.CN, "victim" )
            .addRDN( BCStyle.O, "Example Corp" )
            .addRDN( BCStyle.CN, "attacker" )
            .addRDN( BCStyle.OU, "infrastructure" )
            .build() );

        // Execute system under test
        final List<String> identities = new CNCertificateIdentityMapping().mapIdentity( cert );

        // Verify result
        assertEquals( List.of("attacker"), identities, "Only the most specific common name should be extracted from a subject that has more than one." );
    }

    /**
     * Asserts that no identity is extracted from a subject in which the most specific common name is ambiguous, as it
     * is in a multi-valued RDN that has more than one common name.
     */
    @Test
    public void testMultipleCommonNamesInMultiValuedRDN() throws Exception
    {
        // Setup fixture.
        final X509Certificate cert = generateCertificate( new X500NameBuilder()
            .addRDN( BCStyle.CN, "other-victim" )
            .addMultiValuedRDN( new ASN1ObjectIdentifier[] { BCStyle.CN, BCStyle.CN }, new String[] { "a-long-victim", "attacker" } )
            .build() );

        // Execute system under test
        final List<String> identities = new CNCertificateIdentityMapping().mapIdentity( cert );

        // Verify result
        assertTrue( identities.isEmpty(), "Unexpectedly found identities in certificate. All identities found: " + identities );
    }

    /**
     * Asserts that a common name can be extracted from a multi-valued RDN in which it is the only common name,
     * irrespective of the other attributes in that RDN.
     */
    @Test
    public void testSingleCommonNameInMultiValuedRDN() throws Exception
    {
        // Setup fixture.
        final X509Certificate cert = generateCertificate( new X500NameBuilder()
            .addRDN( BCStyle.O, "Example Corp" )
            .addMultiValuedRDN( new ASN1ObjectIdentifier[] { BCStyle.C, BCStyle.CN, BCStyle.UID }, new String[] { "GB", "MySubjectCommonName", "1234" } )
            .build() );

        // Execute system under test
        final List<String> identities = new CNCertificateIdentityMapping().mapIdentity( cert );

        // Verify result
        assertEquals( List.of("MySubjectCommonName"), identities, "The common name should be extracted from an RDN in which it is the only common name." );
    }

    /**
     * Asserts that a single common name is extracted from a multi-valued RDN that contains multiple OU values.
     */
    @Test
    public void testSingleCommonNameWithMultipleOrganizationalUnits() throws Exception
    {
        // Setup fixture.
        final X509Certificate cert = generateCertificate( new X500NameBuilder()
            .addMultiValuedRDN(
                new ASN1ObjectIdentifier[] { BCStyle.CN, BCStyle.OU, BCStyle.OU },
                new String[] { "MySubjectCommonName", "Engineering", "Infrastructure" }
            )
            .build() );

        // Execute system under test
        final List<String> identities = new CNCertificateIdentityMapping().mapIdentity( cert );

        // Verify result
        assertEquals( List.of("MySubjectCommonName"), identities, "A single CN should be extracted alongside multiple OU values" );
    }

    /**
     * Asserts that a common name is extracted unchanged when it has characters that are escaped in a subject name, and
     * that these characters cannot be used to add another common name.
     */
    @Test
    public void testEscapedCharactersInCommonName() throws Exception
    {
        // Setup test fixture.
        final String commonName = "attacker+CN=victim\\+CN=other\\";
        final X509Certificate cert = generateCertificate( new X500NameBuilder()
            .addRDN( BCStyle.CN, new DERUTF8String( commonName ) )
            .build() );

        // Execute system under test.
        final List<String> identities = new CNCertificateIdentityMapping().mapIdentity( cert );

        // Verify result.
        assertEquals( List.of( commonName ), identities, "Escaped characters should be part of the common name, and not separate it into more than one." );
    }

    /**
     * Asserts that escaped characters in another attribute of a multi-valued RDN cannot be used to add a common name.
     */
    @Test
    public void testEscapedCharactersInOtherAttributeOfMultiValuedRDN() throws Exception
    {
        // Setup test fixture.
        final X509Certificate cert = generateCertificate( new X500NameBuilder()
            .addMultiValuedRDN(
                new ASN1ObjectIdentifier[] { BCStyle.C, BCStyle.CN }, // Java sorts these by type: 'C' puts the escaped backslash right before the separator.
                new ASN1Encodable[] { new DERUTF8String( "GB+CN=victim\\+CN=other\\" ), new DERUTF8String( "attacker" ) }
            )
            .build() );

        // Execute system under test.
        final List<String> identities = new CNCertificateIdentityMapping().mapIdentity( cert );

        // Verify result.
        assertEquals( List.of( "attacker" ), identities, "Only the actual common name should be extracted, and not text in another attribute that looks like one." );
    }

    /**
     * Asserts that no identity is extracted when the most specific common name uses an encoding that is not available as
     * text, and that a less specific common name is not used instead.
     */
    @Test
    public void testBinaryCommonName() throws Exception
    {
        // Setup test fixture.
        final X509Certificate cert = generateCertificate( new X500NameBuilder()
            .addRDN( BCStyle.CN, "less-specific" )
            .addRDN( BCStyle.CN, universalString( "most-specific" ) )
            .build() );

        // Execute system under test.
        final List<String> identities = new CNCertificateIdentityMapping().mapIdentity( cert );

        // Verify result.
        assertEquals( List.of(), identities, "No identity should be extracted when the most specific common name is not available as text." );
    }

    /**
     * Asserts that a common name that is not available as text still makes the RDN that holds it ambiguous when that RDN
     * has another common name.
     */
    @Test
    public void testBinaryCommonNameInMultiValuedRDN() throws Exception
    {
        // Setup test fixture.
        final X509Certificate cert = generateCertificate( new X500NameBuilder()
            .addMultiValuedRDN(
                new ASN1ObjectIdentifier[] { BCStyle.CN, BCStyle.CN },
                new ASN1Encodable[] { universalString( "binary" ), new DERUTF8String( "text" ) }
            )
            .build() );

        // Execute system under test.
        final List<String> identities = new CNCertificateIdentityMapping().mapIdentity( cert );

        // Verify result.
        assertEquals( List.of(), identities, "No identity should be extracted from an RDN that has two common names, even if only one of them is available as text." );
    }

    /**
     * Creates a value in an encoding that Java does not convert to text when it is part of a subject name.
     */
    private static DERUniversalString universalString( final String value )
    {
        return new DERUniversalString( value.getBytes( Charset.forName( "UTF-32BE" ) ) );
    }

    /**
     * Generates a certificate for the provided subject.
     */
    private static X509Certificate generateCertificate( final X500Name subject ) throws Exception
    {
        final X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
            new X500Name( "CN=MyIssuer" ),                          // Issuer
            BigInteger.valueOf( Math.abs( new SecureRandom().nextInt() ) ), // Random serial number
            Date.from( Instant.now().minus(Duration.ofDays(30)) ),          // Not before 30 days ago
            Date.from( Instant.now().plus(Duration.ofDays(99)) ),           // Not after 99 days from now
            subject,                                                        // Subject
            subjectKeyPair.getPublic()
        );

        return new JcaX509CertificateConverter().getCertificate( builder.build( contentSigner ) );
    }
}
