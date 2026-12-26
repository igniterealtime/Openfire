/*
 * Copyright (C) 2005-2008 Jive Software, 2017-2026 Ignite Realtime Foundation. All rights reserved.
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

package org.jivesoftware.openfire.nio;

import com.google.common.annotations.VisibleForTesting;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.compression.JZlibDecoder;
import io.netty.handler.codec.compression.JZlibEncoder;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.traffic.ChannelTrafficShapingHandler;
import io.netty.util.AttributeKey;
import org.jivesoftware.openfire.Connection;
import org.jivesoftware.openfire.PacketDeliverer;
import org.jivesoftware.openfire.auth.UnauthorizedException;
import org.jivesoftware.openfire.net.AbstractConnection;
import org.jivesoftware.openfire.net.ServerTrafficCounter;
import org.jivesoftware.openfire.net.StanzaHandler;
import org.jivesoftware.openfire.server.diagnostics.AttemptRecorder;
import org.jivesoftware.openfire.session.ConnectionSettings;
import org.jivesoftware.openfire.session.DomainPair;
import org.jivesoftware.openfire.session.LocalSession;
import org.jivesoftware.openfire.session.Session;
import org.jivesoftware.openfire.spi.ConnectionConfiguration;
import org.jivesoftware.openfire.spi.ConnectionType;
import org.jivesoftware.openfire.spi.EncryptionArtifactFactory;
import org.jivesoftware.util.channelbinding.ChannelBindingProviderManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.Packet;
import org.xmpp.packet.StreamError;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLPeerUnverifiedException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.security.cert.Certificate;
import java.time.Duration;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static com.jcraft.jzlib.JZlib.Z_BEST_COMPRESSION;
import static org.jivesoftware.openfire.nio.NettyConnectionHandler.WRITTEN_BYTES;
import static org.jivesoftware.openfire.spi.NettyServerInitializer.TRAFFIC_HANDLER_NAME;

/**
 * Implementation of {@link Connection} interface specific for Netty connections.
 *
 * @author Matthew Vivian
 * @author Alex Gidman
 */
public class NettyConnection extends AbstractConnection
{
    private static final Logger Log = LoggerFactory.getLogger(NettyConnection.class);
    public static final String SSL_HANDLER_NAME = "ssl";
    public static final AttributeKey<DomainPair> DOMAIN_PAIR = AttributeKey.valueOf("OF_OUTBOUND_DOMAIN_PAIR");

    /**
     * The recorder of the outbound server-to-server connection attempt that a channel belongs to, so that the
     * handlers can record the milestones of the attempt without changes to their constructors.
     */
    public static final AttributeKey<AttemptRecorder> ATTEMPT_RECORDER = AttributeKey.valueOf("OF_OUTBOUND_ATTEMPT_RECORDER");

    /**
     * The progress of the negotiation of the outbound server-to-server connection that a channel belongs to, which
     * extends the wait for the session while the negotiation progresses (OF-3515).
     */
    public static final AttributeKey<NegotiationProgress> NEGOTIATION_PROGRESS = AttributeKey.valueOf("OF_OUTBOUND_NEGOTIATION_PROGRESS");
    private final ConnectionConfiguration configuration;
    private final ChannelHandlerContext channelHandlerContext;

    /**
     * Deliverer to use when the connection is closed or was closed when delivering
     * a packet.
     */
    private final PacketDeliverer backupDeliverer;

    private boolean usingSelfSignedCertificate;

    /**
     * Flag that specifies if the connection should be considered closed. Closing a NIO connection
     * is an asynchronous operation so instead of waiting for the connection to be actually closed just
     * keep this flag to avoid using the connection between #close was used and the socket is actually
     * closed.
     */
    private final AtomicReference<State> state = new AtomicReference<>(State.OPEN);
    private boolean isEncrypted = false;

    private ChannelBindingProviderManager channelBindingProviderManager; // TODO allow this to be set for unit testing.

    public NettyConnection(ChannelHandlerContext channelHandlerContext, @Nullable PacketDeliverer packetDeliverer, ConnectionConfiguration configuration ) {
        this.channelHandlerContext = channelHandlerContext;
        this.backupDeliverer = packetDeliverer;
        this.configuration = configuration;
        this.channelBindingProviderManager = ChannelBindingProviderManager.getInstance();
    }

    @Override
    public boolean validate() {
        if (isClosed()) {
            return false;
        }
        deliverRawText(" ");
        return !isClosed();
    }

    /**
     * @return the recorder of the outbound server-to-server connection attempt that this connection belongs to; empty
     *         for any other connection.
     */
    public Optional<AttemptRecorder> getAttemptRecorder() {
        return Optional.ofNullable(channelHandlerContext.channel().attr(ATTEMPT_RECORDER).get());
    }

    /**
     * @return the progress of the negotiation of the outbound server-to-server connection that this connection belongs
     *         to; empty for any other connection.
     */
    public Optional<NegotiationProgress> getNegotiationProgress() {
        return Optional.ofNullable(channelHandlerContext.channel().attr(NEGOTIATION_PROGRESS).get());
    }

    public SocketAddress getPeer() {
        return channelHandlerContext.channel().remoteAddress();
    }

    @Override
    public byte[] getAddress() throws UnknownHostException {
        final SocketAddress remoteAddress = channelHandlerContext.channel().remoteAddress();
        if (remoteAddress == null) throw new UnknownHostException();
        final InetSocketAddress socketAddress = (InetSocketAddress) remoteAddress;
        final InetAddress address = socketAddress.getAddress();
        return address.getAddress();
    }

    @Override
    public String getHostAddress() throws UnknownHostException {
        final SocketAddress remoteAddress = channelHandlerContext.channel().remoteAddress();
        if (remoteAddress == null) throw new UnknownHostException();
        final InetSocketAddress socketAddress = (InetSocketAddress) remoteAddress;
        final InetAddress inetAddress = socketAddress.getAddress();
        return inetAddress.getHostAddress();
    }

    @Override
    public int getRemotePort() {
        final SocketAddress remoteAddress = channelHandlerContext.channel().remoteAddress();
        if (remoteAddress instanceof InetSocketAddress) {
            return ((InetSocketAddress) remoteAddress).getPort();
        }
        return 0;
    }

    @Override
    public int getLocalPort() {
        final SocketAddress localAddress = channelHandlerContext.channel().localAddress();
        if (localAddress instanceof InetSocketAddress) {
            return ((InetSocketAddress) localAddress).getPort();
        }
        return 0;
    }

    @Override
    public String getHostName() throws UnknownHostException {
        final SocketAddress remoteAddress = channelHandlerContext.channel().remoteAddress();
        if (remoteAddress == null) throw new UnknownHostException();
        final InetSocketAddress socketAddress = (InetSocketAddress) remoteAddress;
        final InetAddress inetAddress = socketAddress.getAddress();
        return inetAddress.getHostName();
    }

    @Override
    public Certificate[] getLocalCertificates() {
        SslHandler sslhandler = (SslHandler) channelHandlerContext.channel().pipeline().get(SSL_HANDLER_NAME);

        if (sslhandler != null) {
            return sslhandler.engine().getSession().getLocalCertificates();
        }
        return new Certificate[0];
    }

    @Override
    public Certificate[] getPeerCertificates() {
        SslHandler sslhandler = (SslHandler) channelHandlerContext.channel().pipeline().get(SSL_HANDLER_NAME);
        try {
            if (sslhandler != null) {
                return sslhandler.engine().getSession().getPeerCertificates();
            }
        } catch (SSLPeerUnverifiedException e) {
            if (Log.isTraceEnabled()) {
                // This is perfectly acceptable when mutual authentication is not enforced by Openfire configuration.
                Log.trace("Peer does not offer certificates in session: " + session, e);
            }
        }
        return new Certificate[0];
    }

    @Override
    public Optional<String> getTLSProtocolName() {
        SslHandler sslhandler = (SslHandler) channelHandlerContext.channel().pipeline().get(SSL_HANDLER_NAME);
        if (sslhandler == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(sslhandler.engine().getSession().getProtocol());
    }

    @Override
    public Optional<String> getCipherSuiteName() {
        SslHandler sslhandler = (SslHandler) channelHandlerContext.channel().pipeline().get(SSL_HANDLER_NAME);
        if (sslhandler == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(sslhandler.engine().getSession().getCipherSuite());
    }

    @Override
    public void setUsingSelfSignedCertificate(boolean isSelfSigned) {
        this.usingSelfSignedCertificate = isSelfSigned;
    }

    @Override
    public boolean isUsingSelfSignedCertificate() {
        return usingSelfSignedCertificate;
    }

    @Override
    @Nullable
    public PacketDeliverer getPacketDeliverer() {
        return backupDeliverer;
    }

    @Override
    public void close(@Nullable final StreamError error) {
        if (state.compareAndSet(State.OPEN, State.CLOSED)) {
            Log.trace("Closing {} with optional error: {}", this, error);

            ChannelFuture f;

            if (session != null) {
                // If the stream ended because of an error, it should not be possible to resume it (OF-2751).
                // Exception: if the session is already detached by the time this runs, the error isn't reporting a
                // genuine failure of this stream. It's AnsweringStreamManager#detachIfNeeded() closing a connection that has
                // already been handed off to a newly resumed session, choosing to still send a 'conflict' StreamError
                // only because XEP-0198 §5 recommends that for a superseded former stream that is still open.
                // detachIfNeeded() always detaches the session before closing its connection, so a detached session
                // at this point reliably signals that hand-off, not a failure - and that hand-off must not disable
                // resumption of the very session it's transferring the connection to.
                if (error != null && !session.isDetached()) {
                    session.getStreamManager().formalClose();
                }

                // Ensure that the state of this connection, its session and the Netty Channel are eventually closed.
                session.setStatus(Session.Status.CLOSED);

                // Only attempt to write the stream close if the channel is still active. If connectivity was lost
                // (e.g., the socket was closed by the peer or a network error), the channel will already be inactive
                // and there is no point in attempting a write, as it would only produce noisy ClosedChannelException
                // log entries. The cleanup listeners must still run either way. OF-3195
                if (channelHandlerContext.channel().isActive()) {
                    String rawEndStream = "";
                    if (error != null) {
                        rawEndStream = error.toXML();
                    }
                    rawEndStream += "</stream:stream>";
                    f = channelHandlerContext.writeAndFlush(rawEndStream);
                } else {
                    Log.trace("Channel is no longer active; skipping stream close stanza for {}", this);
                    f = channelHandlerContext.newSucceededFuture();
                }
            } else {
                f = channelHandlerContext.newSucceededFuture();
            }

            f.addListener(e -> Log.trace("Flushed any final bytes, closing connection."))
                .addListener(ChannelFutureListener.CLOSE)
                .addListener(e -> {
                    Log.trace("Notifying close listeners.");
                    notifyCloseListeners()
                        .whenComplete((v,t) -> {
                            closeListeners.clear();
                            if (t != null) {
                                Log.warn("Exception while invoking close listeners for {}", this, t);
                            }
                            completeCloseFuture();
                        });
                })
                .addListener(e -> Log.trace("Finished closing connection."));
        }
    }

    @Override
    public void systemShutdown() {
        close(new StreamError(StreamError.Condition.system_shutdown));
    }

    @Override
    public void reinit(LocalSession owner) {
        super.reinit(owner);
        StanzaHandler stanzaHandler = this.channelHandlerContext.channel().attr(NettyConnectionHandler.HANDLER).get();
        stanzaHandler.setSession(owner);
    }

    @Override
    public boolean isInitialized() {
        return session != null && !isClosed();
    }

    @Override
    public boolean isClosed() {
        return state.get() == State.CLOSED;
    }

    @Override
    public boolean isEncrypted() {
        return isEncrypted;
    }

    public void setEncrypted(boolean encrypted) {
        isEncrypted = encrypted;
    }

    @Override
    public void deliver(Packet packet) throws UnauthorizedException {
        if (isClosed()) {
            if (backupDeliverer != null) {
                backupDeliverer.deliver(packet);
            } else {
                Log.trace("Discarding packet that was due to be delivered on closed connection {}, for which no backup deliverer was configured.", this);
            }
        }
        else {
            boolean errorDelivering = false;
            try {
                channelHandlerContext.writeAndFlush(packet.getElement().asXML())
                    .addListener(l ->
                        updateWrittenBytesCounter(channelHandlerContext)
                    );
                // TODO - handle errors more specifically
                // Currently errors are handled by the default exceptionCaught method (log error, close channel)
                // We can add a new listener to the ChannelFuture f for more specific error handling.
            }
            catch (Exception e) {
                Log.debug("Error delivering packet:\n" + packet, e);
                errorDelivering = true;
            }
            if (errorDelivering) {
                close();
                // Retry sending the packet again. Most probably if the packet is a
                // Message it will be stored offline
                if (backupDeliverer != null) {
                    backupDeliverer.deliver(packet);
                } else {
                    Log.trace("Discarding packet that failed to be delivered to connection {}, for which no backup deliverer was configured.", this);
                }
            }
            else {
                session.incrementServerPacketCount();
            }
        }
    }

    @Override
    public void deliverRawText(String text) {
        if (!isClosed()) {
            Log.trace("Sending: {}", text);
            channelHandlerContext.writeAndFlush(text).addListener(l ->
                updateWrittenBytesCounter(channelHandlerContext)
            );
            // TODO - handle errors more specifically
            // Currently errors are handled by the default exceptionCaught method (log error, close channel)
            // We can add a new listener to the ChannelFuture f for more specific error handling.
        } else {
            Log.debug("Cannot send data to as connection is already closed: " + this);
        }
    }

    /**
     * Updates the system counter of written bytes. This information is used by the "outgoing bytes" statistic.
     *
     * @param ctx the context for the channel writing bytes
     */
    private void updateWrittenBytesCounter(ChannelHandlerContext ctx) {
        ChannelTrafficShapingHandler handler = (ChannelTrafficShapingHandler) ctx.channel().pipeline().get(TRAFFIC_HANDLER_NAME);
        if (handler != null) {
            long currentBytes = handler.trafficCounter().currentWrittenBytes();
            Long prevBytes = ctx.channel().attr(WRITTEN_BYTES).get();
            long delta;
            if (prevBytes == null) {
                delta = currentBytes;
            } else {
                delta = currentBytes - prevBytes;
            }
            ctx.channel().attr(WRITTEN_BYTES).set(currentBytes);
            ServerTrafficCounter.incrementOutgoingCounter(delta);
        }
    }

    public void startTLS(boolean clientMode, boolean directTLS) throws Exception {

        final EncryptionArtifactFactory factory = new EncryptionArtifactFactory( configuration );

        final SslHandler sslHandler;
        if (clientMode) {
            final SslContext sslContext = factory.createClientModeSslContext();

            // OF-2738: the remote XMPP domain is needed for SNI. It is read from a channel attribute (set when the
            // outbound connection is initialised) rather than from the pipeline to prevent an NPE (see OF-3332).
            final DomainPair domainPair = channelHandlerContext.channel().attr(DOMAIN_PAIR).get();
            if (domainPair == null) {
                throw new IllegalStateException("Unable to start TLS in client mode: no remote domain is associated with connection " + this);
            }
            sslHandler = sslContext.newHandler(channelHandlerContext.alloc(), domainPair.getRemote(), getRemotePort());
        } else {
            final SslContext sslContext = factory.createServerModeSslContext(directTLS);
            sslHandler = sslContext.newHandler(channelHandlerContext.alloc());
        }
        applyHandshakeTimeout(sslHandler, configuration);

        // OF-3515: on an outbound server-to-server connection, the handshake that starts now is the next negotiation step, and is allowed its own limit.
        getNegotiationProgress().ifPresent(progress -> progress.stepCompleted(Duration.ofMillis(sslHandler.getHandshakeTimeoutMillis())));

        channelHandlerContext.pipeline().addFirst(SSL_HANDLER_NAME, sslHandler);

        if ( !clientMode && !directTLS ) {
            // Indicate the client that the server is ready to negotiate TLS
            deliverRawText( "<proceed xmlns=\"urn:ietf:params:xml:ns:xmpp-tls\"/>" );
        }
    }

    /**
     * Sets the time allowed for the TLS handshake on a server-to-server connection, in either direction, to
     * {@link ConnectionSettings.Server#TLS_HANDSHAKE_TIMEOUT}. The handshakes of other connection types keep the default
     * of the TLS implementation.
     *
     * @param sslHandler the handler that is to perform the handshake; not yet added to the pipeline.
     * @param configuration the configuration of the connection.
     */
    @VisibleForTesting
    static void applyHandshakeTimeout(@Nonnull final SslHandler sslHandler, @Nullable final ConnectionConfiguration configuration) {
        if (configuration != null && configuration.getType() == ConnectionType.SOCKET_S2S) {
            sslHandler.setHandshakeTimeoutMillis(ConnectionSettings.Server.TLS_HANDSHAKE_TIMEOUT.getValue().toMillis());
        }
    }

    @Override
    public void addCompression() {
        // Inbound traffic only
        if (isEncrypted()) {
            channelHandlerContext.channel().pipeline().addAfter(SSL_HANDLER_NAME, "inboundCompressionHandler", new JZlibDecoder());
        }  else {
            channelHandlerContext.channel().pipeline().addFirst(new JZlibDecoder());
        }
    }

    @Override
    public void startCompression() {
        // Outbound traffic only
        if (isEncrypted()) {
            channelHandlerContext.channel().pipeline().addAfter(SSL_HANDLER_NAME, "outboundCompressionHandler", new JZlibEncoder(Z_BEST_COMPRESSION));
        }  else {
            channelHandlerContext.channel().pipeline().addFirst(new JZlibEncoder(Z_BEST_COMPRESSION));
        }
        // Z_BEST_COMPRESSION is the same level as COMPRESSION_MAX in MINA
    }

    @Override
    public ConnectionConfiguration getConfiguration()
    {
        return configuration;
    }

    @Override
    public boolean isCompressed() {
        return channelHandlerContext.channel().pipeline().get(JZlibDecoder.class) != null;
    }

    @Override
    public Optional<byte[]> getChannelBindingData(@Nonnull final String cbPrefix)
    {
        final SslHandler sslhandler = (SslHandler) channelHandlerContext.channel().pipeline().get(SSL_HANDLER_NAME);
        if (sslhandler == null) {
            return Optional.empty();
        }

        final SSLEngine engine = sslhandler.engine();
        return channelBindingProviderManager.getChannelBinding(cbPrefix, engine);
    }

    @Override
    public Set<String> getSupportedChannelBindingTypes()
    {
        final SslHandler sslhandler = (SslHandler) channelHandlerContext.channel().pipeline().get(SSL_HANDLER_NAME);
        if (sslhandler == null) {
            return Collections.emptySet();
        }
        return channelBindingProviderManager.getSupportedChannelBindingTypes();
    }

    @Override
    public String toString() {
        final SocketAddress peer = channelHandlerContext.channel().remoteAddress();
        return this.getClass().getSimpleName() + "{peer: " + (peer == null ? "(unknown)" : peer) + ", state: " + state + ", session: " + session + ", Netty channel handler context name: " + channelHandlerContext.name() + "}";
    }
}
