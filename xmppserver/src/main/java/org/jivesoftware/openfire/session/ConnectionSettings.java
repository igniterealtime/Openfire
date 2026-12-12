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
package org.jivesoftware.openfire.session;

import org.jivesoftware.util.JiveGlobals;
import org.jivesoftware.util.SystemProperty;

import java.time.Duration;
import java.time.temporal.ChronoUnit;

public final class ConnectionSettings {

    private ConnectionSettings() {
    }

    public static final class Client {

        public static final String SOCKET_ACTIVE = "xmpp.socket.plain.active";
        public static final String PORT = "xmpp.socket.plain.port";
        public static final SystemProperty<Duration> IDLE_TIMEOUT_PROPERTY = SystemProperty.Builder.ofType(Duration.class)
            .setKey("xmpp.client.idle")
            .setDefaultValue(Duration.ofMinutes(6))
            .setMinValue(Duration.ofMillis(-1))
            .setChronoUnit(ChronoUnit.MILLIS)
            .setDynamic(Boolean.TRUE)
            .build();

        public static final SystemProperty<Boolean> KEEP_ALIVE_PING_PROPERTY = SystemProperty.Builder.ofType(Boolean.class)
            .setKey("xmpp.client.idle.ping")
            .setDefaultValue(Boolean.TRUE)
            .setDynamic(Boolean.TRUE)
            .build();

        public static final SystemProperty<Boolean> STREAM_LIMITS_ADVERTISEMENT_DISABLED = SystemProperty.Builder.ofType(Boolean.class)
            .setKey("xmpp.client.limits.advertisement.disabled")
            .setDefaultValue(false)
            .setDynamic(true)
            .build();

        public static final String TLS_POLICY = "xmpp.client.tls.policy";
        public static final String OLD_SSLPORT = "xmpp.socket.ssl.port";
        public static final SystemProperty<Boolean> ENABLE_OLD_SSLPORT_PROPERTY = SystemProperty.Builder.ofType(Boolean.class)
            .setKey("xmpp.socket.ssl.active")
            .setDefaultValue(Boolean.TRUE)
            .setDynamic(Boolean.FALSE)
            .build();

        public static final String AUTH_PER_CLIENTCERT_POLICY = "xmpp.client.cert.policy";

        public static final String COMPRESSION_SETTINGS = "xmpp.client.compression.policy";
        public static final String LOGIN_ALLOWED = "xmpp.client.login.allowed";
        public static final String LOGIN_BLOCKED = "xmpp.client.login.blocked";
        public static final String LOGIN_ANONYM_ALLOWED = "xmpp.client.login.allowedAnonym";

        public static final String MAX_THREADS = "xmpp.client.processing.threads";

        public static final SystemProperty<Duration> PREAUTH_TIMEOUT_PROPERTY = SystemProperty.Builder.ofType(Duration.class)
            .setKey("xmpp.client.preauth.timeout")
            .setDefaultValue(Duration.ofMinutes(5))
            .setMinValue(Duration.ofMillis(-1))
            .setChronoUnit(ChronoUnit.MILLIS)
            .setDynamic(Boolean.TRUE)
            .build();

        /**
         * Used to configure throttling at the network level
         *
         * @deprecated not implemented for Netty as this uses max of 1 message per read instead
         */
        public static final String MAX_READ_BUFFER = "xmpp.client.maxReadBufferSize";

        public static final String MAX_THREADS_SSL = "xmpp.client_ssl.processing.threads";
        public static final String MAX_READ_BUFFER_SSL = "xmpp.client_ssl.maxReadBufferSize";
        public static final String TLS_ALGORITHM = "xmpp.socket.ssl.algorithm";
    }

    public static final class Server {

        public static final SystemProperty<Boolean> STREAM_LIMITS_ADVERTISEMENT_DISABLED = SystemProperty.Builder.ofType(Boolean.class)
            .setKey("xmpp.server.limits.advertisement.disabled")
            .setDefaultValue(false)
            .setDynamic(true)
            .build();
        public static final String SOCKET_ACTIVE = "xmpp.server.socket.active";
        public static final String PORT = "xmpp.server.socket.port";
        public static final String OLD_SSLPORT = "xmpp.server.socket.ssl.port";
        public static final String ENABLE_OLD_SSLPORT = "xmpp.server.socket.ssl.active";
        public static final String REMOTE_SERVER_PORT = "xmpp.server.socket.remotePort";
        public static final String SOCKET_READ_TIMEOUT = "xmpp.server.read.timeout";

        public static final String QUEUE_MAX_THREADS = "xmpp.server.outgoing.max.threads";
        public static final String QUEUE_MIN_THREADS = "xmpp.server.outgoing.min.threads";
        public static final String QUEUE_SIZE = "xmpp.server.outgoing.queue";

        /**
         * Whether a remote server may reuse the stream ID of the previous stream when it restarts the stream on an
         * outgoing server connection, after TLS or SASL negotiation. RFC 6120 requires a new stream ID. When this is
         * true, such a stream is accepted, and the session of the previous stream continues on it. When this is false,
         * such a stream is refused.
         *
         * Openfire versions before 5.2.0 reuse the stream ID when they restart the stream after SASL negotiation on an
         * incoming server connection, so with false, Openfire cannot authenticate with SASL EXTERNAL to servers that
         * run those versions.
         */
        public static final SystemProperty<Boolean> OUTGOING_ACCEPT_REUSED_STREAM_ID = SystemProperty.Builder.ofType(Boolean.class)
            .setKey("xmpp.server.outgoing.accept-reused-stream-id")
            .setDefaultValue(true)
            .setDynamic(true)
            .build();

        public static final String DIALBACK_ENABLED = "xmpp.server.dialback.enabled";
        public static final String TLS_POLICY = "xmpp.server.tls.policy";

        /**
         * The time allowed for a TLS handshake on a server-to-server connection, outbound and inbound, after which the
         * connection is closed. The default is that of the TLS implementation. On an outbound connection, the wait for
         * the session allows at least this time for the handshake.
         */
        public static final SystemProperty<Duration> TLS_HANDSHAKE_TIMEOUT = SystemProperty.Builder.ofType(Duration.class)
            .setKey("xmpp.server.tls.handshake-timeout")
            .setDefaultValue(Duration.ofSeconds(10))
            .setMinValue(Duration.ofSeconds(1))
            .setChronoUnit(ChronoUnit.MILLIS)
            .setDynamic(true)
            .build();

        /**
         * @deprecated Use {@link org.jivesoftware.openfire.spi.ConnectionListener#acceptSelfSignedCertificates()} and {@link org.jivesoftware.openfire.spi.ConnectionListener#setAcceptSelfSignedCertificates(boolean)} instead.
         */
        @Deprecated(forRemoval = true, since = "5.1.0")
        public static final String TLS_ACCEPT_SELFSIGNED_CERTS = "xmpp.server.certificate.accept-selfsigned";

        /**
         * @deprecated Redundant - setting this property does not seem to have a meaningful effect.
         */
        @Deprecated(forRemoval = true, since = "5.1.0") // Remove in or after Openfire 5.2.0
        public static final String TLS_CERTIFICATE_VERIFY = "xmpp.server.certificate.verify";

        /**
         * @deprecated Use {@link org.jivesoftware.openfire.spi.ConnectionListener#verifyCertificateValidity()} and {@link org.jivesoftware.openfire.spi.ConnectionListener#setVerifyCertificateValidity(boolean)} instead.
         */
        @Deprecated(forRemoval = true, since = "5.1.0")
        public static final String TLS_CERTIFICATE_VERIFY_VALIDITY = "xmpp.server.certificate.verify.validity";

        /**
         * @deprecated This property is unused.
         */
        @Deprecated(forRemoval = true, since = "5.1.0") // Remove in or after Openfire 5.2.0
        public static final String TLS_CERTIFICATE_ROOT_VERIFY = "xmpp.server.certificate.verify.root";

        /**
         * @deprecated Redundant - setting this property does not seem to have a meaningful effect.
         */
        @Deprecated(forRemoval = true, since = "5.1.0") // Remove in or after Openfire 5.2.0
        public static final String TLS_CERTIFICATE_CHAIN_VERIFY = "xmpp.server.certificate.verify.chain";

        public static final String TLS_ON_PLAIN_DETECTION_ALLOW_NONDIRECTTLS_FALLBACK = "xmpp.server.tls.on-plain-detection-allow-nondirecttls-fallback";

        /**
         * Only verify revocation status of end-entity (leaf) certificates.
         *
         * This avoids issues with chains where CRL information isn't accessible
         * for intermediate certificates.
         */
        public static final SystemProperty<Boolean> REVOCATION_CHECK_ONLY_END_ENTITY = SystemProperty.Builder.ofType(Boolean.class)
            .setKey("xmpp.socket.ssl.certificate.revocation.only-end-entity")
            .setDefaultValue(false)
            .setDynamic(true)
            .build();

        /**
         * Allow validation to continue if revocation information is unavailable.
         *
         * This prevents failures when OCSP/CRL servers are unreachable or when revocation
         * information isn't available for some certificates.
         */
        public static final SystemProperty<Boolean> REVOCATION_SOFT_FAIL = SystemProperty.Builder.ofType(Boolean.class)
            .setKey("xmpp.socket.ssl.certificate.revocation.soft-fail")
            .setDefaultValue(false)
            .setDynamic(true)
            .build();

        public static final String COMPRESSION_SETTINGS = "xmpp.server.compression.policy";

        public static final String PERMISSION_SETTINGS = "xmpp.server.permission";
        public static final String AUTH_PER_CLIENTCERT_POLICY = "xmpp.server.cert.policy";
        public static final String ALLOW_ANONYMOUS_OUTBOUND_DATA = "xmpp.server.allow-anonymous-outbound-data";

        /**
         * How much time the server will wait without receiving an inbound message until it is classed as an idle connection
         * and closed.
         */
        public static final SystemProperty<Duration> IDLE_TIMEOUT_PROPERTY = SystemProperty.Builder.ofType(Duration.class)
            .setKey("xmpp.server.session.idle")
            .setDefaultValue(Duration.ofMillis(JiveGlobals.getIntProperty("xmpp.server.idle", (int) Duration.ofMinutes(30).toMillis()))) // OF-3089: Use a fallback to a property name that was used by mistake in some versions of Openfire
            .setMinValue(Duration.ofMillis(-1))
            .setChronoUnit(ChronoUnit.MILLIS)
            .setDynamic(Boolean.TRUE)
            .build();

        public static final String STRICT_CERTIFICATE_VALIDATION = "xmpp.socket.ssl.certificate.strict-validation";
    }

    public static final class Multiplex {
        public static final String SOCKET_ACTIVE = "xmpp.multiplex.socket.active";
        public static final String PORT = "xmpp.multiplex.socket.port";

        public static final String TLS_POLICY = "xmpp.multiplex.tls.policy";
        public static final String COMPRESSION_SETTINGS = "xmpp.multiplex.compression.policy";

        public static final String OLD_SSLPORT = "xmpp.multiplex.ssl.port";
        public static final String ENABLE_OLD_SSLPORT = "xmpp.multiplex.ssl.active";
        public static final String MAX_THREADS ="xmpp.multiplex.processing.threads";
        public static final String MAX_THREADS_SSL = "xmpp.multiplex.ssl.processing.threads";
        public static final String AUTH_PER_CLIENTCERT_POLICY = "xmpp.multiplex.cert.policy";

        /**
         * How much time the server will wait without receiving an inbound message until it is classed as an idle connection
         * and closed.
         */
        public static final SystemProperty<Duration> IDLE_TIMEOUT_PROPERTY = SystemProperty.Builder.ofType(Duration.class)
            .setKey("xmpp.multiplex.idle")
            .setDefaultValue(Duration.ofMinutes(5))
            .setMinValue(Duration.ofMillis(-1))
            .setChronoUnit(ChronoUnit.MILLIS)
            .setDynamic(Boolean.TRUE)
            .build();
    }

    public static final class Component {
        public static final String SOCKET_ACTIVE = "xmpp.component.socket.active";
        public static final String PORT = "xmpp.component.socket.port";
        public static final String OLD_SSLPORT = "xmpp.component.ssl.port";
        public static final SystemProperty<Boolean> ENABLE_OLD_SSLPORT_PROPERTY = SystemProperty.Builder.ofType(Boolean.class)
            .setKey("xmpp.component.ssl.active")
            .setDefaultValue(Boolean.TRUE)
            .setDynamic(Boolean.FALSE)
            .build();
        public static final String MAX_THREADS = "xmpp.component.processing.threads";
        public static final String MAX_THREADS_SSL = "xmpp.component.ssl.processing.threads";
        public static final String AUTH_PER_CLIENTCERT_POLICY = "xmpp.component.cert.policy";
        public static final String TLS_POLICY = "xmpp.component.tls.policy";
        public static final String COMPRESSION_SETTINGS = "xmpp.component.compression.policy";

        /**
         * How much time the server will wait without receiving an inbound message until it is classed as an idle connection
         * and closed.
         */
        public static final SystemProperty<Duration> IDLE_TIMEOUT_PROPERTY = SystemProperty.Builder.ofType(Duration.class)
            .setKey("xmpp.component.idle")
            .setDefaultValue(Duration.ofMinutes(6))
            .setMinValue(Duration.ofMillis(-1))
            .setChronoUnit(ChronoUnit.MILLIS)
            .setDynamic(Boolean.TRUE)
            .build();
    }
}
