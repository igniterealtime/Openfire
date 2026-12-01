/*
 * Copyright (C) 2017-2026 Ignite Realtime Foundation. All rights reserved.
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
package org.jivesoftware.openfire.keystore;

import org.bouncycastle.asn1.DERUTF8String;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.operator.OperatorCreationException;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.XMPPServerInfo;
import org.jivesoftware.openfire.net.DNSUtil;
import org.jivesoftware.util.CertificateManager;
import org.jivesoftware.util.JiveGlobals;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.KeyManagerFactory;
import java.io.IOException;
import java.security.*;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * A wrapper class for a store of certificates, its metadata (password, location) and related functionality that is
 * used to <em>provide</em> credentials (that represent this Openfire instance), an <em>identity store</em>
 *
 * An identity store should contain private keys, each associated with its certificate chain.
 *
 * Having the root certificate of the Certificate Authority that signed the certificates in this identity store should
 * be in a corresponding trust store, although this is not strictly required. The reasoning here is that when you trust
 * a Certificate Authority to verify your identity, you're likely to trust the same Certificate Authority to verify the
 * identities of others.
 *
 * Note that in Java terminology, an identity store is commonly referred to as a 'key store', while the same name is
 * also used to identify the generic certificate store. To have clear distinction between common denominator and each of
 * the specific types, this implementation uses the terms "certificate store", "identity store" and "trust store".
 *
 * @author Guus der Kinderen, guus.der.kinderen@gmail.com
 */
public class IdentityStore extends CertificateStore
{
    private static final Logger Log = LoggerFactory.getLogger( IdentityStore.class );

    /**
     * The number of days for which a self-signed certificate is valid after its issuer details have been updated.
     */
    private static final int REISSUED_SELF_SIGNED_CERTIFICATE_VALIDITY_DAYS = 60;

    public IdentityStore( CertificateStoreConfiguration configuration, boolean createIfAbsent ) throws CertificateStoreConfigException
    {
        super( configuration, createIfAbsent );

        try
        {
            KeyManagerFactory keyManagerFactory;
            try
            {
                // OF-1501: If multiple certificates are available, the 'NewSunX509' implementation in the SunJSSE
                // provider makes the effort to pick a certificate with the appropriate key usage and prefers valid
                // to expired certificates.
                keyManagerFactory = KeyManagerFactory.getInstance( "NewSunX509" );
            }
            catch ( NoSuchAlgorithmException e )
            {
                Log.info( "Unable to load the 'NewSunX509' KeyManager implementation. Will fall back to the default." );
                keyManagerFactory = KeyManagerFactory.getInstance( KeyManagerFactory.getDefaultAlgorithm() );
            }

            keyManagerFactory.init( this.getStore(), configuration.getPassword() );
        }
        catch ( NoSuchAlgorithmException | UnrecoverableKeyException | KeyStoreException ex )
        {
            throw new CertificateStoreConfigException( "Unable to initialize identity store (a common cause: the password for a key is different from the password of the entire store).", ex );
        }

    }

    /**
     * Creates a Certificate Signing Request based on the private key and certificate identified by the provided alias.
     *
     * When the alias does not identify a private key and/or certificate, this method will throw an exception.
     *
     * The certificate that is identified by the provided alias can be an unsigned certificate, but also a certificate
     * that is already signed. The latter implies that the generated request is a request for certificate renewal.
     *
     * An invocation of this method does not change the state of the underlying store.
     *
     * @param alias An identifier for a private key / certificate in this store (cannot be null).
     * @return A PEM-encoded Certificate Signing Request (never null).
     * @throws CertificateStoreConfigException if there was a problem generating the CSR
     */
    public String generateCSR( String alias ) throws CertificateStoreConfigException
    {
        // Input validation
        if ( alias == null || alias.trim().isEmpty() )
        {
            throw new IllegalArgumentException( "Argument 'alias' cannot be null or an empty String." );
        }
        alias = alias.trim();

        try
        {
            if ( !store.containsAlias( alias ) ) {
                throw new CertificateStoreConfigException( "Cannot generate CSR for alias '"+ alias +"': the alias does not exist in the store." );
            }

            final Certificate certificate = store.getCertificate( alias );
            if (!(certificate instanceof X509Certificate))
            {
                throw new CertificateStoreConfigException( "Cannot generate CSR for alias '"+ alias +"': there is no corresponding certificate in the store, or it is not an X509 certificate." );
            }

            final Key key = store.getKey( alias, configuration.getPassword() );
            if (!(key instanceof PrivateKey))
            {
                throw new CertificateStoreConfigException( "Cannot generate CSR for alias '"+ alias +"': there is no corresponding key in the store, or it is not a private key." );
            }

            final String pemCSR = CertificateManager.createSigningRequest( (X509Certificate) certificate, (PrivateKey) key );

            return pemCSR;
        }
        catch ( IOException | KeyStoreException | UnrecoverableKeyException | NoSuchAlgorithmException | OperatorCreationException | CertificateParsingException e )
        {
            throw new CertificateStoreConfigException( "Cannot generate CSR for alias '"+ alias +"'", e );
        }
    }

    /**
     * Imports a certificate (and its chain) in this store.
     *
     * This method will fail when the provided certificate chain:
     * <ul>
     *     <li>does not match the domain of this XMPP service.</li>
     *     <li>is not a proper chain</li>
     * </ul>
     *
     * This method will also fail when a corresponding private key is not already in this store (it is assumed that the
     * CA reply follows a signing request based on a private key that was added to the store earlier).
     *
     * @param alias the certificate alias
     * @param pemCertificates a PEM representation of the certificate or certificate chain (cannot be null or empty).
     * @throws CertificateStoreConfigException if there was a problem installing the certificate
     * @throws CertificateStoreReadOnlyException if the stores are read-only
     */
    public void installCSRReply( String alias, String pemCertificates ) throws CertificateStoreConfigException
    {
        // Input validation
        if ( alias == null || alias.trim().isEmpty() )
        {
            throw new IllegalArgumentException( "Argument 'alias' cannot be null or an empty String." );
        }
        if ( pemCertificates == null || pemCertificates.trim().isEmpty() )
        {
            throw new IllegalArgumentException( "Argument 'pemCertificates' cannot be null or an empty String." );
        }
        alias = alias.trim();
        pemCertificates = pemCertificates.trim();

        // This method does not persist the store, so this check is what keeps the store unchanged in memory.
        checkWritable();

        try
        {
            // From its PEM representation, parse the certificates.
            final Collection<X509Certificate> certificates = CertificateManager.parseCertificates( pemCertificates );
            if ( certificates.isEmpty() )
            {
                throw new CertificateStoreConfigException( "No certificate was found in the input." );
            }

            // Note that PKCS#7 does not require a specific order for the certificates in the file - ordering is needed.
            final List<X509Certificate> ordered = CertificateUtils.order( certificates );

            // Of the ordered chain, the first certificate should be for our domain.
            if ( !isForThisDomain( ordered.get( 0 ) ) )
            {
                throw new CertificateStoreConfigException( "The supplied certificate chain does not cover the domain of this XMPP service." );
            }

            // This method is used to update a pre-existing entry in the store. Find out if this entry corresponds with the provided certificate chain.
            if ( !corresponds( alias, ordered ) ) {
                throw new IllegalArgumentException( "The provided CSR reply does not match an existing certificate in the store under the provided alias '" + alias + "'." );
            }

            // All appears to be in order. Update the existing entry in the store.
            store.setKeyEntry( alias, store.getKey( alias, configuration.getPassword() ), configuration.getPassword(), ordered.toArray( new X509Certificate[ ordered.size() ] ) );
        }
        catch ( RuntimeException | IOException | CertificateException | UnrecoverableKeyException | KeyStoreException | NoSuchAlgorithmException e )
        {
            reload(); // reset state of the store.
            throw new CertificateStoreConfigException( "Unable to install a singing reply into an identity store.", e );
        }
        // TODO notifiy listeners.
    }

    protected boolean corresponds( String alias, List<X509Certificate> certificates ) throws KeyStoreException, UnrecoverableKeyException, NoSuchAlgorithmException
    {
        if ( !store.containsAlias( alias ) ) {
            return false;
        }

        final Key key = store.getKey( alias, configuration.getPassword() );
        if ( key == null ) {
            return false;
        }

        if ( !(key instanceof PrivateKey)) {
            return false;
        }

        final Certificate certificate = store.getCertificate( alias );
        if ( certificate == null ) {
            return false;
        }

        if ( !(certificate instanceof X509Certificate) ) {
            return false;
        }

        final X509Certificate x509Certificate = (X509Certificate) certificate;

        // First certificate in the chain should correspond with the certificate in the store
        if ( !x509Certificate.getPublicKey().equals(certificates.get(0).getPublicKey()) )
        {
            return false;
        }

        return true;
    }

    /**
     * Imports a certificate and the private key that was used to generate the certificate, replacing any previously
     * installed entries for the same domain.
     *
     * This method will import the certificate and key in the store using a unique alias. This alias is returned.
     *
     * This method will fail when the provided certificate does not match the domain of this XMPP service.
     *
     * @param pemCertificates a PEM representation of the certificate or certificate chain (cannot be null or empty).
     * @param pemPrivateKey   a PEM representation of the private key (cannot be null or empty).
     * @param passPhrase      optional pass phrase (must be present if the private key is encrypted).
     * @return The alias that was used (never null).
     * @throws CertificateStoreConfigException if there was a problem replacing the certificate
     * @throws CertificateStoreReadOnlyException if the stores are read-only
     */
    public String replaceCertificate( String pemCertificates, String pemPrivateKey, String passPhrase ) throws CertificateStoreConfigException
    {
        if ( pemCertificates == null || pemCertificates.trim().isEmpty() )
        {
            throw new IllegalArgumentException( "Argument 'pemCertificates' cannot be null or an empty String." );
        }
        if ( pemPrivateKey == null || pemPrivateKey.trim().isEmpty() )
        {
            throw new IllegalArgumentException( "Argument 'pemPrivateKey' cannot be null or an empty String." );
        }
        pemCertificates = pemCertificates.trim();
        checkWritable();

        try
        {
            // From its PEM representation, parse the certificates.
            final Collection<X509Certificate> certificates = CertificateManager.parseCertificates( pemCertificates );
            if ( certificates.isEmpty() )
            {
                throw new CertificateStoreConfigException( "No certificate was found in the input." );
            }

            // Note that PKCS#7 does not require a specific order for the certificates in the file - ordering is needed.
            final List<X509Certificate> ordered = CertificateUtils.order( certificates );

            // Of the ordered chain, the first certificate should be for our domain.
            if ( !isForThisDomain( ordered.get( 0 ) ) )
            {
                throw new CertificateStoreConfigException( "The supplied certificate chain does not cover the domain of this XMPP service." );
            }

            // From its PEM representation (and pass phrase), parse the private key.
            final PrivateKey privateKey = CertificateManager.parsePrivateKey( pemPrivateKey, passPhrase );

            // All appears to be in order. Replace any entries in the store.
            removeAllDomainEntries();
            final String alias = generateUniqueAlias();
            store.setKeyEntry( alias, privateKey, configuration.getPassword(), ordered.toArray( new X509Certificate[ ordered.size() ] ) );

            persist();

            Log.info( "Replaced all private keys and corresponding certificate chains with a new private key and certificate chain." );

            return alias;
        }
        catch ( CertificateException | KeyStoreException | IOException e )
        {
            reload(); // reset state of the store.
            throw new CertificateStoreConfigException( "Unable to install a certificate into an identity store.", e );
        }

        // TODO Notify listeners that a new certificate has been replaced.
    }


    /**
     * Imports a certificate and the private key that was used to generate the certificate.
     *
     * This method will import the certificate and key in the store using a unique alias. This alias is returned.
     *
     * This method will fail when the provided certificate does not match the domain of this XMPP service.
     *
     * @param pemCertificates a PEM representation of the certificate or certificate chain (cannot be null or empty).
     * @param pemPrivateKey   a PEM representation of the private key (cannot be null or empty).
     * @param passPhrase      optional pass phrase (must be present if the private key is encrypted).
     * @return The alias that was used (never null).
     * @throws CertificateStoreConfigException if there was a problem installing the certificate
     * @throws CertificateStoreReadOnlyException if the stores are read-only
     */
    public String installCertificate( String pemCertificates, String pemPrivateKey, String passPhrase ) throws CertificateStoreConfigException
    {
        checkWritable();
        final String alias = generateUniqueAlias();

        // Perform the installation using the generated alias.
        installCertificate( alias, pemCertificates, pemPrivateKey, passPhrase );

        return alias;
    }

    /**
     * Imports a certificate and the private key that was used to generate the certificate.
     *
     * This method will fail when the provided certificate does not match the domain of this XMPP service, or when the
     * provided alias refers to an existing entry.
     *
     * @param alias           the name (key) under which the certificate is to be stored in the store (cannot be null or empty).
     * @param pemCertificates a PEM representation of the certificate or certificate chain (cannot be null or empty).
     * @param pemPrivateKey   a PEM representation of the private key (cannot be null or empty).
     * @param passPhrase      optional pass phrase (must be present if the private key is encrypted).
     * @throws CertificateStoreConfigException if there was a problem installing the certificate
     * @throws CertificateStoreReadOnlyException if the stores are read-only
     */
    public void installCertificate( String alias, String pemCertificates, String pemPrivateKey, String passPhrase ) throws CertificateStoreConfigException
    {
        // Input validation
        if ( alias == null || alias.trim().isEmpty() )
        {
            throw new IllegalArgumentException( "Argument 'alias' cannot be null or an empty String." );
        }
        if ( pemCertificates == null || pemCertificates.trim().isEmpty() )
        {
            throw new IllegalArgumentException( "Argument 'pemCertificates' cannot be null or an empty String." );
        }
        if ( pemPrivateKey == null || pemPrivateKey.trim().isEmpty() )
        {
            throw new IllegalArgumentException( "Argument 'pemPrivateKey' cannot be null or an empty String." );
        }
        alias = alias.trim();
        pemCertificates = pemCertificates.trim();
        checkWritable();

        // Check that there is a certificate for the specified alias
        try
        {
            if ( store.containsAlias( alias ) )
            {
                throw new CertificateStoreConfigException( "Certificate already exists for alias: " + alias );
            }

            // From its PEM representation, parse the certificates.
            final Collection<X509Certificate> certificates = CertificateManager.parseCertificates( pemCertificates );
            if ( certificates.isEmpty() )
            {
                throw new CertificateStoreConfigException( "No certificate was found in the input." );
            }

            // Note that PKCS#7 does not require a specific order for the certificates in the file - ordering is needed.
            final List<X509Certificate> ordered = CertificateUtils.order( certificates );

            // Of the ordered chain, the first certificate should be for our domain.
            if ( !isForThisDomain( ordered.get( 0 ) ) )
            {
                throw new CertificateStoreConfigException( "The supplied certificate chain does not cover the domain of this XMPP service." );
            }

            // From its PEM representation (and pass phrase), parse the private key.
            final PrivateKey privateKey = CertificateManager.parsePrivateKey( pemPrivateKey, passPhrase );

            // All appears to be in order. Install in the store.
            store.setKeyEntry( alias, privateKey, configuration.getPassword(), ordered.toArray( new X509Certificate[ ordered.size() ] ) );

            persist();

            Log.info( "Installed a new private key and corresponding certificate chain." );

        }
        catch ( CertificateException | KeyStoreException | IOException e )
        {
            reload(); // reset state of the store.
            throw new CertificateStoreConfigException( "Unable to install a certificate into an identity store.", e );
        }

        // TODO Notify listeners that a new certificate has been added.
    }

    /**
     * Adds a self-signed certificate for the domain of this XMPP service when no certificate for the domain was found.
     *
     * When Openfire is configured not to modify its certificate stores ({@link CertificateStoreManager#isReadOnly()}), no
     * certificate is generated: a warning naming the store file and the XMPP domain is logged instead, and this method
     * returns normally, so that setup carries on and the store can be given a certificate by the software that maintains
     * it.
     *
     * @throws CertificateStoreConfigException if there was a problem creating the certificate
     */
    public synchronized void ensureDomainCertificate() throws CertificateStoreConfigException
    {
        Log.debug( "Verifying that a domain certificate is available in this store." );
        if ( !containsDomainCertificate() )
        {
            if ( CertificateStoreManager.isReadOnly() )
            {
                Log.warn( "The identity store in '{}' does not contain a certificate for the XMPP domain '{}'. Openfire is configured not to modify the certificate stores it uses ({} in openfire.xml), so it does not generate a self-signed certificate: add a certificate for this domain to the store outside Openfire, or set {} to false in openfire.xml.",
                    configuration.getFile(), XMPPServer.getInstance().getServerInfo().getXMPPDomain(), CertificateStoreManager.READ_ONLY_PROPERTY, CertificateStoreManager.READ_ONLY_PROPERTY );
                return;
            }
            Log.debug( "Store does not contain a domain certificate. A self-signed certificate will be generated." );
            addSelfSignedDomainCertificate();
        }
    }

    /**
     * Checks if the store contains a certificate of a particular algorithm that matches the domain of this
     * XMPP service. This method will not distinguish between self-signed and non-self-signed certificates.
     *
     * @return {@code true} if the store contains a certificate of a particular algorithm that matches the domain of this XMPP service, otherwise {@code false}
     * @throws CertificateStoreConfigException if there was a problem creating the certificate
     */
    public synchronized boolean containsDomainCertificate() throws CertificateStoreConfigException
    {
        final String domainName = XMPPServer.getInstance().getServerInfo().getXMPPDomain();

        try
        {
            for ( final String alias : Collections.list( store.aliases() ) )
            {
                final Certificate certificate = store.getCertificate( alias );
                if ( !( certificate instanceof X509Certificate ) )
                {
                    continue;
                }

                for ( String identity : CertificateManager.getServerIdentities( (X509Certificate) certificate ) )
                {
                    if ( DNSUtil.isNameCoveredByPattern( domainName, identity ) )
                    {
                        return true;
                    }
                }
            }
            return false;
        }
        catch ( KeyStoreException e )
        {
            throw new CertificateStoreConfigException( "An exception occurred while searching for certificates that match the Openfire domain.", e );
        }
    }

    /**
     * Checks if the store contains a certificate of a particular algorithm that contains at least all of the identities
     * of this server (which includes the XMPP domain name, but also its hostname, and XMPP addresses of components
     * that are currently being hosted).
     *
     * This method will not distinguish between self-signed and non-self-signed certificates.
     *
     * @return {@code true} if the store contains a certificate of a particular algorithm that contains at least all of the identities of this server, otherwise {@code false}
     * @throws CertificateStoreConfigException if there was a problem accessing the certificates
     */
    public synchronized boolean containsAllIdentityCertificate() throws CertificateStoreConfigException
    {
        final Collection<String> dns = CertificateManager.determineSubjectAlternateNameDnsNameValues();

        try
        {
            for ( final String alias : Collections.list( store.aliases() ) )
            {
                final Set<String> missingDns = new HashSet<>();

                final Certificate certificate = store.getCertificate( alias );
                if ( !( certificate instanceof X509Certificate ) )
                {
                    continue;
                }

                final List<String> serverIdentities = CertificateManager.getServerIdentities( (X509Certificate) certificate );

                // Are all of our DNS names covered?
                for ( String dnsId : dns )
                {
                    boolean found = false;
                    for ( String identity : serverIdentities )
                    {
                        if ( DNSUtil.isNameCoveredByPattern( dnsId, identity ) )
                        {
                            found = true;
                            break;
                        }
                    }

                    if ( !found )
                    {
                        Log.info( "Certificate with alias '{}' is missing DNS identity '{}'.", alias, dnsId );
                        missingDns.add( dnsId );
                    }
                }

                if ( missingDns.isEmpty() )
                {
                    return true;
                }
            }
            return false;
        }
        catch ( KeyStoreException e )
        {
            throw new CertificateStoreConfigException( "An exception occurred while searching for certificates that match the Openfire domain.", e );
        }
    }

    /**
     * Populates the key store with a self-signed certificate for the domain of this XMPP service.
     *
     * @throws CertificateStoreConfigException if a self-signed certificate could not be created
     * @throws CertificateStoreReadOnlyException if the stores are read-only
     */
    public synchronized void addSelfSignedDomainCertificate() throws CertificateStoreConfigException
    {
        checkWritable();
        String algorithm = JiveGlobals.getProperty( "cert.algorithm", "RSA" );

        final int keySize;
        final String signAlgorithm;
        switch (algorithm.toUpperCase()) {
            case "RSA" -> {
                keySize = JiveGlobals.getIntProperty("cert.rsa.keysize", 2048);
                signAlgorithm = JiveGlobals.getProperty("cert.rsa.algorithm", "SHA256WITHRSAENCRYPTION");
            }
            case "DSA" -> {
                keySize = JiveGlobals.getIntProperty("cert.dsa.keysize", 1024);
                signAlgorithm = JiveGlobals.getProperty("cert.dsa.algorithm", "SHA256withDSA");
            }
            default ->
                throw new IllegalArgumentException("Unsupported algorithm '" + algorithm + "'. Use 'RSA' or 'DSA'.");
        }

        final String name = XMPPServerInfo.XMPP_DOMAIN.getValue().toLowerCase();
        final String alias = name + "_" + algorithm.toLowerCase();
        final int validityInDays = JiveGlobals.getIntProperty( "cert.validity-days", 5*365 );
        Set<String> sanDnsNames = CertificateManager.determineSubjectAlternateNameDnsNameValues();

        // OF-1605: Check if a wildcard entry is to be used to represent/replace any subdomains of the XMPP domain name.
        final boolean useWildcard = JiveGlobals.getBooleanProperty( "cert.wildcard", true );
        if ( useWildcard )
        {
            final String wildcard = "*." + XMPPServer.getInstance().getServerInfo().getXMPPDomain();

            // Remove any names that match the wildcard.
            sanDnsNames = sanDnsNames.stream()
                .filter( sanDnsName -> !DNSUtil.isNameCoveredByPattern( sanDnsName, wildcard )  )
                .collect( Collectors.toSet() );

            // Add the domain and wildcard entries.
            sanDnsNames.add( XMPPServer.getInstance().getServerInfo().getXMPPDomain() );
            sanDnsNames.add( wildcard );
        }

        Log.info( "Generating a new private key and corresponding self-signed certificate for domain name '{}', using the {} algorithm (sign-algorithm: {} with a key size of {} bits). Certificate will be valid for {} days.", name, algorithm, signAlgorithm, keySize, validityInDays );
        // Generate public and private keys
        try
        {
            final KeyPair keyPair = generateKeyPair( algorithm.toUpperCase(), keySize );

            // Create X509 certificate with keys and specified domain
            final X509Certificate cert = CertificateManager.createX509V3Certificate( keyPair, validityInDays, name, name, name, signAlgorithm, sanDnsNames );

            // Store new certificate and private key in the key store
            store.setKeyEntry( alias, keyPair.getPrivate(), configuration.getPassword(), new X509Certificate[]{cert} );

            // Persist the changes in the store to disk.
            persist();
        }
        catch ( CertificateStoreReadOnlyException ex )
        {
            throw ex; // persist() has already restored the store from its file; report the refusal as such.
        }
        catch ( CertificateStoreConfigException | IOException | GeneralSecurityException ex )
        {
            reload(); // reset state of the store.
            throw new CertificateStoreConfigException( "Unable to generate new self-signed " + algorithm + " certificate.", ex );
        }

        // TODO Notify listeners that a new certificate has been created
    }

    /**
     * Replaces every self-signed certificate in this store with a new self-signed certificate that carries the provided
     * issuer details, so that a Certificate Signing Request generated from it identifies this organisation.
     *
     * Each new certificate is signed with the private key of the entry it replaces, and keeps that key pair. Its issuer
     * and subject are both the XMPP domain as common name, with the provided details. Entries of which the certificate
     * is not self-signed are left unchanged.
     *
     * The change is persisted. When it cannot be completed, the store is reloaded from disk, discarding any change made
     * in memory.
     *
     * @param organizationalUnit the organisational unit (OU) of the issuer (must not be null).
     * @param organization the organisation (O) of the issuer (must not be null).
     * @param city the locality (L) of the issuer (must not be null).
     * @param state the state or province (ST) of the issuer (must not be null).
     * @param countryCode the two-letter country code (C) of the issuer (must not be null).
     * @throws CertificateStoreConfigException if the certificates could not be replaced, or the change could not be persisted
     * @throws CertificateStoreReadOnlyException if the stores are read-only
     * @throws NullPointerException if any argument is null
     */
    public synchronized void updateIssuerOfSelfSignedCertificates( String organizationalUnit, String organization, String city, String state, String countryCode ) throws CertificateStoreConfigException
    {
        Objects.requireNonNull( organizationalUnit, "Argument 'organizationalUnit' cannot be null." );
        Objects.requireNonNull( organization, "Argument 'organization' cannot be null." );
        Objects.requireNonNull( city, "Argument 'city' cannot be null." );
        Objects.requireNonNull( state, "Argument 'state' cannot be null." );
        Objects.requireNonNull( countryCode, "Argument 'countryCode' cannot be null." );
        checkWritable();

        final String domain = XMPPServer.getInstance().getServerInfo().getXMPPDomain();

        final X500NameBuilder builder = new X500NameBuilder();
        // Added as an encoded value, as Bouncy Castle refuses a String longer than 64 characters (the RFC 5280 upper
        // bound for a common name), but an XMPP domain name can be longer (OF-3484). The encoding is the same either way.
        builder.addRDN( BCStyle.CN, new DERUTF8String( domain ) );
        builder.addRDN( BCStyle.OU, organizationalUnit );
        builder.addRDN( BCStyle.O, organization );
        builder.addRDN( BCStyle.L, city );
        builder.addRDN( BCStyle.ST, state );
        builder.addRDN( BCStyle.C, countryCode );

        try
        {
            for ( final String alias : Collections.list( store.aliases() ) )
            {
                final X509Certificate certificate = (X509Certificate) store.getCertificate( alias );

                // Update only self-signed certificates.
                if ( CertificateManager.isSelfSignedCertificate( certificate ) )
                {
                    final PrivateKey privateKey = (PrivateKey) store.getKey( alias, configuration.getPassword() );
                    final PublicKey publicKey = certificate.getPublicKey();

                    final String signAlgorithm = "SHA256WITH" + publicKey.getAlgorithm();

                    // Regenerate the self-signed certificate, with the new details as both issuer and subject.
                    final Set<String> sanDnsNames = CertificateManager.determineSubjectAlternateNameDnsNameValues();
                    final X509Certificate newCertificate = CertificateManager.createX509V3Certificate( new KeyPair( publicKey, privateKey ), REISSUED_SELF_SIGNED_CERTIFICATE_VALIDITY_DAYS, builder, builder, domain, signAlgorithm, sanDnsNames );
                    store.setKeyEntry( alias, privateKey, configuration.getPassword(), new X509Certificate[] { newCertificate } );
                }
            }

            persist();
        }
        catch ( CertificateStoreReadOnlyException e )
        {
            throw e; // persist() has already restored the store from its file; report the refusal as such.
        }
        catch ( CertificateStoreConfigException | IOException | GeneralSecurityException | RuntimeException e )
        {
            reload(); // reset state of the store.
            throw new CertificateStoreConfigException( "Unable to update the issuer of the self-signed certificates in an identity store.", e );
        }
    }

    /**
     * Returns a new public &amp; private key with the specified algorithm (e.g. DSA, RSA, etc.).
     *
     * @param algorithm DSA, RSA, etc.
     * @param keySize the desired key size. This is an algorithm-specific metric, such as modulus length, specified in number of bits.
     * @return a new public &amp; private key with the specified algorithm (e.g. DSA, RSA, etc.).
     * @throws GeneralSecurityException if the supplied algorithm does not have a key-pair generator
     */
    protected static synchronized KeyPair generateKeyPair( String algorithm, int keySize ) throws GeneralSecurityException
    {
        final KeyPairGenerator generator;
        generator = KeyPairGenerator.getInstance( algorithm, PROVIDER );
        generator.initialize( keySize, new SecureRandom() );
        return generator.generateKeyPair();
    }

    /**
     * Verifies that the subject of the certificate matches the domain of this XMPP service.
     *
     * @param certificate The certificate to verify (cannot be null)
     * @return true when the certificate subject is this domain, otherwise false.
     */
    public static boolean isForThisDomain( X509Certificate certificate )
    {
        final String domainName = XMPPServer.getInstance().getServerInfo().getXMPPDomain();

        final List<String> serverIdentities = CertificateManager.getServerIdentities( certificate );
        for ( String identity : serverIdentities )
        {
            if ( DNSUtil.isNameCoveredByPattern( domainName, identity ) )
            {
                return true;
            }
        }

        Log.info( "The supplied certificate chain does not cover the domain of this XMPP service ('" + domainName + "'). Instead, it covers " + Arrays.toString( serverIdentities.toArray(new String[0]) ) );
        return false;
    }

    /**
     * Generates an alias that is currently unused in this store.
     *
     * @return An alias (never null).
     * @throws CertificateStoreConfigException if a unique alias could not be generated
     */
    protected synchronized String generateUniqueAlias() throws CertificateStoreConfigException
    {
        final String domain = XMPPServer.getInstance().getServerInfo().getXMPPDomain();
        int index = 1;
        String alias = domain + "_" + index;
        try
        {
            while ( store.containsAlias( alias ) )
            {
                index = index + 1;
                alias = domain + "_" + index;
            }
            return alias;
        }
        catch ( KeyStoreException e )
        {
            throw new CertificateStoreConfigException( "Unable to generate a unique alias for this identity store.", e );
        }
    }

    /**
     * Removes all entries that reflect the local domain.
     *
     * This method iterates over all entries, and removes those that match the domain of this server.
     *
     * Note that the changes are not persisted by this method (as it is expected to be used in tandem with an insert.
     * @throws KeyStoreException if the key store could not be updated
     */
    protected synchronized void removeAllDomainEntries() throws KeyStoreException
    {
        final String domainName = XMPPServer.getInstance().getServerInfo().getXMPPDomain();

        final Set<String> toDelete = new HashSet<>();
        for ( final String alias : Collections.list( store.aliases() ) )
        {
            final Certificate certificate = store.getCertificate( alias );
            if ( !( certificate instanceof X509Certificate ) )
            {
                continue;
            }

            for ( String identity : CertificateManager.getServerIdentities( (X509Certificate) certificate ) )
            {
                if ( DNSUtil.isNameCoveredByPattern( domainName, identity ) )
                {
                    toDelete.add( alias );
                    break;
                }
            }
        }

        for ( final String alias : toDelete )
        {
            store.deleteEntry( alias );
        }
    }
}
