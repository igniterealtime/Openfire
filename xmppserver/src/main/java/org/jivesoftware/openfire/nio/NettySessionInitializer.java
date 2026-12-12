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

package org.jivesoftware.openfire.nio;

import com.google.common.annotations.VisibleForTesting;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.string.StringEncoder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.EventExecutorGroup;
import org.dom4j.*;
import org.jivesoftware.openfire.net.RespondingServerStanzaHandler;
import org.jivesoftware.openfire.net.SocketUtil;
import org.jivesoftware.openfire.server.ServerDialback;
import org.jivesoftware.openfire.server.diagnostics.AttemptMilestones;
import org.jivesoftware.openfire.server.diagnostics.AttemptRecorder;
import org.jivesoftware.openfire.session.ConnectionSettings;
import org.jivesoftware.openfire.session.DomainPair;
import org.jivesoftware.openfire.session.LocalOutgoingServerSession;
import org.jivesoftware.openfire.session.LocalSession;
import org.jivesoftware.openfire.spi.ConnectionAcceptor;
import org.jivesoftware.openfire.spi.ConnectionListener;
import org.jivesoftware.openfire.spi.NettyConnectionAcceptor;
import org.jivesoftware.util.JiveGlobals;
import org.jivesoftware.util.NamedThreadFactory;
import org.jivesoftware.util.StringUtils;
import org.jivesoftware.util.SystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import javax.annotation.concurrent.GuardedBy;
import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.jivesoftware.openfire.nio.NettyConnectionHandler.CONNECTION;

/**
 * Initialises an outgoing netty channel for outbound S2S
 */
public class NettySessionInitializer {

    /**
     * The inactivity duration after which a Netty executor can be shutdown gracefully.
     */
    public static final SystemProperty<Duration> GRACEFUL_SHUTDOWN_QUIET_PERIOD = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.socket.netty.graceful-shutdown.quiet-period")
        .setDefaultValue(Duration.ofSeconds(2))
        .setChronoUnit(ChronoUnit.MILLIS)
        .setDynamic(false)
        .build();

    /**
     * The maximum amount of time to wait until a Netty executor is shutdown regardless if a task was submitted during the quiet period.
     */
    public static final SystemProperty<Duration> GRACEFUL_SHUTDOWN_TIMEOUT = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.socket.netty.graceful-shutdown.timeout")
        .setDefaultValue(Duration.ofSeconds(15))
        .setChronoUnit(ChronoUnit.MILLIS)
        .setDynamic(false)
        .build();

    private static final Logger Log = LoggerFactory.getLogger(NettySessionInitializer.class);

    /**
     * EventLoopGroup responsible for non-blocking I/O on established connections, shared by all
     * {@link NettySessionInitializer} instances.
     *
     * This group (often referred to as the "worker" group) handles read/write operations and propagates I/O events
     * through the Netty pipeline for each accepted connection. Handlers running on this group must remain strictly
     * non-blocking to avoid starving the event loop.
     *
     * Lifecycle is managed explicitly via {@link #initializeSharedResources()} and {@link #destroySharedResources()}.
     */
    @GuardedBy("sharedResourceLock")
    private static EventLoopGroup ioWorkerGroup;

    /**
     * Executor group for pipeline handlers that may perform blocking or long-running operations, shared by all
     * {@link NettySessionInitializer} instances.
     *
     * This executor group is used to offload work such as authentication, routing, persistence, or calls into
     * legacy/blocking APIs. Using this group ensures that Netty EventLoop threads remain responsive and dedicated to
     * I/O.
     *
     * Lifecycle is managed explicitly via {@link #initializeSharedResources()} and {@link #destroySharedResources()}.
     */
    @GuardedBy("sharedResourceLock")
    private static EventExecutorGroup blockingHandlerExecutor;

    /**
     * Guards the lifecycle management of shared resources.
     */
    private static final Object sharedResourceLock = new Object();

    /**
     * Initializes the shared Netty thread pools for outbound S2S connections. Should be called once during startup of
     * the corresponding S2S networking code.
     */
    public static void initializeSharedResources()
    {
        synchronized (sharedResourceLock)
        {
            if (ioWorkerGroup != null && !ioWorkerGroup.isShuttingDown())
            {
                Log.warn("initializeSharedResources() called but shared resources are already running. Ignoring.");
                return;
            }
            Log.debug("Initialising shared Netty resources for outbound S2S.");
            final ThreadFactory ioFactory = new NamedThreadFactory("socket_s2s_outbound-worker-", null, false, Thread.NORM_PRIORITY);
            ioWorkerGroup = new MultiThreadIoEventLoopGroup(ioFactory, NioIoHandler.newFactory());

            final int handlerThreads = Math.max(1, Runtime.getRuntime().availableProcessors()) * 2;
            final ThreadFactory handlerFactory = new NamedThreadFactory("socket_s2s_outbound-handler-", null, false, Thread.NORM_PRIORITY);
            blockingHandlerExecutor = new DefaultEventExecutorGroup(handlerThreads, handlerFactory);
            Log.debug("Shared Netty resources for outbound S2S initialised ({} handler threads).", handlerThreads);
        }
    }

    /**
     * Shuts down the shared Netty thread pools for outbound S2S connections. This method blocks until all resources
     * are shut down. Should be called once during shutdown of the corresponding S2S networking code.
     */
    public static void destroySharedResources()
    {
        synchronized (sharedResourceLock) {
            Log.debug("Shutting down shared Netty resources for outbound S2S.");
            if (ioWorkerGroup != null) {
                try {
                    ioWorkerGroup.shutdownGracefully(GRACEFUL_SHUTDOWN_QUIET_PERIOD.getValue().toMillis(), GRACEFUL_SHUTDOWN_TIMEOUT.getValue().toMillis(), TimeUnit.MILLISECONDS)
                        .sync(); // wait until shutdown completes
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    Log.warn("Interrupted while shutting down ioWorkerGroup", e);
                } finally {
                    ioWorkerGroup = null;
                }
            }

            if (blockingHandlerExecutor != null) {
                try {
                    blockingHandlerExecutor.shutdownGracefully(GRACEFUL_SHUTDOWN_QUIET_PERIOD.getValue().toMillis(), GRACEFUL_SHUTDOWN_TIMEOUT.getValue().toMillis(), TimeUnit.MILLISECONDS)
                        .sync(); // wait until shutdown completes
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    Log.warn("Interrupted while shutting down blockingHandlerExecutor", e);
                } finally {
                    blockingHandlerExecutor = null;
                }
            }

            Log.debug("Shared Netty resources for outbound S2S shut down.");
        }
    }

    private final DomainPair domainPair;
    private final int port;

    /**
     * The detached session of which the stream is to be resumed on the new connection, instead of enabling Stream
     * Management on it, or null for a connection that is not used to resume a stream.
     */
    @Nullable
    private final LocalOutgoingServerSession resumeTarget;

    /**
     * The location that the peer named for reconnecting to it to resume a stream (XEP-0198 § 3), which is connected to
     * before any other host of the remote domain, or null when there is none.
     */
    @Nullable
    private final String location;

    private final AttemptRecorder recorder;

    /**
     * The progress of the negotiation on the connections that this initialiser opens (OF-3515).
     */
    private final NegotiationProgress negotiationProgress = new NegotiationProgress();
    private boolean directTLS = false;
    private final AtomicBoolean isStopped = new AtomicBoolean(false);
    private Channel channel;

    /**
     * The handler of the connection that was opened most recently, or null when none was opened yet.
     */
    @Nullable
    @VisibleForTesting
    volatile NettyOutboundConnectionHandler connectionHandler;

    /**
     * Creates an initializer whose connection attempt is recorded by a recorder of its own, which nothing reads, so the
     * S2S connection test and the failed-session page do not show it. Use
     * {@link #NettySessionInitializer(DomainPair, int, AttemptRecorder)} for an attempt that they show.
     *
     * @param domainPair the local and remote domain of the connection.
     * @param port the default port to connect to.
     */
    public NettySessionInitializer(DomainPair domainPair, int port) {
        this(domainPair, port, null, null);
    }

    /**
     * @param domainPair the local and remote domain of the connection.
     * @param port the default port to connect to.
     * @param recorder records the milestones of this connection attempt; made available to the channel's handlers.
     */
    public NettySessionInitializer(DomainPair domainPair, int port, AttemptRecorder recorder) {
        this(domainPair, port, recorder, null, null);
    }

    /**
     * Creates an initialiser for a new connection, which can be used to resume the stream of a detached session. The
     * connection attempt is recorded by a recorder of its own, which nothing reads, so the S2S connection test and the
     * failed-session page do not show it.
     *
     * @param domainPair the local and remote domain for which the connection is opened.
     * @param port default port to use to open the connection.
     * @param resumeTarget the detached session of which the stream is to be resumed on the new connection, instead of
     *                     enabling Stream Management on it, or null when no stream is to be resumed.
     * @param location the location that the peer named for reconnecting to it to resume a stream (XEP-0198 § 3), which
     *                 is connected to before any other host of the remote domain, or null to connect to the hosts of the
     *                 remote domain only (see {@link SocketUtil#createSocketToLocation(String, String, int, Duration, java.util.function.Predicate)}).
     */
    public NettySessionInitializer(DomainPair domainPair, int port, @Nullable LocalOutgoingServerSession resumeTarget, @Nullable String location) {
        this(domainPair, port, new AttemptRecorder(domainPair.getLocal(), domainPair.getRemote()), resumeTarget, location);
    }

    private NettySessionInitializer(DomainPair domainPair, int port, AttemptRecorder recorder, @Nullable LocalOutgoingServerSession resumeTarget, @Nullable String location) {
        this.domainPair = domainPair;
        this.port = port;
        this.recorder = Objects.requireNonNull(recorder, "recorder");
        this.resumeTarget = resumeTarget;
        this.location = location;

        synchronized (sharedResourceLock) {
            if (ioWorkerGroup == null || ioWorkerGroup.isShuttingDown()) {
                // Defensive fallback: shouldn't happen in normal operation if lifecycle is managed correctly.
                Log.warn("Shared Netty resources are not available. This suggests a lifecycle management problem. Please report this as a bug. Resources are started on-demand as a defensive fallback.");
                initializeSharedResources();
            }
        }
    }

    public Future<LocalSession> init(ConnectionListener listener) {
        // Connect to remote server using XMPP 1.0 (TLS + SASL EXTERNAL or TLS + server dialback or server dialback)
        Log.debug( "Creating plain socket connection to a host that belongs to the remote XMPP domain." );
        // Records DNS and the TCP connection. The direct TLS restart in exceptionCaught calls init again, which records
        // the second connection over the first: the page then shows the connection that the session is made on. An
        // attempt to resume a stream records on a recorder that nothing reads, and a connection to the location that the
        // peer named for that is not recorded at all.
        Map.Entry<Socket, Boolean> socketToXmppDomain = null;
        if (location != null) {
            // OF-2425: XEP-0198 § 3: prefer the location that the peer named. If connecting to it fails, the usual connection algorithm applies.
            // OF-2425: never loopback, link-local, unspecified or multicast; private only after a private original connection (see SocketUtil#locationAddressFilter).
            final InetAddress addressOfOriginalConnection = resumeTarget == null ? null : resumeTarget.getStreamManager().getPeerAddress();
            socketToXmppDomain = SocketUtil.createSocketToLocation(domainPair.getRemote(), location, port, LocalOutgoingServerSession.STREAM_MANAGEMENT_NEGOTIATION_TIMEOUT.getValue(), SocketUtil.locationAddressFilter(addressOfOriginalConnection));
            if (socketToXmppDomain == null && Thread.currentThread().isInterrupted()) {
                throw new NetworkEntityUnreachableException("Interrupted while connecting to location '" + location + "' of the XMPP domain '" + domainPair.getRemote() + "'.");
            }
            if (socketToXmppDomain == null) {
                Log.debug("Unable to connect to location '{}' that the peer named for resuming the stream of session {}. Connecting to the hosts of the remote domain of {} instead.", location, resumeTarget, domainPair);
            }
        }
        if (socketToXmppDomain == null && resumeTarget != null) {
            // OF-2425: not longer than the detached session is kept, so that a slow attempt does not take the time of the next one.
            final Duration timeLeft = resumeTarget.getTimeLeftWhileDetached();
            final Duration timeout = timeLeft == null || timeLeft.compareTo(SocketUtil.RESOLUTION_TIMEOUT.getValue()) > 0 ? SocketUtil.RESOLUTION_TIMEOUT.getValue() : timeLeft;
            Log.debug("Connecting to the hosts of the remote domain of {} to resume the stream of session {}, for at most {}.", domainPair, resumeTarget, timeout);
            socketToXmppDomain = SocketUtil.createSocketToXmppDomain(domainPair.getRemote(), port, timeout, recorder);
        } else if (socketToXmppDomain == null) {
            socketToXmppDomain = SocketUtil.createSocketToXmppDomain(domainPair.getRemote(), port, SocketUtil.RESOLUTION_TIMEOUT.getValue(), recorder);
        }

        if ( socketToXmppDomain == null ) {
            throw new NetworkEntityUnreachableException("Cannot establish connection to any host in the XMPP domain '" + domainPair.getRemote() + "'.");
        }
        Socket socket = socketToXmppDomain.getKey();
        this.directTLS = socketToXmppDomain.getValue();
        AttemptRecorder.safely(() -> recorder.directTls(directTLS));

        final SocketAddress socketAddress = socket.getRemoteSocketAddress();
        try {
            //TODO: Finish https://igniterealtime.atlassian.net/browse/OF-2721 by removing the need for an extraneous extra socket at all.
            socket.close();
        } catch (IOException e) {
            Log.warn("Unable to close socket to remote address: {}", socketAddress, e);
            AttemptRecorder.safely(recorder::loggedWarning);
        }

        Log.debug( "Opening a new connection to {} {}.", socketAddress, directTLS ? "using directTLS" : "that is initially not encrypted" );

        try {
            Bootstrap b = new Bootstrap();
            b.group(ioWorkerGroup);
            b.channel(NioSocketChannel.class);
            b.option(ChannelOption.SO_KEEPALIVE, true);
            b.handler(new ChannelInitializer<SocketChannel>() {
                @Override
                public void initChannel(SocketChannel ch) throws Exception {
                    // Disable auto-read to prevent incoming data before pipeline is ready (which leads to race-conditions, sometimes preventing data from a new socket from being processed).
                    ch.config().setAutoRead(false);

                    NettyOutboundConnectionHandler businessLogicHandler = new NettyOutboundConnectionHandler(listener.generateConnectionConfiguration(), domainPair, port, resumeTarget);
                    connectionHandler = businessLogicHandler;

                    // Make the remote domain available for the channel's whole lifetime, independent of pipeline membership, so that
                    // startTLS can obtain it for SNI without racing the removal of the outbound connection handler (OF-3332).
                    ch.attr(NettyConnection.DOMAIN_PAIR).set(domainPair);
                    ch.attr(NettyConnection.ATTEMPT_RECORDER).set(recorder);
                    ch.attr(NettyConnection.NEGOTIATION_PROGRESS).set(negotiationProgress);

                    Duration maxIdleTimeBeforeClosing = businessLogicHandler.getMaxIdleTime().isNegative() ? Duration.ZERO : businessLogicHandler.getMaxIdleTime();

                    ch.pipeline().addLast("idleStateHandler", new IdleStateHandler(maxIdleTimeBeforeClosing.dividedBy(2).toMillis(), 0, 0, TimeUnit.MILLISECONDS));
                    ch.pipeline().addLast("keepAliveHandler", new NettyIdleStateKeepAliveHandler(false));
                    ch.pipeline().addLast(new NettyXMPPDecoder());
                    ch.pipeline().addLast(new StringEncoder(StandardCharsets.UTF_8));
                    ch.pipeline().addLast("tlsAndAutoReadHandler", new ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelActive(ChannelHandlerContext ctx) {
                            if (directTLS) {
                                if (ctx.pipeline().get(SslHandler.class) != null) {
                                    // TLS is already up. This is the post-handshake re-fire. Let it through.
                                    ctx.fireChannelActive();
                                    return;
                                }
                                // First call: TLS not yet established. Defer and suppress propagation.
                                businessLogicHandler.getStanzaHandlerFuture().thenRun(() ->
                                    ctx.channel().eventLoop().execute(() -> {
                                        try {
                                            final NettyConnection connection = ctx.channel().attr(CONNECTION).get();
                                            if (!connection.isEncrypted()) {
                                                connection.startTLS(true, true);
                                                ctx.channel().config().setAutoRead(true);
                                            }
                                            // Do not propagate channelActive here. userEventTriggered will re-fire channelActive
                                            // after the TLS handshake completes, and we'll let that one through above.
                                        } catch (Exception e) {
                                            Log.error("Failed to start DirectTLS on channel {}: {}", ctx.channel(), e.getMessage(), e);
                                            AttemptRecorder.safely(recorder::loggedError);
                                            ctx.channel().close();
                                        }
                                    })
                                );
                                return; // SslHandler not yet present; TLS initiation scheduled above. Suppress propagation until post-handshake re-fire.
                            }

                            // Non-DirectTLS path.
                            businessLogicHandler.getStanzaHandlerFuture().thenRun(() ->
                                ctx.channel().eventLoop().execute(() ->
                                    ctx.channel().config().setAutoRead(true)
                                )
                            );
                            ctx.fireChannelActive();
                        }
                    });
                    ch.pipeline().addLast(blockingHandlerExecutor, "businessLogicHandler", businessLogicHandler);

                    final ConnectionAcceptor connectionAcceptor = listener.getConnectionAcceptor();
                    if (connectionAcceptor instanceof NettyConnectionAcceptor) {
                        ((NettyConnectionAcceptor) connectionAcceptor).getChannelHandlerFactories().forEach(factory -> {
                            try {
                                factory.addNewHandlerTo(ch.pipeline(), blockingHandlerExecutor);
                            } catch (Throwable t) {
                                Log.warn("Unable to add ChannelHandler from '{}' to pipeline of new channel: {}", factory, ch, t);
                                AttemptRecorder.safely(recorder::loggedWarning);
                            }
                        });
                    }
                }

                @Override
                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
                    super.exceptionCaught(ctx, cause);
                    if (exceptionOccurredForDirectTLS(cause)) {
                        if (directTLS &&
                            JiveGlobals.getBooleanProperty(ConnectionSettings.Server.TLS_ON_PLAIN_DETECTION_ALLOW_NONDIRECTTLS_FALLBACK, true) &&
                            cause.getMessage().contains("plaintext connection?")
                        ) {
                            Log.warn("Plaintext detected on a new connection that is was started in DirectTLS mode (socket address: {}). Attempting to restart the connection in non-DirectTLS mode.", domainPair.getRemote());
                            AttemptRecorder.safely(recorder::loggedWarning);
                            directTLS = false;
                            Log.info("Re-establishing connection to {}. Proceeding without directTLS.", domainPair.getRemote());
                            init(listener);
                        }
                    }
                }

                public boolean exceptionOccurredForDirectTLS(Throwable cause) {
                    return cause instanceof SSLException;
                }
            });

            try {
                this.channel = b.connect(socketAddress).sync().channel();
            } catch (final InterruptedException e) {
                throw e;
            } catch (final Exception e) {
                // The probe socket above connected, so TCP was recorded as passed; this is the connection the session
                // uses, made again, and it failed, so it is recorded in place of the probe.
                if (socketAddress instanceof InetSocketAddress address) {
                    AttemptRecorder.safely(() -> {
                        final AttemptMilestones.Tcp failed = SocketUtil.connectionFailed(address, e);
                        if (failed != null) {
                            recorder.tcp(failed);
                        }
                    });
                }
                throw e;
            }

            // Make sure we free up resources (worker group MultiThreadIoEventLoopGroup) when the channel is closed. A close
            // that this initialiser did not start is recorded as the connection closing.
            this.channel.closeFuture().addListener(future -> {
                if (!isStopped.get()) {
                    AttemptRecorder.safely(recorder::connectionClosed);
                }
                stop();
            });

            // When using directTLS a Netty SSLHandler is added to the pipeline from instantiation. This initiates the TLS handshake, and as such we do not need to send an opening stream element.
            // The opening stream element will be sent by the StanzaHandler once TLS has been negotiated.
            if (!directTLS) {
                // Start the session negotiation for startTLS
                sendOpeningStreamHeader(channel);
            }

            return waitForSession(channel);
        } catch (InterruptedException e) {
            // OF-2425: The interrupt is kept, so that a caller that retries can tell that it should stop.
            Thread.currentThread().interrupt();
            Log.debug("Interrupted while establishing Netty client session for {}.", domainPair, e);
            stop();
            throw new RuntimeException(e);
        }
    }

    /**
     * Waits for the session that {@link #init(ConnectionListener)} returned the future of, for as long as the negotiation
     * progresses (see {@link NegotiationProgress#await(Future, Duration, Duration)}).
     *
     * @param session the future that {@link #init(ConnectionListener)} returned.
     * @param noProgressLimit the time allowed without a completed negotiation step.
     * @param maximumDuration the longest time to wait in total.
     * @return the session, or null when none was established.
     * @throws NegotiationProgress.NegotiationTimeoutException when the negotiation stalled or took too long.
     * @throws ExecutionException when establishing the session failed.
     * @throws InterruptedException when the waiting thread is interrupted.
     */
    public LocalSession awaitSession(Future<LocalSession> session, Duration noProgressLimit, Duration maximumDuration) throws NegotiationProgress.NegotiationTimeoutException, ExecutionException, InterruptedException {
        return negotiationProgress.await(session, noProgressLimit, maximumDuration);
    }

    public void stop() {
        if (!isStopped.compareAndSet(false, true)) {
            return; // Guard against closing more than once (OF-2673).
        }
        if (channel != null) {
            // Close connection to allow its event handlers to clean up routing table (OF-2674).
            final NettyConnection connection = channel.attr(CONNECTION).get();
            if (connection != null) {
                connection.close();
            }
            channel.close();
        }
    }

    /**
     * Gives up on resuming the stream of the detached session for which the connection was opened, if any, so that an
     * answer of the remote server to a request to resume it that arrives after this is ignored, and no such request is
     * sent after this (see {@link RespondingServerStanzaHandler#abandonResume()}).
     *
     * @return false if the remote server answered a request to resume the stream already, in which case the processing
     * of that answer takes care of the detached session; otherwise true.
     */
    public boolean abandonResume() {
        final NettyOutboundConnectionHandler handler = connectionHandler;
        final CompletableFuture<RespondingServerStanzaHandler> future = handler == null ? null : handler.getStanzaHandlerFuture();
        final RespondingServerStanzaHandler stanzaHandler = future == null || future.isCompletedExceptionally() ? null : future.getNow(null);
        if (stanzaHandler == null) {
            // OF-2425: Without a stanza handler, nothing is read from the connection, so no request was sent.
            Log.trace("Nothing to give up on resuming the stream of session {} on the connection for {}, as the connection has no stanza handler.", resumeTarget, domainPair);
            return true;
        }
        return stanzaHandler.abandonResume();
    }

    /**
     * Returns a {@link Future} that completes when the outbound server-to-server session for the given Netty
     * {@link Channel} has either been authenticated or when all authentication mechanisms have been attempted.
     *
     * The returned future completes with the established {@link LocalSession} (or {@code null} if session establishment
     * failed), or completes exceptionally if the required pipeline handler is missing or an error occurs.
     *
     * @param channel the Netty channel associated with the outbound connection
     * @return a future that completes when session establishment finishes
     */
    private Future<LocalSession> waitForSession(Channel channel) {
        final NettyOutboundConnectionHandler handler = channel.pipeline().get(NettyOutboundConnectionHandler.class);

        if (handler == null) {
            return CompletableFuture.failedFuture(
                new IllegalStateException("NettyOutboundConnectionHandler not found in pipeline")
            );
        }
        return handler.getStanzaHandlerFuture()
            .thenCompose(stanzaHandler -> {
                // Complete when either authentication succeeds or all methods are exhausted
                final CompletableFuture<Void> authenticated = stanzaHandler.isSessionAuthenticated();
                final CompletableFuture<Void> exhausted = stanzaHandler.haveAttemptedAllAuthenticationMethods();
                return authenticated.applyToEither(exhausted, ignored -> stanzaHandler.getSession());
            }
        );
    }

    private void sendOpeningStreamHeader(Channel channel) {
        Log.debug("Send the stream header and wait for response...");
        final Element stream = DocumentHelper.createElement(QName.get("stream", "stream", "http://etherx.jabber.org/streams"));
        final Document document = DocumentHelper.createDocument(stream);
        document.setXMLEncoding(StandardCharsets.UTF_8.toString());
        stream.add(Namespace.get("", "jabber:server"));
        if (ServerDialback.isEnabled() || ServerDialback.isEnabledForSelfSigned()) {
            stream.add(Namespace.get("db", "jabber:server:dialback"));
        }
        stream.addAttribute("from", domainPair.getLocal()); // OF-673
        stream.addAttribute("to", domainPair.getRemote());
        stream.addAttribute("version", "1.0");

        final String withoutClosing = StringUtils.asUnclosedStream(document);

        Log.trace("Sending: {}", withoutClosing);
        channel.writeAndFlush(withoutClosing);
    }

    @Override
    public String toString()
    {
        return "NettySessionInitializer{" +
            "domainPair=" + domainPair +
            ", port=" + port +
            ", resumeTarget=" + resumeTarget +
            ", location=" + location +
            ", directTLS=" + directTLS +
            ", workerGroup=" + ioWorkerGroup +
            ", channel=" + channel +
            '}';
    }
}
