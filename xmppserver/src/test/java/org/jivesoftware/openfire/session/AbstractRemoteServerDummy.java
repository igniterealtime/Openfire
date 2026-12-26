/*
 * Copyright (C) 2023-2026 Ignite Realtime Foundation. All rights reserved.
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
package org.jivesoftware.openfire.session;

import org.dom4j.DocumentException;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.jivesoftware.openfire.Connection;
import org.jivesoftware.openfire.keystore.KeystoreTestUtils;

import javax.annotation.Nullable;
import javax.net.ssl.KeyManager;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;
import java.net.Socket;
import java.security.KeyPair;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AbstractRemoteServerDummy
{
    /**
     * When switched to 'true', most XMPP interaction will be printed to standard-out.
     */
    public static final boolean doLog = false;
    public static long lastLog = System.currentTimeMillis();

    public static final String XMPP_DOMAIN = "remote-dummy.example.org";

    private final static KeystoreTestUtils.ResultHolder SELF_SIGNED_CERTIFICATE;
    private final static KeystoreTestUtils.ResultHolder EXPIRED_SELF_SIGNED_CERTIFICATE;
    private final static KeystoreTestUtils.ResultHolder VALID_CERTIFICATE_CHAIN;
    private final static KeystoreTestUtils.ResultHolder EXPIRED_CERTIFICATE_CHAIN;

    public static final Duration SO_TIMEOUT = Duration.ofMillis(100);
    protected boolean useExpiredEndEntityCertificate;
    protected boolean useSelfSignedCertificate;
    protected boolean disableDialback;
    protected Connection.TLSPolicy encryptionPolicy = Connection.TLSPolicy.optional;
    protected KeystoreTestUtils.ResultHolder generatedPKIX;
    protected String streamErrorAfterHeader;
    protected boolean refuseStartTls;
    protected boolean refuseSaslExternal;
    protected boolean refuseDialback;
    protected String streamErrorOnAuth;
    protected boolean closeOnStreamManagementEnable;
    protected volatile boolean streamManagementEnableReceived;
    protected volatile Duration responseDelay = Duration.ZERO;
    protected volatile Consumer<Element> dialbackVerifier;
    protected volatile Duration dialbackVerificationDelay = Duration.ZERO;

    static {
        // Generating certificates is expensive. For performance, it's best to generate each set once, and then reuse those during the execution of the tests.
        try {
            SELF_SIGNED_CERTIFICATE = KeystoreTestUtils.generateSelfSignedCertificate(XMPP_DOMAIN);
            EXPIRED_SELF_SIGNED_CERTIFICATE = KeystoreTestUtils.generateExpiredSelfSignedCertificate(XMPP_DOMAIN);
            VALID_CERTIFICATE_CHAIN = KeystoreTestUtils.generateValidCertificateChain(XMPP_DOMAIN);
            EXPIRED_CERTIFICATE_CHAIN = KeystoreTestUtils.generateCertificateChainWithExpiredEndEntityCert(XMPP_DOMAIN);
        } catch (Throwable t) {
            throw new IllegalStateException("Unable to setup certificates used by the test implementation.", t);
        }
    }

    /**
     * Logs a message, but only if logging is enabled (which is controlled by the {@link #doLog} field).
     *
     * @param message The message to be logged.
     */
    public static void log(final String message) {
        if (doLog) {
            long delta = System.currentTimeMillis() - lastLog;
            System.out.println(delta + "ms: " + message);
            lastLog = System.currentTimeMillis();
        }
    }

    /**
     * Updates the TLS encryption policy that's observed by this server.
     */
    public void setEncryptionPolicy(Connection.TLSPolicy encryptionPolicy)
    {
        this.encryptionPolicy = encryptionPolicy;
    }

    /**
     * When set to 'true', this instance will identify itself with a TLS certificate that is self-signed.
     *
     * Must be invoked before {@link #preparePKIX()} is invoked.
     *
     * @param useSelfSignedCertificate 'true' to use a self-signed certificate
     */
    public void setUseSelfSignedCertificate(boolean useSelfSignedCertificate)
    {
        if (generatedPKIX != null) {
            throw new IllegalStateException("Cannot change PKIX settings after PKIX has been prepared.");
        }
        this.useSelfSignedCertificate = useSelfSignedCertificate;
    }

    /**
     * When set to 'true', this instance will identify itself with a TLS certificate that is expired (its 'notBefore'
     * and 'notAfter' values define a period of validity that does not include the current date and time).
     *
     * Must be invoked before {@link #preparePKIX()} is invoked.
     *
     * @param useExpiredEndEntityCertificate 'true' to use an expired certificate
     */
    public void setUseExpiredEndEntityCertificate(boolean useExpiredEndEntityCertificate)
    {
        if (generatedPKIX != null) {
            throw new IllegalStateException("Cannot change PKIX settings after PKIX has been prepared.");
        }
        this.useExpiredEndEntityCertificate = useExpiredEndEntityCertificate;
    }

    /**
     * When set to 'true', this instance will NOT advertise support for the Dialback authentication mechanism, and will
     * reject Dialback authentication attempts.
     */
    public void setDisableDialback(boolean disableDialback) {
        this.disableDialback = disableDialback;
    }

    /**
     * Makes this instance identify itself with the given key and certificate chain, instead of one chosen by
     * {@link #preparePKIX()}, for example a chain issued for another domain. Use instead of {@link #preparePKIX()}.
     *
     * @param pkix the key and certificate chain to use.
     */
    public void setPKIX(KeystoreTestUtils.ResultHolder pkix)
    {
        if (generatedPKIX != null) {
            throw new IllegalStateException("PKIX already prepared.");
        }
        this.generatedPKIX = pkix;
    }

    /**
     * How this instance answers a new stream.
     */
    public enum StreamResponse
    {
        /**
         * With a stream header, as a server does.
         */
        ANSWER,

        /**
         * By closing the connection, as a service other than XMPP can do.
         */
        CLOSE,

        /**
         * Not at all, leaving the connection open.
         */
        STAY_SILENT,

        /**
         * With a stream header that has no stream ID, followed by a stream error, as some servers do when they refuse a
         * stream (OF-2692).
         */
        ANSWER_WITHOUT_ID
    }

    protected StreamResponse streamResponse = StreamResponse.ANSWER;

    /**
     * @param streamResponse how this instance answers a new stream.
     */
    public void setStreamResponse(StreamResponse streamResponse)
    {
        this.streamResponse = streamResponse;
    }

    /**
     * When set, this instance answers a new stream with its stream header followed by a stream error with this
     * condition, and then closes the stream, as a server does that refuses the stream (for example with 'host-unknown').
     *
     * @param streamErrorCondition the stream error condition to send, or null to accept streams.
     */
    public void setStreamErrorAfterHeader(String streamErrorCondition)
    {
        this.streamErrorAfterHeader = streamErrorCondition;
    }

    /**
     * When set to 'true', this instance offers STARTTLS, but answers a request to start TLS with a failure.
     *
     * @param refuseStartTls 'true' to refuse STARTTLS when asked.
     */
    public void setRefuseStartTls(boolean refuseStartTls)
    {
        this.refuseStartTls = refuseStartTls;
    }

    /**
     * When set to 'true', this instance offers SASL EXTERNAL as usual, but answers every attempt with a failure, as a
     * server does that does not trust the certificate of its peer.
     *
     * @param refuseSaslExternal 'true' to refuse SASL EXTERNAL.
     */
    public void setRefuseSaslExternal(boolean refuseSaslExternal)
    {
        this.refuseSaslExternal = refuseSaslExternal;
    }

    /**
     * When set to 'true', this instance offers Server Dialback as usual, but answers every dialback key with an
     * 'invalid' result, as a server does that cannot verify its peer.
     *
     * @param refuseDialback 'true' to refuse Server Dialback.
     */
    public void setRefuseDialback(boolean refuseDialback)
    {
        this.refuseDialback = refuseDialback;
    }

    /**
     * When set, this instance answers a SASL authentication attempt with a stream error with this condition, and then
     * closes the stream.
     *
     * @param streamErrorOnAuth the stream error condition to send, or null to process authentication.
     */
    public void setStreamErrorOnAuth(String streamErrorOnAuth)
    {
        this.streamErrorOnAuth = streamErrorOnAuth;
    }

    /**
     * When set to 'true', this instance offers Stream Management (XEP-0198) in its stream features, and closes the
     * connection when it is asked to enable Stream Management, so that the negotiation fails.
     *
     * @param closeOnStreamManagementEnable 'true' to offer Stream Management and close the connection on enable.
     */
    public void setCloseOnStreamManagementEnable(boolean closeOnStreamManagementEnable)
    {
        this.closeOnStreamManagementEnable = closeOnStreamManagementEnable;
    }

    /**
     * Makes this instance wait the given time before it sends each piece of data, as a server does on a slow link that
     * still answers every step of the negotiation.
     *
     * @param responseDelay the time to wait before each send; zero to send at once.
     */
    public void setResponseDelay(Duration responseDelay)
    {
        this.responseDelay = responseDelay;
    }

    /**
     * Makes this instance verify a Server Dialback key with the Authoritative Server before it answers, as a server
     * that implements Server Dialback does: it waits the given time, asks the verifier to verify the key (with a
     * db:verify request, as it would on a connection of its own to the Authoritative Server), then waits the given time
     * again before it sends its answer.
     *
     * @param verifier receives each db:verify request; null to answer without verifying (the default).
     * @param delay the time to wait before the request, and again before the answer.
     */
    public void setDialbackVerification(@Nullable Consumer<Element> verifier, Duration delay)
    {
        this.dialbackVerifier = verifier;
        this.dialbackVerificationDelay = delay;
    }

    /**
     * @return whether this instance was asked to enable Stream Management.
     */
    public boolean isStreamManagementEnableReceived()
    {
        return streamManagementEnableReceived;
    }

    /**
     * Generates KeyPairs and certificates that are used to identify this server using TLS.
     *
     * The data that is generated by this method can be configured by invoking methods such as
     * {@link #setUseSelfSignedCertificate(boolean)} and
     * {@link #setUseExpiredEndEntityCertificate(boolean)}. These must be invoked before invoking #preparePKIX
     */
    public void preparePKIX() throws Exception
    {
        if (generatedPKIX != null) {
            throw new IllegalStateException("PKIX already prepared.");
        }

        if (useSelfSignedCertificate) {
            generatedPKIX = useExpiredEndEntityCertificate ? EXPIRED_SELF_SIGNED_CERTIFICATE : SELF_SIGNED_CERTIFICATE;
        } else {
            generatedPKIX = useExpiredEndEntityCertificate ? EXPIRED_CERTIFICATE_CHAIN : VALID_CERTIFICATE_CHAIN;
        }
    }

    /**
     * Returns the KeyPairs and certificates that are used to identify this server using TLS.
     *
     * @return TLS identification material for this server.
     */
    public KeystoreTestUtils.ResultHolder getGeneratedPKIX() {
        return generatedPKIX;
    }

    /**
     * Parses text as an XML element.
     *
     * When the provided input is an element that is not closed, then a closing element is automatically generated. This
     * helps to parse `stream` elements, that are closed only when the XMPP session ends.
     *
     * @param xml The data to parse
     * @return an XML element
     */
    public static Element parse(final String xml) throws DocumentException
    {
        String toParse = xml.replace("<?xml version=\"1.0\" encoding=\"UTF-8\"?>", "").trim();

        // Verify if xml ends with close tag that matches the first tag.
        final Matcher matcher = Pattern.compile("[A-Za-z:]+").matcher(toParse);
        if (matcher.find()) {
            final String fakeEndTag = "</" + matcher.group() + ">";
            final String emptyElementTagPattern = "<" + matcher.group() + "[^/>]*/>";
            if (!toParse.trim().endsWith(fakeEndTag) && !Pattern.compile(emptyElementTagPattern).matcher(toParse).find()) {
                toParse += fakeEndTag;
            }
        }
        return DocumentHelper.parseText(toParse).getRootElement();
    }

    /**
     * Creates a TrustManager that will blindly accept all certificates.
     */
    public static TrustManager[] createTrustManagerThatTrustsAll()
    {
        // Create a trust manager that does not validate certificate chains
        return new TrustManager[]{
            new X509TrustManager()
            {
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }

                public void checkClientTrusted(X509Certificate[] certs, String authType) throws CertificateException
                {
                    if (Instant.now().isAfter(certs[0].getNotAfter().toInstant()) || Instant.now().isBefore(certs[0].getNotBefore().toInstant())) {
                        throw new CertificateException("Peer certificate is expired.");
                    }
                }

                public void checkServerTrusted(X509Certificate[] certs, String authType) throws CertificateException {
                    if (Instant.now().isAfter(certs[0].getNotAfter().toInstant()) || Instant.now().isBefore(certs[0].getNotBefore().toInstant())) {
                        throw new CertificateException("Peer certificate is expired.");
                    }
                }
            }
        };
    }

    /**
     * Creates a KeyManager that identifies with the provided keyPair and certificate chain.
     */
    public static KeyManager[] createKeyManager(final KeyPair keyPair, final X509Certificate... chain)
    {
        return new KeyManager[]{
            new X509KeyManager()
            {
                @Override
                public String[] getClientAliases(String keyType, Principal[] issuers) {
                    return new String[] { XMPP_DOMAIN };
                }

                @Override
                public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
                    return XMPP_DOMAIN;
                }

                @Override
                public String[] getServerAliases(String keyType, Principal[] issuers) {
                    return new String[] { XMPP_DOMAIN };
                }

                @Override
                public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
                    return XMPP_DOMAIN;
                }

                @Override
                public X509Certificate[] getCertificateChain(String alias) {
                    return chain;
                }

                @Override
                public PrivateKey getPrivateKey(String alias) {
                    return keyPair == null ? null : keyPair.getPrivate();
                }
            }
        };
    }
}
