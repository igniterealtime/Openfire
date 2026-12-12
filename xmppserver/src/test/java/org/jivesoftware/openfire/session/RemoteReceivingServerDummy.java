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

import org.dom4j.*;
import org.jivesoftware.openfire.Connection;
import org.jivesoftware.util.StringUtils;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Provides a network entity that mimics the behavior of a remote XMPP server, when accepting a socket connection.
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class RemoteReceivingServerDummy extends AbstractRemoteServerDummy implements AutoCloseable
{
    private ServerSocket server;

    private Thread acceptThread;
    private Acceptor acceptor = new Acceptor();

    private ExecutorService processingService;

    /**
     * Start accepting socket connections.
     *
     * The port on which socket connections are accepted is automatically allocated. Use {@link #getPort()} to obtain it.
     */
    public void open() throws Exception
    {
        if (server != null) {
            throw new IllegalStateException("Server already open.");
        }

        server = new ServerSocket(0);

        processingService = Executors.newCachedThreadPool();

        acceptThread = new Thread(acceptor);
        acceptThread.start();
    }

    /**
     * Stops accepting socket connections and halts processing of data.
     */
    @Override
    public void close() throws Exception
    {
        stopAcceptThread();

        stopProcessingService();

        if (server != null) {
            server.close();
            server = null;
        }
    }

    /**
     * Get the port on which this instance is accepting sockets.
     *
     * @return a port number.
     */
    public int getPort() throws IOException
    {
        if (server == null) {
            throw new IllegalStateException("Server not yet running. Did you call 'open()'?");
        }
        return server.getLocalPort();
    }

    public void stopAcceptThread() throws InterruptedException
    {
        acceptor.stop();
        acceptThread.interrupt();
        acceptThread.join(SO_TIMEOUT.multipliedBy(20).toMillis());

        final Thread.State finalState = acceptThread.getState();
        if (finalState != Thread.State.TERMINATED) {
            if (doLog) System.err.println("Accept thread not terminating after it was stopped. Current state: " + finalState);
            if (doLog) Arrays.stream(acceptThread.getStackTrace()).forEach(System.err::println);
        }
        acceptThread = null;
    }

    public synchronized void stopProcessingService() throws InterruptedException
    {
        processingService.shutdown();

        /* This is graceful, but takes a lot of time when combining all unit test executions.
        final Instant end = Instant.now().plus(SO_TIMEOUT.multipliedBy(20));
        while (Instant.now().isBefore(end) && !processingService.isTerminated()) {
            Thread.sleep(SO_TIMEOUT.dividedBy(10).toMillis());
        } */

        if (!processingService.isTerminated()) {
            processingService.shutdownNow();
        }
    }

    private class Acceptor implements Runnable
    {
        boolean shouldStop = false;

        void stop() {
            log("Start stopping accepting connections.");
            shouldStop = true;
            try {
                server.close();
                log("Closed server accepting connections.");
            } catch (IOException e) {
                e.printStackTrace();
            }
        }

        @Override
        public void run()
        {
            log("Start accepting socket connections.");
            while (!shouldStop) {
                try {
                    log("Waiting for new socket.");

                    server.setSoTimeout((int)SO_TIMEOUT.toMillis());
                    final Socket socket = server.accept();
                    log("Accepted new socket connection.");

                    processingService.submit(new SocketProcessor(socket));
                } catch (Throwable t) {
                    // Log exception only when not cleanly closed.
                    if (acceptThread != null && !acceptThread.isInterrupted() && !shouldStop) {
                        if (!(t instanceof SocketTimeoutException)) { // Ignore SO_TIMEOUT when not stopping.
                            t.printStackTrace();
                        }
                    } else {
                        log("Stop accepting (interrupted?).");
                        break;
                    }
                }
            }
            log("Stopped socket accepting connections.");
        }
    }

    private class SocketProcessor implements Runnable
    {
        private Socket socket;
        private OutputStream os;
        private InputStream is;
        private boolean isAuthenticated = false;

        /**
         * To speed up the test execution, SO_TIMEOUT (the socket read timeout) has been set to a low value. When negotiating Server Dialback, a second
         * socket connection is used. XMPP session establishment on the first socket connection is paused while the Server Dialback negotiation takes
         * place. This can easily cause the SO_TIMEOUT to run out. To prevent issues, this implementation allows for reads of the first socket connection
         * to time out for a certain number of times, before treating this as a terminal exception.
         */
        private int allowableSocketTimeouts = 0;

        /**
         * The ID of the stream that this instance most recently opened.
         */
        private String streamId;

        private SocketProcessor(Socket socket) throws IOException
        {
            log("New session on socket.");

            if (socket instanceof SSLSocket) {
                allowableSocketTimeouts = 10; // A new TLS-connection has been observed to require some extra time (when Dialback-over-TLS is happening).
            }
            this.socket = socket;
            os = socket.getOutputStream();
            is = socket.getInputStream();
        }

        public synchronized void send(final String data) throws IOException
        {
            if (!responseDelay.isZero()) {
                try {
                    Thread.sleep(responseDelay.toMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Interrupted while delaying a response.");
                }
            }
            log("# send from remote to Openfire" + (socket instanceof SSLSocket ? " (encrypted)" : ""));
            log(data);
            log("");
            os.write(data.getBytes());
            os.flush();
        }

        @Override
        public void run()
        {
            log("Start reading from socket.");
            try {
                final ByteBuffer buffer = ByteBuffer.allocate(1024*16);
                ReadableByteChannel channel = Channels.newChannel(is);
                do {
                    try {
                        while (!processingService.isShutdown() && channel.read(buffer) >= 0) {
                            buffer.flip();
                            String read = StandardCharsets.UTF_8.decode(buffer).toString();
                            buffer.compact();
                            // Ugly hack to get Dialback to work.
                            if (read.startsWith("<db:") && !read.contains("xmlns:db=")) {
                                read = read.replaceFirst(" ", " xmlns:db=\"jabber:server:dialback\" ");
                                log("# recv (Hacked inbound stanza to include Dialback namespace declaration)" + (socket instanceof SSLSocket ? " (encrypted)" : ""));
                            } else {
                                log("# recv from Openfire" + (socket instanceof SSLSocket ? " (encrypted)" : ""));
                            }
                            log(read);
                            log("");

                            // THIS CONTROLS THE REMOTE SERVER TLS / AUTH RESPONSES
                            if (read.startsWith("<stream:error ") && read.endsWith("</stream:stream>")) {
                                log("Peer sends a stream error. Can't use this connection anymore.");
                                return;
                            }
                            if (!read.equals("</stream:stream>")) {
                                final Element inbound = parse(read);
                                switch (inbound.getName()) {
                                    case "stream":
                                        switch (streamResponse) {
                                            case CLOSE -> {
                                                socket.close();
                                                return;
                                            }
                                            case STAY_SILENT -> {
                                                continue;
                                            }
                                            case ANSWER_WITHOUT_ID -> {
                                                sendStreamHeader(inbound, false);
                                                send("<stream:error><undefined-condition xmlns='urn:ietf:params:xml:ns:xmpp-streams'/></stream:error></stream:stream>");
                                                socket.close();
                                                return;
                                            }
                                            case ANSWER -> sendStreamHeader(inbound, true);
                                        }
                                        if (streamErrorAfterHeader != null) {
                                            send("<stream:error><" + streamErrorAfterHeader + " xmlns='urn:ietf:params:xml:ns:xmpp-streams'/></stream:error></stream:stream>");
                                            socket.close();
                                            return;
                                        }
                                        sendStreamFeatures();
                                        break;
                                    case "starttls":
                                        sendStartTlsProceed(inbound);
                                        return; // Stop reading from this socket immediately, as it is replaced by a secure socket.
                                    case "auth":
                                        if (streamErrorOnAuth != null) {
                                            send("<stream:error><" + streamErrorOnAuth + " xmlns='urn:ietf:params:xml:ns:xmpp-streams'/></stream:error></stream:stream>");
                                            socket.close();
                                            return;
                                        }
                                        sendAuthResponse(inbound);
                                        break;
                                    case "result":
                                        processDialback(inbound);
                                        break;
                                    case "enable":
                                        if (closeOnStreamManagementEnable && "urn:xmpp:sm:3".equals(inbound.getNamespaceURI())) {
                                            streamManagementEnableReceived = true;
                                            socket.close();
                                            return;
                                        }
                                        log("Received stanza '" + inbound.getName() + "' that I don't know how to respond to.");
                                        break;
                                    default:
                                        log("Received stanza '" + inbound.getName() + "' that I don't know how to respond to.");
                                }
                            }
                        }
                    } catch (SocketTimeoutException e) {
                        allowableSocketTimeouts--;
                        if (allowableSocketTimeouts <= 0) {
                            throw e;
                        }
                    }
                } while (!processingService.isShutdown() && allowableSocketTimeouts > 0);
                log("Ending read loop." + (socket instanceof SSLSocket ? " (encrypted)" : ""));
            } catch (Throwable t) {
                // Log exception only when not cleanly closed.
                if (doLog && !processingService.isShutdown()) {
                    t.printStackTrace();
                }
            } finally {
                log("Stopped reading from socket");
            }
        }

        private synchronized void sendStreamHeader(Element inbound, boolean includeId) throws IOException
        {
            final Document outbound = DocumentHelper.createDocument();
            final Namespace namespace = new Namespace("stream", "http://etherx.jabber.org/streams");
            final Element root = outbound.addElement(QName.get("stream", namespace));
            root.add(Namespace.get("jabber:server"));

            if (!disableDialback) {
                root.add(new Namespace("db", "jabber:server:dialback"));
            }
            root.addAttribute("from", XMPP_DOMAIN);
            root.addAttribute("to", inbound.attributeValue("from", null));
            root.addAttribute("version", "1.0");
            if (includeId) {
                streamId = StringUtils.randomString(5);
                root.addAttribute("id", streamId);
            }

            send(root.asXML().substring(0, root.asXML().indexOf("</stream:stream>")));
        }

        private synchronized void sendStreamFeatures() throws IOException
        {
            final Element stream = DocumentHelper.createElement(QName.get("stream", "stream", "http://etherx.jabber.org/streams"));
            final Document document = DocumentHelper.createDocument(stream);
            final Element features = DocumentHelper.createElement(QName.get("features", "stream", "http://etherx.jabber.org/streams"));
            document.getRootElement().add(features);

            if (!(socket instanceof SSLSocket)) {
                if (encryptionPolicy != Connection.TLSPolicy.disabled) {
                    final Element startTLS = features.addElement(QName.get("starttls", "urn:ietf:params:xml:ns:xmpp-tls"));
                    if (encryptionPolicy == Connection.TLSPolicy.required) {
                        startTLS.addElement("required");
                    }
                }
                if (!isAuthenticated) {
                    if (!disableDialback && encryptionPolicy != Connection.TLSPolicy.required) { // do not offer Dialback if we expect TLS first.
                        features.addElement(QName.get("dialback", "urn:xmpp:features:dialback"));
                        allowableSocketTimeouts = 10; // It's possible that the peer will start dialback. If that's happening, we need to be more forgiving in regard to socket timeouts.
                    }
                }
            } else if (!isAuthenticated) {
                if (!disableDialback) {
                    features.addElement(QName.get("dialback", "urn:xmpp:features:dialback"));
                    allowableSocketTimeouts = 10; // It's possible that the peer will start dialback. If that's happening, we need to be more forgiving in regard to socket timeouts.
                }
                final Element mechanisms = features.addElement(QName.get("mechanisms", "urn:ietf:params:xml:ns:xmpp-sasl"));
                log(((SSLSocket) socket).getSession().getProtocol());
                log(((SSLSocket) socket).getSession().getCipherSuite());

                try {
                    // Throws an exception if the peer (local server) doesn't send a certificate
                    log("" + ((SSLSocket) socket).getSession().getPeerPrincipal());
                    Certificate[] certificates = ((SSLSocket) socket).getSession().getPeerCertificates();
                    if (certificates != null && encryptionPolicy != Connection.TLSPolicy.disabled) {
                        try {
                            ((X509Certificate) certificates[0]).checkValidity(); // first peer certificate will belong to the local server
                            mechanisms.addElement("mechanism").addText("EXTERNAL");
                        } catch (CertificateExpiredException | CertificateNotYetValidException e) {
                            log("local certificate is invalid");
                        }
                    }
                } catch (SSLPeerUnverifiedException e) {
                    log("local certificate is missing/unverified");
                }
            }

            if (closeOnStreamManagementEnable) {
                features.addElement(QName.get("sm", "urn:xmpp:sm:3"));
            }

            final String result = stream.asXML(); // String opening and closing element. Opening element needs to be written by parser, to avoid namespace declaration on child element.
            final String streamStripped = result.substring(result.indexOf('>')+1, result.lastIndexOf("</stream:stream>")).trim();
            send(streamStripped);
        }

        private synchronized void sendStartTlsProceed(Element inbound) throws Exception
        {
            if (encryptionPolicy == Connection.TLSPolicy.disabled || refuseStartTls) {
                final Document outbound = DocumentHelper.createDocument();
                final Namespace namespace = new Namespace("stream", "http://etherx.jabber.org/streams");
                final Element root = outbound.addElement(QName.get("stream", namespace));
                root.add(Namespace.get("jabber:server"));
                root.addElement(QName.get("failure", "urn:ietf:params:xml:ns:xmpp-tls"));

                send(root.asXML().substring(root.asXML().indexOf(">")+1));
                throw new InterruptedIOException("TLS Start received while feature is disabled. Kill the connection");
            }

            final Document outbound = DocumentHelper.createDocument();
            outbound.addElement(QName.get("proceed", "urn:ietf:params:xml:ns:xmpp-tls"));

            send(outbound.getRootElement().asXML());

            log("Replace the socket with one that will do TLS on the next inbound and outbound data");

            final SSLContext sc = SSLContext.getInstance("TLSv1.3");

            sc.init(createKeyManager(generatedPKIX == null ? null : generatedPKIX.getKeyPair(), generatedPKIX == null ? null : generatedPKIX.getCertificateChain()), createTrustManagerThatTrustsAll(), new java.security.SecureRandom());

            final SSLSocket sslSocket = (SSLSocket) sc.getSocketFactory().createSocket(socket, null, true);
            sslSocket.setSoTimeout((int) SO_TIMEOUT.toMillis());
            sslSocket.setUseClientMode(false);

            // Just indicate that we would like to authenticate the client but if client
            // certificates are self-signed or have no certificate chain then we are still
            // good
            sslSocket.setWantClientAuth(true); // DO WE NEED TO BRING THIS INTO OUR LocalOutgoingServerSessionTest MATRIX?

            processingService.submit(new SocketProcessor(sslSocket));
        }

        /**
         * Responds to a SASL auth request with a SASL result indicating that authentication succeeded.
         *
         * Very basic verification is performed by this implementation: if the peer provides a certificate that's not expired, authentication is accepted.
         *
         * If TLS is disabled, this sends an authentication failure response.
         *
         * @param inbound The SASL request to authenticate.
         */
        private synchronized void sendAuthResponse(Element inbound) throws IOException
        {
            if (refuseSaslExternal) {
                final Document outbound = DocumentHelper.createDocument();
                final Element failure = outbound.addElement(QName.get("failure", "urn:ietf:params:xml:ns:xmpp-sasl"));
                failure.addElement(QName.get("not-authorized"));
                send(failure.asXML());
                return;
            }

            if (encryptionPolicy == Connection.TLSPolicy.disabled) {
                isAuthenticated = false;

                final Document outbound = DocumentHelper.createDocument();
                final Element failure = outbound.addElement(QName.get("failure", "urn:ietf:params:xml:ns:xmpp-sasl"));
                failure.addElement(QName.get("not-authorized"));

                send(failure.asXML());
            }

            if (!(socket instanceof SSLSocket)) {
                final Document outbound = DocumentHelper.createDocument();
                final Element failure = outbound.addElement(QName.get("failure", "urn:ietf:params:xml:ns:xmpp-sasl"));
                failure.addElement(QName.get("encryption-required"));

                send(failure.asXML());
            }

            final X509Certificate[] peerCertificates = (X509Certificate[]) ((SSLSocket) socket).getSession().getPeerCertificates();
            if (peerCertificates == null || peerCertificates.length == 0 || Instant.now().isAfter(peerCertificates[0].getNotAfter().toInstant()) || Instant.now().isBefore(peerCertificates[0].getNotBefore().toInstant())) {
                final Document outbound = DocumentHelper.createDocument();
                final Element failure = outbound.addElement(QName.get("failure", "urn:ietf:params:xml:ns:xmpp-sasl"));
                failure.addElement(QName.get("not-authorized"));

                send(failure.asXML());
            }


            isAuthenticated = true;
            final Document root = DocumentHelper.createDocument();
            root.addElement(QName.get("success", "urn:ietf:params:xml:ns:xmpp-sasl"));
            send(root.getRootElement().asXML());
        }

        /**
         * Responds to a Dialback request with a Dialback result indicating that authentication succeeded.
         *
         * Proper Dialback should first verify with an Authoritive Server from the remote domain. This method skips that,
         * and authenticates blindly.
         *
         * @param inbound The Dialback request to authenticate.
         */
        private synchronized void processDialback(Element inbound) throws IOException
        {
            allowableSocketTimeouts = 10;

            if (disableDialback) {
                final Document outbound = DocumentHelper.createDocument();
                final Namespace namespace = new Namespace("stream", "http://etherx.jabber.org/streams");
                final Element root = outbound.addElement(QName.get("stream", namespace));
                root.add(Namespace.get("jabber:server"));
                final Element error = root.addElement(QName.get("error", "stream", "http://etherx.jabber.org/streams"));
                error.addElement(QName.get("unsupported-stanza-type", "urn:ietf:params:xml:ns:xmpp-streams"));

                send(root.asXML().substring(root.asXML().indexOf(">")+1));
                throw new InterruptedIOException("Dialback received while feature is disabled. Kill the connection");
            }

            if (encryptionPolicy == Connection.TLSPolicy.required && !(socket instanceof SSLSocket)) {
                final Document outbound = DocumentHelper.createDocument();
                final Element result = outbound.addElement(QName.get("result", "db", "jabber:server:dialback"));
                result.addAttribute("from", XMPP_DOMAIN);
                result.addAttribute("to", inbound.attributeValue("from", null));
                result.addAttribute("type", "error");
                final Element error = result.addElement("error");
                error.addAttribute("type", "cancel");
                error.addElement("policy-violation", "urn:ietf:params:xml:ns:xmpp-stanzas");

                send(outbound.getRootElement().asXML());
                return; // spec says to not kill the connection.
            }

            if (inbound.getTextTrim().isEmpty()) {
                throw new IllegalStateException("Not supporting processing anything but an initial dialback key submission.");
            }

            // When asked to, ask the Authoritative Server to verify the key, as Dialback does, waiting before and after
            // as a slow link would. Otherwise, skip that check.
            final Consumer<Element> verifier = dialbackVerifier;
            if (verifier != null) {
                try {
                    Thread.sleep(dialbackVerificationDelay.toMillis());
                    final Element verify = DocumentHelper.createElement(QName.get("verify", "db", "jabber:server:dialback"));
                    verify.addAttribute("from", XMPP_DOMAIN);
                    verify.addAttribute("to", inbound.attributeValue("from", null));
                    verify.addAttribute("id", streamId);
                    verify.setText(inbound.getTextTrim());
                    log("# verify key with the Authoritative Server: " + verify.asXML());
                    verifier.accept(verify);
                    Thread.sleep(dialbackVerificationDelay.toMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("Interrupted while verifying the dialback key.");
                }
            }

            // Report the validation result (faked, unless verified above).
            final Document outbound = DocumentHelper.createDocument();
            final Element result = outbound.addElement(QName.get("result", "db", "jabber:server:dialback"));
            result.addAttribute("from", XMPP_DOMAIN);
            result.addAttribute("to", inbound.attributeValue("from", null));
            result.addAttribute("type", refuseDialback ? "invalid" : "valid");

            send(outbound.getRootElement().asXML());
        }
    }
}
