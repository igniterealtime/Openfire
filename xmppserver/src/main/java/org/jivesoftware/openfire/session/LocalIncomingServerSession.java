/*
 * Copyright (C) 2005-2008 Jive Software, 2016-2026 Ignite Realtime Foundation. All rights reserved.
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

import org.dom4j.*;
import org.dom4j.io.XMPPPacketReader;
import org.jivesoftware.openfire.streammanagement.AnsweringStreamManager;
import org.jivesoftware.openfire.Connection;
import org.jivesoftware.openfire.SessionManager;
import org.jivesoftware.openfire.StreamID;
import org.jivesoftware.openfire.auth.UnauthorizedException;
import org.jivesoftware.openfire.event.ServerSessionEventDispatcher;
import org.jivesoftware.openfire.net.SaslStreamFeatures;
import org.jivesoftware.openfire.nio.XMLLightweightParser;
import org.jivesoftware.openfire.server.ServerDialback;
import org.jivesoftware.openfire.server.ServerDialbackErrorException;
import org.jivesoftware.openfire.server.ServerDialbackKeyInvalidException;
import org.jivesoftware.openfire.streammanagement.StreamManager;
import org.jivesoftware.util.StreamErrorException;
import org.jivesoftware.util.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.StreamError;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * Server-to-server communication is done using two TCP connections between the servers. One
 * connection is used for sending packets while the other connection is used for receiving packets.
 * The {@code IncomingServerSession} represents the connection to a remote server that will only
 * be used for receiving packets.<p>
 *
 * Currently only the Server Dialback method is being used for authenticating the remote server.
 * Once the remote server has been authenticated incoming packets will be processed by this server.
 * It is also possible for remote servers to authenticate more domains once the session has been
 * established. For optimization reasons the existing connection is used between the servers.
 * Therefore, the incoming server session holds the list of authenticated domains which are allowed
 * to send packets to this server.<p>
 *
 * Using the Server Dialback method it is possible that this server may also act as the
 * Authoritative Server. This implies that an incoming connection will be established with this
 * server for authenticating a domain. This incoming connection will only last for a brief moment
 * and after the domain has been authenticated the connection will be closed and no session will
 * exist.
 *
 * @author Gaston Dombiak
 */
public class LocalIncomingServerSession extends LocalServerSession implements IncomingServerSession {
    
    private static final Logger Log = LoggerFactory.getLogger(LocalIncomingServerSession.class);

    /**
     * List of domains, subdomains and virtual hostnames of the remote server that were
     * validated with this server. The remote server is allowed to send packets to this
     * server from any of the validated domains.
     */
    private final Set<String> validatedDomains = ConcurrentHashMap.newKeySet();

    /**
     * The first domain that was validated for this session, and how it was authenticated. Set once, and kept when that
     * domain is removed from the validated domains.
     *
     * Set by the thread that processes data from the remote server, and read by other threads, such as the one of a
     * connection on which the stream of this session is resumed.
     */
    private final AtomicReference<DomainAuthentication> firstAuthentication = new AtomicReference<>();

    /**
     * The stream ID that Openfire sent in the stream header on the current connection of this session. This is the
     * stream ID of this session, unless its stream was resumed on a connection of which the stream header carried the
     * stream ID of another session.
     *
     * Set by the thread of the connection on which the stream is resumed, and read by other threads.
     */
    private volatile StreamID connectionStreamID;

    /**
     * Domains or subdomain of this server that was used by the remote server
     * when validating the new connection. This information is useful to prevent
     * many connections from the same remote server to the same local domain.
     */
    private String localDomain = null;
    
    /**
     * Default domain, as supplied in stream header typically.
     */
    private String fromDomain = null;

    /**
     * Creates a new session that will receive packets. The new session will be authenticated
     * before being returned. If the authentication process fails then the answer will be
     * {@code null}.<p>
     *
     * @param serverName hostname of this server.
     * @param xpp XML parse that is providing data from the new established connection with the remote server.
     * @param connection the new established connection with the remote server.
     * @param directTLS true of connections are immediately encrypted (as opposed to plain text / startls).
     * @return a new session that will receive packets or null if a problem occurred while
     *         authenticating the remote server or when acting as the Authoritative Server during
     *         a Server Dialback authentication process.
     * @throws org.xmlpull.v1.XmlPullParserException if an error occurs while parsing the XML.
     * @throws java.io.IOException if an input/output error occurs while using the connection.
     */
    public static LocalIncomingServerSession createSession(String serverName, XmlPullParser xpp,
                                                           Connection connection, boolean directTLS, boolean doNotSendXMPPStream) throws XmlPullParserException, IOException {

        String version = xpp.getAttributeValue("", "version");
        String fromDomain = xpp.getAttributeValue("", "from");
        String toDomain = xpp.getAttributeValue("", "to");
        int[] serverVersion = version != null ? Session.decodeVersion(version) : new int[] {0,0};

        if (toDomain == null) {
            toDomain = serverName;
        }

        boolean hasCertificates = false;
        try {
            hasCertificates = !connection.getConfiguration().getIdentityStore().getAllCertificates().isEmpty();
        }
        catch (Exception e) {
            Log.error("Unable to find any content in the identity store. This connection won't be able to support TLS.", e);
        }

        if (!hasCertificates && connection.getConfiguration().getTlsPolicy() == Connection.TLSPolicy.required) {
            Log.error("Server session rejected. TLS is required but no certificates " +
                "were created.");
            return null;
        }

        // Retrieve list of namespaces declared in current element (OF-2556)
        connection.setAdditionalNamespaces(XMPPPacketReader.getPrefixedNamespacesOnCurrentElement(xpp));

        try {
            // Get the stream ID for the new session
            StreamID streamID = SessionManager.getInstance().nextStreamID();
            // Create a server Session for the remote server
            LocalIncomingServerSession session = SessionManager.getInstance().createIncomingServerSession(connection, streamID, fromDomain);
            Log.debug("Creating new session with stream ID '{}' for local '{}' to peer '{}'.", streamID, toDomain, fromDomain);

            // The peer can hint at the identity it intends to authenticate as (XEP-0388). This is an unverified claim.
            session.setClaimedIdentity(Session.detectClaimedIdentity(xpp).orElse(null)); // This duplicates the 'fromDomain' parsing above. Added for consistency with LocalClientSession.

            if (doNotSendXMPPStream) {
                session.setLocalDomain(serverName);
                return session;
            }

            // Send the stream header
            final Element stream = DocumentHelper.createElement(QName.get("stream", "stream", "http://etherx.jabber.org/streams"));
            final Document document = DocumentHelper.createDocument(stream);
            document.setXMLEncoding(StandardCharsets.UTF_8.toString());
            stream.add(Namespace.get("", "jabber:server"));
            if (ServerDialback.isEnabled() || ServerDialback.isEnabledForSelfSigned()) {
                stream.add(Namespace.get("db", "jabber:server:dialback"));
            }
            stream.addAttribute("from", toDomain);
            if (fromDomain != null) {
                stream.addAttribute("to", fromDomain);
            }
            stream.addAttribute("id", streamID.getID());

            // OF-443: Not responding with a 1.0 version in the stream header when federating with older
            // implementations appears to reduce connection issues with those domains (patch by Marcin Cieślak).
            if (serverVersion[0] >= 1) {
                stream.addAttribute("version", "1.0");
            }

            if (serverVersion[0] >= 1) {
                Log.trace("Remote server is XMPP 1.0 compliant so offer TLS and SASL to establish the connection (and server dialback)");

                final Element features = DocumentHelper.createElement(QName.get("features", "stream", "http://etherx.jabber.org/streams"));
                stream.add(features);

                if (!directTLS
                    && (connection.getConfiguration().getTlsPolicy() == Connection.TLSPolicy.required || connection.getConfiguration().getTlsPolicy() == Connection.TLSPolicy.optional)
                    && !connection.getConfiguration().getIdentityStore().getAllCertificates().isEmpty()
                ) {
                    final Element starttls = DocumentHelper.createElement(QName.get("starttls", "urn:ietf:params:xml:ns:xmpp-tls"));
                    if (connection.getConfiguration().getTlsPolicy() == Connection.TLSPolicy.required) {
                        starttls.addElement("required");
                    } else if (!ServerDialback.isEnabled()) {
                        Log.debug("Server dialback is disabled so TLS is required");
                        starttls.addElement("required");
                    }
                    features.add(starttls);
                }

                // Always delegate the rest (SASL, dialback, limits) to the single feature builder. It self-guards on
                // session.isEncrypted(), so this is correct whether we're still plaintext (STARTTLS not yet negotiated)
                // or already encrypted (directTLS, or STARTTLS post-negotiation calling this same method separately).
                for (Element feature : session.getAvailableStreamFeatures()) {
                    features.add(feature);
                }
            } else {
                Log.debug("Don't offer stream-features to pre-1.0 servers, as it confuses them. Sending features to Openfire < 3.7.1 confuses it too - OF-443)");
            }

            final String withoutClosing = StringUtils.asUnclosedStream(document);

            Log.trace("Outbound stream & feature advertisement: {}", withoutClosing);
            connection.deliverRawText(withoutClosing);

            Log.trace("Set the domain or subdomain of the local server targeted by the remote server: {}", serverName);
            session.setLocalDomain(serverName);
            return session;
        }
        catch (Exception e) {
            Log.error("Error establishing connection from remote server: {}", connection, e);
            connection.close(new StreamError(StreamError.Condition.internal_server_error));
            return null;
        }
    }


    public LocalIncomingServerSession(String serverName, Connection connection, StreamID streamID, String fromDomain) {
        super(serverName, connection, streamID);
        this.fromDomain = fromDomain;
        this.connectionStreamID = streamID;
    }
    
    public String getDefaultIdentity() {
        return this.fromDomain;
    }

    @Override
    boolean canDeliver(@Nonnull final Packet stanza) {
        return true;
    }


    @Override
    void deliver(Packet packet) throws UnauthorizedException {
        // Do nothing
    }

    /**
     * Processes a dialback request (a 'db:result' element) that the remote server sent on the stream of this session.
     *
     * A session is authenticated for one domain of the remote server. A request from that domain, or the first request
     * on the session, is validated, and when the validation fails, the underlying TCP connection may be closed. A request
     * from another domain, on a session that already authenticated one, is for a further domain on the same stream
     * (sender multiplexing, XEP-0220 section 2.6.1). Such a request is first checked against the configuration of this
     * server, and refused with the dialback error that applies: 'item-not-found' for a target domain that is not hosted
     * here, or 'policy-violation' when the configuration does not allow the request. When it passes those checks, it is
     * refused with a 'resource-constraint' dialback error, which asks the remote server to establish a new connection for
     * that domain (XEP-0220 section 2.5). Each of these dialback errors leaves the stream open for the domain that is
     * already authenticated. Domains are compared in their prepared form (see {@link JID#domainprep(String)}), so that a
     * domain written in another case is the same domain.
     *
     * The key is verified with the stream ID that Openfire sent in the stream header on the current connection
     * ({@link #getConnectionStreamID()}), with which the remote server generated it (XEP-0185). A domain that was
     * validated for this session already can be validated again.
     *
     * Once the domain is validated and the success is reported to the peer, the session is reported to server session
     * event listeners as created (see {@link ServerSessionEventDispatcher}).
     *
     * @param dbResult the DOM stanza requesting the domain validation.
     * @return true if the requested domain was valid, or the request was refused while keeping the stream open.
     */
    public boolean validateSubsequentDomain(Element dbResult) {
        final String requested = dbResult.attributeValue("from");
        final boolean additionalDomain = !validatedDomains.isEmpty() && !isValidatedDomainInPreparedForm(requested);

        final DomainPair domainPair = new DomainPair(getServerName(), fromDomain);
        ServerDialback method = new ServerDialback(getConnection(), domainPair);
        try {
            if (additionalDomain) {
                // OF-3470: each domain of a remote server gets a connection of its own (XEP-0220 section 2.5).
                final String recipient;
                try {
                    recipient = method.checkRequest(dbResult);
                } catch (StreamErrorException e) {
                    if (e.getStreamError().getCondition() != StreamError.Condition.policy_violation) {
                        throw e;
                    }
                    // OF-3470: a refusal by configuration is a dialback error here, so that the stream stays open for the domain that is already authenticated.
                    throw new ServerDialbackErrorException(dbResult.attributeValue("to"), requested, policyViolation(e.getStreamError().getText()), e);
                }
                throw new ServerDialbackErrorException(recipient, requested, new PacketError(PacketError.Condition.resource_constraint, PacketError.Type.wait, "This connection is already authenticated for another domain. Use a new connection for this domain."));
            }

            final String recipient = method.validateRemoteDomain(dbResult, getConnectionStreamID());
            final String remoteDomain = dbResult.attributeValue("from");

            // Add the validated domain as a valid domain. Do this before notifying the remote domain of success! (OF-2626)
            setAuthenticationMethod(AuthenticationMethod.DIALBACK);
            addValidatedDomain(remoteDomain, AuthenticationMethod.DIALBACK);

            // Report success to the peer.
            final Namespace ns = Namespace.get("db", "jabber:server:dialback");
            final Document outbound = DocumentHelper.createDocument();
            final Element root = outbound.addElement("root");
            root.add(ns);
            final Element result = root.addElement(QName.get("result", ns));
            result.addAttribute("from", recipient);
            result.addAttribute("to", remoteDomain);
            result.addAttribute("type", "valid");

            // The namespace was already defined in a parent element that was sent earlier. Strip it from the XML.
            final String send = result.asXML().replaceAll(ns.asXML(), "").replace("  "," ");
            getConnection().deliverRawText(send);

            ServerSessionEventDispatcher.dispatchLifecycleEvent(this, ServerSessionEventDispatcher.EventType.session_created);
            return true;
        } catch (StreamErrorException e) {
            Log.info("Unable to validate domain '{}' (full stack trace is logged on debug level): {}", requested, e.getStreamError().getText());
            Log.debug("Unable to validate domain '{}'", requested, e);
            getConnection().deliverRawText(e.getStreamError().toXML());

            // Close the underlying connection. OF-2425: made non-resumable first, so that the session is ended rather than kept for resumption.
            markNonResumable();
            getConnection().close();
        } catch (ServerDialbackErrorException e) {
            Log.debug("Unable to validate domain '{}' on incoming server session {}, which is authenticated for {}: {}", requested, getStreamID(), validatedDomains, e.getError().getText());
            Log.trace("Unable to validate domain '{}'", requested, e);

            // OF-3470: the error declares the 'db' prefix itself, as the stream header declares it only when dialback is enabled.
            getConnection().deliverRawText(e.toXML().asXML());
            if (additionalDomain) {
                // OF-3470: refusing a further domain leaves the stream open for the domain that is already authenticated.
                return true;
            }
        } catch (ServerDialbackKeyInvalidException e) {
            Log.debug( "Dialback key is invalid. Sending verification result to remote domain." );

            // The namespace was already defined in a parent element that was sent earlier. Strip it from the XML.
            final Namespace ns = Namespace.get("db", "jabber:server:dialback");
            final String send = e.toXML().asXML().replaceAll(ns.asXML(), "").replace("  "," ");
            getConnection().deliverRawText(send);
            Log.debug( "Close the underlying connection as key verification failed." );
            // OF-2425: made non-resumable first, so that the session is ended rather than kept for resumption.
            markNonResumable();
            getConnection().close();
        }
        return false;
    }

    /**
     * Returns whether the domain is one of the validated domains of this session, when both are compared in their
     * prepared form (see {@link JID#domainprep(String)}).
     *
     * @param domain the domain to look up, as the remote server wrote it.
     * @return true if the domain was validated for this session, false if it was not, or is not a valid domain.
     */
    private boolean isValidatedDomainInPreparedForm(@Nullable final String domain) {
        if (domain == null) {
            return false;
        }
        final String prepared;
        try {
            prepared = JID.domainprep(domain);
        } catch (IllegalArgumentException e) {
            Log.trace("Domain '{}' is not a valid domain, and is not taken to be a validated domain of incoming server session {}.", domain, getStreamID(), e);
            return false;
        }
        for (final String validated : validatedDomains) {
            try {
                if (prepared.equals(JID.domainprep(validated))) {
                    return true;
                }
            } catch (IllegalArgumentException e) {
                Log.trace("Validated domain '{}' of incoming server session {} is not a valid domain, and is skipped in the comparison.", validated, getStreamID(), e);
            }
        }
        return false;
    }

    /**
     * Creates a 'policy-violation' error, which {@link PacketError.Condition} of the Tinder version in use does not offer.
     *
     * @param text a description of the error, or null.
     * @return the error.
     */
    private static PacketError policyViolation(@Nullable final String text) {
        final String ns = "urn:ietf:params:xml:ns:xmpp-stanzas";
        final Element error = DocumentHelper.createElement("error");
        error.addAttribute("type", "cancel");
        error.addElement(QName.get("policy-violation", ns));
        if (text != null) {
            error.addElement(QName.get("text", ns)).setText(text);
        }
        return new PacketError(error);
    }

    /**
     * Returns true if the specified domain has been validated for this session. The remote
     * server should send a "db:result" packet for registering new subdomains or even
     * virtual hosts.<p>
     *
     * In the spirit of being flexible we allow remote servers to not register subdomains
     * and even so consider subdomains that include the server domain in their domain part
     * as valid domains.
     *
     * @param domain the domain to validate.
     * @return true if the specified domain has been validated for this session.
     */
    public boolean isValidDomain(String domain) {
        // Check if the specified domain is contained in any of the validated domains
        for (String validatedDomain : getValidatedDomains()) {
            if (domain.equals(validatedDomain)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns a collection with all the domains, subdomains and virtual hosts that where
     * validated. The remote server is allowed to send packets from any of these domains,
     * subdomains and virtual hosts.
     *
     * @return domains, subdomains and virtual hosts that where validated.
     */
    public Collection<String> getValidatedDomains() {
        return Collections.unmodifiableCollection(validatedDomains);
    }

    /**
     * Adds a new validated domain, subdomain or virtual host to the list of
     * validated domains for the remote server.
     *
     * When this is the first domain that is validated for the session, it is recorded as such
     * ({@link #getFirstAuthentication()}), together with the authentication method of the session at the time of this
     * invocation, which is null when none was set yet. {@link #addValidatedDomain(String, AuthenticationMethod)} names
     * the method explicitly.
     *
     * @param domain the new validated domain, subdomain or virtual host to add.
     */
    public void addValidatedDomain(@Nonnull final String domain) {
        addValidatedDomain(domain, getAuthenticationMethod());
    }

    /**
     * Adds a new validated domain, subdomain or virtual host to the list of validated domains for the remote server,
     * which was authenticated with the provided method.
     *
     * When this is the first domain that is validated for the session, it is recorded as such, together with the
     * method ({@link #getFirstAuthentication()}). This does not set the authentication method of the session
     * ({@link #setAuthenticationMethod(AuthenticationMethod)}).
     *
     * @param domain the new validated domain, subdomain or virtual host to add.
     * @param method the method with which the domain was authenticated (null when it is not known).
     */
    public void addValidatedDomain(@Nonnull final String domain, @Nullable final AuthenticationMethod method) {
        if (validatedDomains.add(domain)) {
            if (firstAuthentication.compareAndSet(null, new DomainAuthentication(domain, method))) {
                Log.debug("Domain '{}' is the first that is validated for session with stream ID '{}', using authentication method {}.", domain, getStreamID(), method);
            }
            // Set the first validated domain as the address of the session
            if (validatedDomains.size() < 2) {
                setAddress(new JID(null, domain, null));
            }
            setStatus(Status.AUTHENTICATED);
            // Register the new validated domain for this server session in SessionManager
            SessionManager.getInstance().registerIncomingServerSession(domain, this);
        }
    }

    /**
     * Creates the session for the stream that the remote server restarts on the connection of this session, after SASL
     * negotiation succeeded on it. The restarted stream gets a new stream ID, as RFC 6120 § 6.4.6 requires. The new
     * session takes over what was negotiated on this one: its validated domains, its authentication method, the record
     * of its first authentication ({@link #getFirstAuthentication()}), the local domain and the identity that the remote
     * server claimed. The new session is registered under the new stream ID, and this session is then unregistered, so
     * that the validated domains remain registered throughout. This session is unregistered also when registering the
     * new one fails.
     *
     * @return the session for the restarted stream.
     * @throws UnauthorizedException if the server is not initialised.
     */
    @Nonnull
    public LocalIncomingServerSession createSessionForRestartedStream() throws UnauthorizedException
    {
        final SessionManager sessionManager = SessionManager.getInstance();
        final StreamID restartedStreamID = sessionManager.nextStreamID();
        final LocalIncomingServerSession restarted = sessionManager.createIncomingServerSession(conn, restartedStreamID, fromDomain);
        restarted.setLocalDomain(localDomain);
        restarted.setClaimedIdentity(getClaimedIdentity().orElse(null));
        if (authenticationMethod != null) {
            restarted.setAuthenticationMethod(authenticationMethod);
        }
        restarted.firstAuthentication.set(firstAuthentication.get());
        // OF-3447: register before unregistering, so that blocking a domain in between cannot miss this connection.
        // Unregister also when registering fails, as the connection's close listener now refers to the new session.
        try {
            validatedDomains.forEach(restarted::addValidatedDomain);
        } finally {
            sessionManager.unregisterIncomingServerSession(streamID);
        }
        Log.debug("Session with stream ID '{}' of validated domain(s) {} continues as session with stream ID '{}', as the remote server restarted the stream after SASL negotiation.", streamID, validatedDomains, restartedStreamID);
        return restarted;
    }

    /**
     * Returns the first domain that was validated for this session, and the method with which it was authenticated.
     * This does not change after that, also when that domain is removed from the validated domains, or other domains
     * are validated with another method. It is the domain that the remote server authenticated as, which can differ
     * from the domain that it claimed in its stream header ({@link #getDefaultIdentity()}).
     *
     * @return the authentication of the first validated domain, or null when no domain was validated yet.
     */
    @Nullable
    public DomainAuthentication getFirstAuthentication() {
        return firstAuthentication.get();
    }

    /**
     * A domain of the remote server that was validated for a session, and the method with which it was authenticated.
     *
     * @param domain the domain that was validated (never null).
     * @param method the method with which the domain was authenticated (null when it is not known).
     */
    public record DomainAuthentication(@Nonnull String domain, @Nullable AuthenticationMethod method) {}

    /**
     * Returns the stream ID that Openfire sent in the stream header on the current connection of this session. The
     * remote server uses it to generate the dialback keys that it sends on that connection (XEP-0185).
     *
     * This is the stream ID of this session ({@link #getStreamID()}), which identifies the session, also in the SM-ID of
     * its stream and in its registrations. When the stream of this session is resumed on another connection, it is the
     * stream ID of the session that provided that connection, as the stream header on that connection carried that ID.
     *
     * @return the stream ID of the stream header on the current connection (never null).
     */
    @Nonnull
    public StreamID getConnectionStreamID() {
        return connectionStreamID;
    }

    /**
     * Reattaches this session to the connection of another session, as {@link LocalSession#reattach(LocalSession, long)}
     * describes. From then on, dialback on that connection uses the stream ID of the stream header on it
     * ({@link #getConnectionStreamID()}), while this session keeps its own stream ID and validated domains. This session
     * reports the authentication method with which the remote server authenticated on that connection, which is that of
     * the other session.
     *
     * @param connectionProvider Session from which to obtain the connection from.
     * @param h the sequence number of the last handled stanza sent over the former stream
     */
    @Override
    public void reattach(LocalSession connectionProvider, long h) {
        final StreamID streamIdOfConnection = connectionProvider instanceof LocalIncomingServerSession serverSession ? serverSession.getConnectionStreamID() : connectionProvider.getStreamID();
        final AuthenticationMethod method = connectionProvider instanceof LocalServerSession provider ? provider.getAuthenticationMethod() : null;
        Log.debug("Session with stream ID '{}' is resumed on the connection of session with stream ID '{}', authenticated with {}. Dialback on that connection uses stream ID '{}'. Validated domains are kept: {}", getStreamID(), connectionProvider.getStreamID(), method, streamIdOfConnection, validatedDomains);
        this.connectionStreamID = streamIdOfConnection;
        if (method != null) {
            // OF-2425: The method was cleared when the former connection closed (LocalServerSession#setStatus).
            setAuthenticationMethod(method);
        }
        super.reattach(connectionProvider, h);
    }

    /**
     * Removes the previously validated domain from the list of validated domains. The remote
     * server will no longer be able to send packets from the removed domain, subdomain or
     * virtual host.
     *
     * @param domain the domain, subdomain or virtual host to remove from the list of
     *        validated domains.
     */
    public void removeValidatedDomain(@Nonnull final String domain) {
        validatedDomains.remove(domain);
        // Unregister the validated domain for this server session in SessionManager
        SessionManager.getInstance().unregisterIncomingServerSession(domain, this);
    }

    /**
     * Returns the domain or subdomain of the local server used by the remote server
     * when validating the session. This information is only used to prevent many
     * connections from the same remote server to the same domain or subdomain of
     * the local server.
     *
     * @return the domain or subdomain of the local server used by the remote server
     *         when validating the session.
     */
    @Override
    public String getLocalDomain() {
        return localDomain;
    }

    /**
     * Sets the domain or subdomain of the local server used by the remote server when asking
     * to validate the session. This information is only used to prevent many connections from
     * the same remote server to the same domain or subdomain of the local server.
     *
     * @param domain the domain or subdomain of the local server used when validating the
     *        session.
     */
    public void setLocalDomain(String domain) {
        localDomain = domain;
    }

    /**
     * Verifies the received key sent by the remote server. This server is trying to generate
     * an outgoing connection to the remote server and the remote server is reusing an incoming
     * connection for validating the key.
     *
     * @param doc the received Element that contains the key to verify.
     */
    public void verifyReceivedKey(Element doc) {
        ServerDialback.verifyReceivedKey(doc, getConnection());
    }

    /**
     * Get XEP-0198 Stream manager for session. On this type of session, Openfire answers requests of the peer.
     *
     * @return The StreamManager for the session.
     */
    @Override
    public AnsweringStreamManager getStreamManager() {
        // OF-2425: StreamManager#forSession creates an AnsweringStreamManager for this type of session.
        return (AnsweringStreamManager) super.getStreamManager();
    }

    @Override
    public List<Element> getAvailableStreamFeatures()
    {
        final List<Element> result = new LinkedList<>();

        // If authentication has not happened yet, include available authentication mechanisms.
        if (!isAuthenticated()) {
            SaslStreamFeatures.appendSASLFeatures(this, result);
        }

        // Include Stream Compression Mechanism
        if (conn.getConfiguration().getCompressionPolicy() != Connection.CompressionPolicy.disabled && !conn.isCompressed()) {
            final Element compression = DocumentHelper.createElement(QName.get("compression", "http://jabber.org/features/compress"));
            compression.addElement("method").addText("zlib");
            result.add(compression);
        }

        // Offer server dialback whenever it's enabled outright, or enabled as a fallback for self-signed certificates, as long as no domain has validated yet.
        if ((ServerDialback.isEnabled() || ServerDialback.isEnabledForSelfSigned()) && validatedDomains.isEmpty()) {
            final Element dialback = DocumentHelper.createElement(QName.get("dialback", "urn:xmpp:features:dialback"));
            dialback.addElement("errors");
            result.add(dialback);
        }

        // OF-2425: Also offered before authentication, as dialback authenticates without restarting the stream.
        if (StreamManager.SERVER_ACTIVE.getValue()) {
            result.add(DocumentHelper.createElement(QName.get("sm", StreamManager.NAMESPACE_V2)));
            result.add(DocumentHelper.createElement(QName.get("sm", StreamManager.NAMESPACE_V3)));
        }

        if (!ConnectionSettings.Server.STREAM_LIMITS_ADVERTISEMENT_DISABLED.getValue()) {
            final Element limits = DocumentHelper.createElement(QName.get("limits", "urn:xmpp:stream-limits:0"));
            limits.addElement("max-bytes").addText(String.valueOf(XMLLightweightParser.XMPP_PARSER_BUFFER_SIZE.getValue()));
            final Duration timeout = ConnectionSettings.Server.IDLE_TIMEOUT_PROPERTY.getValue();
            if (!timeout.isNegative() && !timeout.isZero()) {
                limits.addElement("idle-seconds").addText(String.valueOf(timeout.toSeconds()));
            }
            result.add(limits);
        }
        return result;
    }

    @Override
    public String toString()
    {
        return this.getClass().getSimpleName() +"{" +
            "address=" + address +
            ", streamID=" + streamID +
            ", status=" + status +
            ", isEncrypted=" + isEncrypted() +
            ", isDetached=" + isDetached() +
            ", authenticationMethod=" + authenticationMethod +
            ", localDomain=" + localDomain +
            ", defaultIdentity=" + fromDomain +
            ", validatedDomains=" + validatedDomains.stream().collect( Collectors.joining( ", ", "{", "}")) +
            '}';
    }
}
