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

package org.jivesoftware.openfire;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Multimap;
import org.jivesoftware.openfire.audit.AuditStreamIDFactory;
import org.jivesoftware.openfire.auth.AuthToken;
import org.jivesoftware.openfire.auth.UnauthorizedException;
import org.jivesoftware.openfire.cluster.ClusterEventListener;
import org.jivesoftware.openfire.cluster.ClusterManager;
import org.jivesoftware.openfire.cluster.ClusteredCacheEntryListener;
import org.jivesoftware.openfire.cluster.NodeID;
import org.jivesoftware.openfire.container.BasicModule;
import org.jivesoftware.openfire.event.SessionEventDispatcher;
import org.jivesoftware.openfire.http.HttpConnection;
import org.jivesoftware.openfire.http.HttpSession;
import org.jivesoftware.openfire.mbean.ThreadPoolExecutorDelegate;
import org.jivesoftware.openfire.mbean.ThreadPoolExecutorDelegateMBean;
import org.jivesoftware.openfire.multiplex.ConnectionMultiplexerManager;
import org.jivesoftware.openfire.nio.NettyClientConnectionHandler;
import org.jivesoftware.openfire.nio.OfflinePacketDeliverer;
import org.jivesoftware.openfire.server.OutgoingSessionPromise;
import org.jivesoftware.openfire.session.*;
import org.jivesoftware.openfire.spi.BasicStreamIDFactory;
import org.jivesoftware.openfire.spi.ConnectionType;
import org.jivesoftware.openfire.handler.Bind2StreamManagementHandler;
import org.jivesoftware.openfire.net.Bind2Request;
import org.jivesoftware.openfire.streammanagement.RequestingStreamManager;
import org.jivesoftware.openfire.streammanagement.StreamManager;
import org.jivesoftware.openfire.streammanagement.TerminationDelegate;
import org.jivesoftware.util.*;
import org.jivesoftware.util.cache.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.*;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import javax.management.ObjectName;
import java.io.Serializable;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.LinkedList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Manages the sessions associated with an account. The information
 * maintained by the Session manager is entirely transient and does
 * not need to be preserved between server restarts.
 *
 * @author Derek DeMoro
 */
public class SessionManager extends BasicModule implements ClusterEventListener
{
    private static final Logger Log = LoggerFactory.getLogger(SessionManager.class);
    private static final SystemProperty<Integer> CONFLICT_LIMIT = SystemProperty.Builder.ofType(Integer.class)
        .setKey("xmpp.session.conflict-limit")
        .setDynamic(true)
        .setDefaultValue(0)
        .setMinValue(-1)
        .build();

    /**
     * The maximum amount of time to wait for a cluster-wide lock on a resource-binding conflict resolution service.
     */
    private static final SystemProperty<Duration> BIND_CONFLICT_SERVICE_LOCK_TIMEOUT = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.session.bind.conflict.lock-timeout")
        .setDefaultValue(Duration.ofSeconds(1))
        .setMinValue(Duration.ZERO)
        .setChronoUnit(ChronoUnit.MILLIS)
        .setDynamic(true)
        .build();

    /**
     * The maximum amount of time that resource binding waits for a session that is ending for the same full address to
     * be removed, after which the bind is refused with a conflict. A bind waits only while at most half of the threads
     * of the resource-binding pool do so: otherwise, it is refused at once when that session has not yet been removed.
     */
    private static final SystemProperty<Duration> BIND_ADDRESS_LOCK_TIMEOUT = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.session.bind.address.lock-timeout")
        .setDefaultValue(Duration.ofSeconds(10))
        .setMinValue(Duration.ZERO)
        .setChronoUnit(ChronoUnit.MILLIS)
        .setDynamic(true)
        .build();

    /**
     * The number of threads to keep in the thread pool used for resource-binding conflict resolution, even if they are idle.
     */
    public static final SystemProperty<Integer> BIND_CONFLICT_SERVICE_CORE_POOL_SIZE = SystemProperty.Builder.ofType(Integer.class)
        .setKey("xmpp.session.bind.conflict.core-pool-size")
        .setMinValue(0)
        .setDefaultValue(0)
        .setDynamic(false)
        .build();

    /**
     * The maximum number of threads to allow in the thread pool used for resource-binding conflict resolution.
     */
    public static final SystemProperty<Integer> BIND_CONFLICT_SERVICE_MAX_POOL_SIZE = SystemProperty.Builder.ofType(Integer.class)
        .setKey("xmpp.session.bind.conflict.maximum-pool-size")
        .setMinValue(1)
        .setDefaultValue(25)
        .setDynamic(false)
        .build();

    /**
     * When the number of threads in the thread pool used for resource-binding conflict resolution is greater than the core, this is the maximum time that excess idle threads will wait for new tasks before terminating.
     */
    public static final SystemProperty<Duration> BIND_CONFLICT_SERVICE_KEEP_ALIVE_TIME = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.session.bind.conflict.keep_alive_time")
        .setChronoUnit(ChronoUnit.SECONDS)
        .setMinValue(Duration.ofMillis(0))
        .setDefaultValue(Duration.ofMinutes(1))
        .setDynamic(false)
        .build();

    /**
     * How long a detached server session, of which the connection broke while its stream can be resumed (XEP-0198),
     * is kept before it is ended. Detached sessions of other types use {@link #getSessionDetachTime()}.
     */
    public static final SystemProperty<Duration> SERVER_SESSION_DETACH_TIMEOUT = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.server.session.detach.timeout")
        .setDefaultValue(Duration.ofMinutes(2))
        .setMinValue(Duration.ZERO)
        .setChronoUnit(ChronoUnit.MILLIS)
        .setDynamic(true)
        .build();

    public static final String COMPONENT_SESSION_CACHE_NAME = "Components Sessions";
    public static final String CM_CACHE_NAME = "Connection Managers Sessions";
    public static final String ISS_CACHE_NAME = "Incoming Server Session Info Cache";
    public static final String DOMAIN_SESSIONS_CACHE_NAME = "Sessions by Hostname"; // although it's "by domain" rather than "by hostname", changing the name would require changes in the Hazelcast plugin!
    public static final String C2S_INFO_CACHE_NAME = "Client Session Info Cache";
    /**
     * Name of the cache that provides the locks of full client addresses (see {@link #getAddressLock(JID)}). It holds no
     * entries.
     */
    public static final String C2S_ADDRESS_LOCKS_CACHE_NAME = "Client Session Address Locks";

    public static final int NEVER_KICK = -1;

    /**
     * Key of the session data that holds the detached session that a bind of a resource to a session replaced.
     */
    private static final String REPLACED_DETACHED_SESSION = "openfire.bind.replaced-detached-session";

    /**
     * Key of the session data that holds the address of a detached session on another cluster node that the client of
     * a session tried to resume, and that is to be ended once that session has bound a resource or has closed.
     */
    private static final String DEFERRED_DETACHED_TERMINATION = "openfire.resume.deferred-detached-termination";

    private XMPPServer server;
    private PacketRouter router;
    private String serverName;
    private JID serverAddress;
    private int conflictLimit;

    /**
     * Counter of user connections. A connection is counted just after it was created and not
     * after the user became available. This counter only considers sessions local to this JVM.
     * That means that when running inside of a cluster you will need to add up this counter
     * for each cluster node.
     */
    private final AtomicInteger connectionsCounter = new AtomicInteger(0);

    /**
     * Cache (unlimited, never expire) that holds information about client sessions (as soon as a resource has been
     * bound).
     *
     * The cache is used by Remote sessions to avoid generating big number of remote calls.
     *
     * Key: full JID, Value: ClientSessionInfo
     *
     * Note that, unlike other caches, this cache is populated only when clustering is enabled.
     *
     * @see RoutingTable#getClientsRoutes(boolean) (argument: true) which holds content added by the local cluster node.
     * @see #sessionInfoKeysByClusterNode which holds content added by cluster nodes other than the local node.
     */
    private Cache<String, ClientSessionInfo> sessionInfoCache;

    /**
     * Provides the locks of full client addresses. Nothing is stored in it, so that holding one of its locks never makes
     * writes to a cache that holds data wait.
     */
    private Cache<String, Serializable> addressLocksCache;

    /**
     * A map that, for all nodes in the cluster except for the local one, tracks session jids of session infos.
     *
     * Whenever any cluster node adds or removes an entry to the #sessionInfoCache, this map, on
     * <em>every</em> cluster node, will receive a corresponding update. This ensures that every cluster node has a
     * complete overview of all cache entries (or at least the most important details of each entry - we should avoid
     * duplicating the entire cache, as that somewhat defaults the purpose of having the cache).
     *
     * This map is to be used when a cluster node unexpectedly leaves the cluster. As the cache implementation uses a
     * distributed data structure that gives no guarantee that all data is visible to all cluster nodes at any given
     * time, the cache cannot be trusted to 'locally' contain all information that was added to it by the disappeared
     * node (nor can that node be contacted to retrieve the missing data, because it has already disappeared).
     *
     * @see #sessionInfoCache which is the cache for which this field is a supporting data structure.
     */
    private final ConcurrentMap<NodeID, Set<String>> sessionInfoKeysByClusterNode = new ConcurrentHashMap<>();

    /**
     * Cache (unlimited, never expire) that holds external component sessions.
     *
     * Key: component address, Value: identifier of each cluster node holding a local session to the component.
     *
     * @see LocalSessionManager#getComponentsSessions() which holds content added by the local cluster node.
     */
    private Cache<String, HashSet<NodeID>> componentSessionsCache;

    /**
     * Cache (unlimited, never expire) that holds sessions of connection managers. For each socket connection of the
     * Connection Manager to the server there is going to be an entry in the cache.
     *
     * Key: full address of the CM that identifies the socket, Value: nodeID
     *
     * @see LocalSessionManager#getConnnectionManagerSessions() which holds content added by the local cluster node.
     */
    private Cache<String, NodeID> multiplexerSessionsCache;

    /**
     * Cache (unlimited, never expire) that holds incoming sessions of remote servers.
     *
     * Key: stream ID that identifies the socket/session, Value: IncomingServerSessionInfo
     *
     * @see LocalSessionManager#getIncomingServerSessions() which holds content added by the local cluster node.
     * @see #incomingServerSessionInfoByClusterNode which holds content added by cluster nodes other than the local node.
     */
    private Cache<StreamID, IncomingServerSessionInfo> incomingServerSessionInfoCache;

    /**
     * A map that, for all nodes in the cluster except for the local one, tracks stream ids of incoming server sessions.
     *
     * Whenever any cluster node adds or removes an entry to the #incomingServerSessionsCache, this map, on
     * <em>every</em> cluster node, will receive a corresponding update. This ensures that every cluster node has a
     * complete overview of all cache entries (or at least the most important details of each entry - we should avoid
     * duplicating the entire cache, as that somewhat defaults the purpose of having the cache - however for this
     * specific cache we need all data, so this basically becomes a reverse lookup table).
     *
     * This map is to be used when a cluster node unexpectedly leaves the cluster. As the cache implementation uses a
     * distributed data structure that gives no guarantee that all data is visible to all cluster nodes at any given
     * time, the cache cannot be trusted to 'locally' contain all information that was added to it by the disappeared
     * node (nor can that node be contacted to retrieve the missing data, because it has already disappeared).
     *
     * @see #incomingServerSessionInfoCache which is the cache for which this field is a supporting data structure.
     */
    private final ConcurrentMap<NodeID, Set<StreamID>> incomingServerSessionInfoByClusterNode = new ConcurrentHashMap<>();

    /**
     * Cache (unlimited, never expire) that holds list of incoming sessions originated from the same remote server
     * (domain/subdomain). For instance, jabber.org may have 2 connections to the server running in igniterealtime.org
     * (one socket to igniterealtime.org and the other socket to conference.igniterealtime.org).
     *
     * Key: remote domain name (domain/subdomain), Value: list of stream IDs that identify each socket.
     *
     * @see LocalSessionManager#getIncomingServerSessions() which holds content added by the local cluster node.
     */
    private Cache<String, ArrayList<StreamID>> domainSessionsCache;

    /**
     * Executor for resource-binding conflict resolution. Bind conflict resolution can block (it may make synchronous
     * cluster calls to close a session hosted on another node), so it must NOT run on a packet-processing worker thread
     * as doing so starves that pool during mass reconnects. This dedicated, bounded pool isolates that
     * blocking work; when saturated, binds are rejected (fail closed) but general packet processing is unaffected.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3319">OF-3319</a>
     */
    private ThreadPoolExecutor bindConflictExecutor;

    /**
     * The number of binds that wait for the lock of their address.
     */
    private final AtomicInteger addressLockWaits = new AtomicInteger();

    /**
     * Object name used to register delegate MBean (JMX) for the 'session-bind-conflict' thread pool executor.
     */
    private ObjectName bindConflictExecutorObjectName;

    private ClientSessionListener clientSessionListener = new ClientSessionListener();
    private IncomingServerSessionListener incomingServerListener = new IncomingServerSessionListener();
    private OutgoingServerSessionListener outgoingServerListener = new OutgoingServerSessionListener();
    private ConnectionMultiplexerSessionListener multiplexerSessionListener = new ConnectionMultiplexerSessionListener();

    /**
     * Sessions contained in this set are sessions which are detached.
     * Sessions remaining here too long will be reaped, but they will be checked
     * to see if they have in fact resumed since.
     *
     * Sessions are compared by identity (LocalSession does not override equals), not by stream ID: the stream ID of an
     * outgoing server session is chosen by the remote server, so that two sessions can have the same one (OF-2425).
     */
    private final Set<LocalSession> detachedSessions = ConcurrentHashMap.newKeySet();

    /**
     * The detached client sessions of {@link #detachedSessions} by their full address.
     */
    private final Map<JID, LocalClientSession> detachedClientSessionsByAddress = new ConcurrentHashMap<>();

    /**
     * Local session manager responsible for keeping sessions connected to this JVM that are not
     * present in the routing table.
     */
    private LocalSessionManager localSessionManager;
    /**
     * <p>Session manager must maintain the routing table as sessions are added and
     * removed.</p>
     */
    private RoutingTable routingTable;

    private StreamIDFactory streamIDFactory;
    private Bind2StreamManagementHandler bind2StreamManagementHandler;

    /**
     * Guards {@link #detachedCleanupTask} and {@link #detachedCleanupPeriod}.
     */
    private final Object detachedCleanupLock = new Object();

    /**
     * The task that ends detached sessions, or null while it is not scheduled. Guarded by {@link #detachedCleanupLock}.
     */
    private TimerTask detachedCleanupTask;

    /**
     * The time between two runs of {@link #detachedCleanupTask}. Guarded by {@link #detachedCleanupLock}.
     */
    private Duration detachedCleanupPeriod;

    /**
     * Reschedules the task that ends detached sessions when Stream Management or resumption on server connections is
     * enabled or disabled.
     */
    private final Consumer<Boolean> serverResumeEnabledListener = enabled -> rescheduleDetachedCleanupTask();

    /**
     * Reschedules the task that ends detached sessions when the detach timeout of server sessions changes.
     */
    private final Consumer<Duration> serverDetachTimeoutListener = timeout -> rescheduleDetachedCleanupTask();

    /**
     * Returns the instance of <CODE>SessionManagerImpl</CODE> being used by the XMPPServer.
     *
     * @return the instance of <CODE>SessionManagerImpl</CODE> being used by the XMPPServer.
     */
    public static SessionManager getInstance() {
        return XMPPServer.getInstance().getSessionManager();
    }

    public SessionManager() {
        super("Session Manager");
        if (JiveGlobals.getBooleanProperty("xmpp.audit.active")) {
            streamIDFactory = new AuditStreamIDFactory();
        }
        else {
            streamIDFactory = new BasicStreamIDFactory();
        }
        localSessionManager = new LocalSessionManager();
        conflictLimit = CONFLICT_LIMIT.getValue();
    }

    /**
     * Record a session as being detached (ie, has no connection). This is idempotent.
     * This should really only be called by the LocalSession itself when it detaches.
     *
     * @param localSession the LocalSession (this) to mark as detached.
     */
    public void addDetached(LocalSession localSession) {
        Log.trace( "Marking session '{}' ({}) as detached.", localSession.getAddress(), localSession.getStreamID() );
        // Indexed before it is registered: a removal in between then finds it in both, or in neither.
        if (localSession instanceof LocalClientSession clientSession && clientSession.getAddress() != null) {
            detachedClientSessionsByAddress.put(clientSession.getAddress(), clientSession);
        }
        this.detachedSessions.add(localSession);
    }

    /**
     * Checks if a session is currently in the detached state (ie, has no connection,
     * but has not been formally closed yet either).
     *
     * @param localSession A session
     * @return true if the session is currently in 'detached' state, otherwise 'false'.
     */
    public boolean isDetached(LocalSession localSession) {
        return this.detachedSessions.contains(localSession);
    }

    /**
     * Terminate a session that is detached.
     *
     * For a client session, a presence 'unavailable' is broadcast for the session that's being terminated. The session
     * will be removed from the routing table. For an incoming server session, the session is unregistered, with all of
     * the domains that were validated for it. For an outgoing server
     * session, its routes are removed, after which the stanzas that it holds are handled, as when its connection closes
     * while it cannot be resumed (see {@link #endDetachedOutgoingServerSession(LocalOutgoingServerSession)}). Sessions
     * of other types are ignored.
     *
     * When the provided session is not recognized as a detached session (on this cluster node), then this method will
     * log a message but not apply any changes.
     *
     * @param session The (detached) session to be terminated.
     */
    public void terminateDetached(LocalSession session) {
        if (session instanceof LocalIncomingServerSession serverSession) {
            terminateDetachedIncomingServerSession(serverSession);
            return;
        }
        if (session instanceof LocalOutgoingServerSession serverSession) {
            terminateDetachedOutgoingServerSession(serverSession);
            return;
        }
        terminateDetachedClientSession(session);
    }

    /**
     * Closes a session that Openfire ends on purpose, such as one that is idle, or one of a remote domain that may no
     * longer connect, so that it is not kept to be resumed (XEP-0198): the session is made non-resumable before it is
     * closed. A server session on this cluster node that is detached has no connection to close: it is ended now, as
     * when its detach timeout passes (see {@link #terminateDetached(LocalSession)}), which handles the stanzas that it
     * holds. That also applies to a server session that the close listener of its connection detaches after this, as
     * when that connection was closing already. A detached session of another type is left as {@link Session#close()}
     * leaves it.
     *
     * @param session The session to close.
     */
    public void closeWithoutResumption(@Nonnull final Session session) {
        session.markNonResumable();
        final Connection connection = session instanceof LocalServerSession serverSession ? serverSession.getConnection() : null;
        session.close();
        if (!(session instanceof LocalServerSession serverSession)) {
            return;
        }
        // OF-2425: Checked after closing, so that a session that its close listener detached meanwhile is ended too.
        if (serverSession.isDetached()) {
            Log.debug("Ending detached server session '{}' ({}), as it is closed on purpose and has no connection to close.", session.getAddress(), session.getStreamID());
            terminateDetached(serverSession);
        } else if (connection != null) {
            // OF-2425: A connection that was closing already can have a close listener that found the session resumable before it was made non-resumable, and that detaches it after the check above. End it then (as StreamManager#closeForExceedingMaximum does).
            connection.getCloseFuture().thenRun(() -> {
                if (serverSession.isDetached()) {
                    Log.debug("Ending server session '{}' ({}), which its close listener detached after it was closed on purpose.", session.getAddress(), session.getStreamID());
                    TaskEngine.getInstance().submit(() -> terminateDetached(serverSession));
                }
            });
        }
    }

    /**
     * Terminates a detached outgoing server session, of which the routes stay in the routing table while it is
     * detached. Only the caller that removes the session from the detached sessions ends it, which it does without
     * holding the monitor of this instance.
     *
     * @param session The (detached) session to be terminated.
     */
    private void terminateDetachedOutgoingServerSession(@Nonnull final LocalOutgoingServerSession session) {
        if (!removeDetached(session)) {
            Log.debug("Not terminating outgoing server session '{}' ({}), as it is not registered as being detached.", session.getAddress(), session.getStreamID());
            return;
        }
        endDetachedOutgoingServerSession(session);
    }

    /**
     * Ends an outgoing server session that was detached, and that is not resumed, as when its connection closes while it
     * cannot be resumed: per domain pair, its route is removed, after which the stanzas of that domain pair that the
     * remote server did not acknowledge are handled, and those that were queued while it was detached, which were never
     * sent, are routed again, so that they go out over a new connection, ahead of stanzas for that domain pair that are
     * routed while they are handled (see {@link RequestingStreamManager#onClose(PacketRouter, JID, Collection, java.util.function.Consumer)}).
     *
     * The session must be removed from the detached sessions before this is invoked, so that it is ended once. This
     * holds no lock of this instance or of the stream manager of the session while it removes the routes or routes
     * stanzas.
     *
     * @param session The session to end, which is no longer registered as detached.
     */
    private void endDetachedOutgoingServerSession(@Nonnull final LocalOutgoingServerSession session) {
        final Collection<DomainPair> domainPairs = List.copyOf(session.getOutgoingDomainPairs());
        Log.debug("Ending detached outgoing server session '{}' ({}), which was not resumed. Removing its routes: {}", session.getAddress(), session.getStreamID(), domainPairs);
        session.getStreamManager().onClose(router, serverAddress, domainPairs, routingTable::removeServerRoute);
    }

    /**
     * Terminates a detached incoming server session, which stays registered with its validated domains while it is
     * detached, by unregistering the session as a whole, with all of those domains. Only the caller that removes the
     * session from the detached sessions unregisters it, which it does without holding the monitor of this instance.
     *
     * @param session The (detached) session to be terminated.
     */
    private void terminateDetachedIncomingServerSession(@Nonnull final LocalIncomingServerSession session) {
        if (!removeDetached(session)) {
            Log.debug("Not terminating incoming server session '{}' ({}), as it is not registered as being detached.", session.getAddress(), session.getStreamID());
            return;
        }
        Log.debug("Terminating detached incoming server session '{}' ({}). Unregistering it with its validated domains: {}", session.getAddress(), session.getStreamID(), session.getValidatedDomains());
        unregisterIncomingServerSession(session.getStreamID());
    }

    /**
     * Terminates a detached client session, as described in {@link #terminateDetached(LocalSession)}.
     *
     * @param session The (detached) session to be terminated.
     */
    private void terminateDetachedClientSession(LocalSession session) {
        if (!(session instanceof LocalClientSession clientSession)) {
            Log.trace("Silently ignoring a request to terminate a non LocalClientSession: {}", session);
            return;
        }
        Log.debug("Terminating detached session '{}' ({})", session.getAddress(), session.getStreamID());
        if (!removeDetached(session)) {
            Log.info("Unable to terminate detachment of session '{}' ({}), as it was not registered as being a detached.", session.getAddress(), session.getStreamID());
            return;
        }

        // OF-1923 / OF-3318: Only close the session if it has not been replaced by another session for the same full JID.
        try {
            // A detached session that was replaced is not removed. This could be the start of data state inconsistency (see OF-3044).
            // TODO investigate if the session should be removed (see OF-3320).
            endClientSession(clientSession, clientSession.getPresence().isAvailable() || !clientSession.wasAvailable(), false);
        } finally {
            // OF-3442: Only once the session is removed, or found to be replaced, are its unacknowledged stanzas routed like stanzas for an unavailable resource.
            session.getStreamManager().onClose(router, serverAddress);
        }
    }

    /**
     * Remove a session as being detached. This is idempotent.
     * This should be called by the LocalSession itself either when resumed or when
     * closed.
     *
     * @param localSession the LocalSession (this) which has been resumed or closed.
     */
    public synchronized boolean removeDetached(LocalSession localSession) {
        if (this.detachedSessions.remove(localSession)) {
            Log.trace( "Removing detached session '{}' ({}).", localSession.getAddress(), localSession.getStreamID() );
            if (localSession instanceof LocalClientSession clientSession && clientSession.getAddress() != null) {
                detachedClientSessionsByAddress.remove(clientSession.getAddress(), clientSession);
            }
            return true;
        }
        return false;
    }

    /**
     * Returns the detached client session of this cluster node that has the provided full address, if there is one.
     * Unlike a lookup in the routing table, this finds such a session also when another session, possibly on another
     * cluster node, has taken the route for that address.
     *
     * @param address a full address.
     * @return the detached client session with that address, or null when this cluster node has none.
     */
    @Nullable
    public LocalClientSession getDetachedClientSession(@Nonnull final JID address)
    {
        return detachedClientSessionsByAddress.get(address);
    }

    /**
     * Returns the session originated from the specified address or {@code null} if none was
     * found. The specified address MUST contain a resource that uniquely identifies the session.
     *
     * A single connection manager should connect to the same node.
     *
     * @param address the address of the connection manager (including resource that identifies specific socket)
     * @return the session originated from the specified address.
     */
    public ConnectionMultiplexerSession getConnectionMultiplexerSession(JID address) {
        // Search in the list of CMs connected to this JVM
        LocalConnectionMultiplexerSession session =
                localSessionManager.getConnnectionManagerSessions().get(address.toString());
        if (session == null && server.getRemoteSessionLocator() != null) {
            // Search in the list of CMs connected to other cluster members
            final NodeID nodeID = multiplexerSessionsCache.get(address.toString());
            if (nodeID != null) {
                return server.getRemoteSessionLocator().getConnectionMultiplexerSession(nodeID.toByteArray(), address);
            }
        }
        return null;
    }

    /**
     * Returns all sessions originated from connection managers.
     *
     * @return all sessions originated from connection managers.
     */
    public List<ConnectionMultiplexerSession> getConnectionMultiplexerSessions() {
        List<ConnectionMultiplexerSession> sessions = new ArrayList<>();
        // Add sessions of CMs connected to this JVM
        sessions.addAll(localSessionManager.getConnnectionManagerSessions().values());
        // Add sessions of CMs connected to other cluster nodes
        RemoteSessionLocator locator = server.getRemoteSessionLocator();
        if (locator != null) {
            for (Map.Entry<String, NodeID> entry : multiplexerSessionsCache.entrySet()) {
                if (!server.getNodeID().equals(entry.getValue())) {
                    sessions.add(locator.getConnectionMultiplexerSession(entry.getValue().toByteArray(), new JID(entry.getKey())));
                }
            }
        }
        return sessions;
    }

    /**
     * Returns a collection with all the sessions originated from the connection manager
     * whose domain matches the specified domain. If there is no connection manager with
     * the specified domain then an empty list is going to be returned.
     *
     * @param domain the domain of the connection manager.
     * @return a collection with all the sessions originated from the connection manager
     *         whose domain matches the specified domain.
     */
    public List<ConnectionMultiplexerSession> getConnectionMultiplexerSessions(String domain) {
        List<ConnectionMultiplexerSession> sessions = new ArrayList<>();
        // Add sessions of CMs connected to this JVM
        for (String address : localSessionManager.getConnnectionManagerSessions().keySet()) {
            JID jid = new JID(address);
            if (domain.equals(jid.getDomain())) {
                sessions.add(localSessionManager.getConnnectionManagerSessions().get(address));
            }
        }
        // Add sessions of CMs connected to other cluster nodes
        RemoteSessionLocator locator = server.getRemoteSessionLocator();
        if (locator != null) {
            for (Map.Entry<String, NodeID> entry : multiplexerSessionsCache.entrySet()) {
                if (!server.getNodeID().equals(entry.getValue())) {
                    JID jid = new JID(entry.getKey());
                    if (domain.equals(jid.getDomain())) {
                        sessions.add(
                                locator.getConnectionMultiplexerSession(entry.getValue().toByteArray(), new JID(entry.getKey())));
                    }
                }
            }
        }
        return sessions;
    }

    /**
     * Creates a new {@code ConnectionMultiplexerSession}.
     *
     * @param conn the connection to create the session from.
     * @param address the JID (may include a resource) of the connection manager's session.
     * @return a newly created session.
     */
    public LocalConnectionMultiplexerSession createMultiplexerSession(Connection conn, JID address) {
        if (serverName == null) {
            throw new IllegalStateException("Server not initialized");
        }
        StreamID id = nextStreamID();
        LocalConnectionMultiplexerSession session = new LocalConnectionMultiplexerSession(serverName, conn, id);
        conn.init(session);
        // Register to receive close notification on this session so we can
        // figure out when users that were using this connection manager may become unavailable
        conn.registerCloseListener(multiplexerSessionListener, session);

        // Add to connection multiplexer session.
        boolean firstConnection = getConnectionMultiplexerSessions(address.getDomain()).isEmpty();
        localSessionManager.getConnnectionManagerSessions().put(address.toString(), session);
        // Keep track of the cluster node hosting the new CM connection
        multiplexerSessionsCache.put(address.toString(), server.getNodeID());
        if (firstConnection) {
            // Notify ConnectionMultiplexerManager that a new connection manager
            // is available
            ConnectionMultiplexerManager.getInstance().multiplexerAvailable(address.getDomain());
        }
        return session;
    }

    /**
     * Returns a randomly created ID to be used in a stream element.
     *
     * @return a randomly created ID to be used in a stream element.
     */
    public StreamID nextStreamID() {
        return streamIDFactory.createStreamID();
    }

    /**
     * Creates a new {@code ClientSession}. The new Client session will have a newly created
     * stream ID.
     *
     * @param conn the connection to create the session from.
     * @param language The language to use for the new session.
     * @return a newly created session.
     */
    public LocalClientSession createClientSession(Connection conn, Locale language) {
        return createClientSession(conn, nextStreamID(), language);
    }

    /**
     * Creates a new {@code ClientSession} with the specified streamID.
     *
     * @param conn the connection to create the session from.
     * @param id the streamID to use for the new session.
     * @return a newly created session.
     */
    public LocalClientSession createClientSession(Connection conn, StreamID id) {
        return createClientSession( conn, id, null);
    }

    /**
     * Creates a new {@code ClientSession} with the specified streamID.
     *
     * @param conn the connection to create the session from.
     * @param id the streamID to use for the new session.
     * @param language The language to use for the new session.
     * @return a newly created session.
     */
    public LocalClientSession createClientSession(Connection conn, StreamID id, Locale language) {
        if (serverName == null) {
            throw new IllegalStateException("Server not initialized");
        }
        LocalClientSession session = new LocalClientSession(serverName, conn, id, language);
        conn.init(session);
        // Register to receive close notification on this session so we can
        // remove  and also send an unavailable presence if it wasn't
        // sent before
        conn.registerCloseListener(clientSessionListener, session);

        // Add to pre-authenticated sessions.
        localSessionManager.addPreAuthenticatedSession(session);
        // Increment the counter of user sessions
        connectionsCounter.incrementAndGet();
        return session;
    }

    /**
     * Creates a new {@code ClientSession} with the specified streamID.
     *
     * @param connection the connection to create the session from.
     * @param id the streamID to use for the new session.
     * @param language The language to use for the session
     * @param wait The longest time it is permissible to wait for a response.
     * @param hold The maximum number of simultaneous waiting requests.
     * @param isEncrypted True if all connections on this session should be encrypted, and false if they should not.
     * @param maxPollingInterval The max interval within which a client can send polling requests.
     * @param maxRequests The max number of requests it is permissible for the session to have open at any one time.
     * @param maxPause The maximum length of a temporary session pause (in seconds) that the client MAY request.
     * @param defaultInactivityTimeout The default inactivity timeout of this session.
     * @param majorVersion the major version of BOSH specification which this session utilizes.
     * @param minorVersion the minor version of BOSH specification which this session utilizes.
     * @return a newly created session.
     * @throws UnauthorizedException if the server has not been initialised
     * @throws UnknownHostException if no IP address for the peer could be found,
     */
    public HttpSession createClientHttpSession(StreamID id, HttpConnection connection, Locale language, Duration wait,
                                               int hold, boolean isEncrypted, Duration maxPollingInterval,
                                               int maxRequests, Duration maxPause, Duration defaultInactivityTimeout,
                                               int majorVersion, int minorVersion)
        throws UnauthorizedException, UnknownHostException
    {
        if (serverName == null) {
            throw new UnauthorizedException("Server not initialized");
        }

        final PacketDeliverer backupDeliverer = NettyClientConnectionHandler.BACKUP_PACKET_DELIVERY_ENABLED.getValue() ? new OfflinePacketDeliverer() : null;
        final HttpSession.HttpVirtualConnection vConnection = new HttpSession.HttpVirtualConnection(connection.getRemoteAddr(), backupDeliverer, ConnectionType.SOCKET_C2S);
        final HttpSession session = new HttpSession(vConnection, serverName, id, connection.getRequestId(), connection.getPeerCertificates(), language, wait, hold, isEncrypted,
                                              maxPollingInterval, maxRequests, maxPause, defaultInactivityTimeout, majorVersion, minorVersion);
        vConnection.init(session);
        vConnection.registerCloseListener(clientSessionListener, session);
        localSessionManager.addPreAuthenticatedSession(session);
        connectionsCounter.incrementAndGet();
        return session;
    }

    public LocalComponentSession createComponentSession(JID address, Connection conn) {
        if (serverName == null) {
            throw new IllegalStateException("Server not initialized");
        }
        StreamID id = nextStreamID();
        LocalComponentSession session = new LocalComponentSession(serverName, conn, id);
        conn.init(session);

        // Set the bind address as the address of the session
        session.setAddress(address);

        // Add to component session.
        localSessionManager.getComponentsSessions().add(session);

        // Keep track of the cluster node hosting the new external component
        CacheUtil.addValueToMultiValuedCache( componentSessionsCache, address.toString(), server.getNodeID(), HashSet::new );

        return session;
    }

    public void removeComponentSession( LocalComponentSession session )
    {
        // Remove the session
        localSessionManager.getComponentsSessions().remove(session);

        // Remove track of the cluster node hosting the external component.
        CacheUtil.removeValueFromMultiValuedCache( componentSessionsCache, session.getAddress().toString(), server.getNodeID() );
    }

    /**
     * Creates a session for a remote server. The session should be created only after the
     * remote server has been authenticated either using "server dialback" or SASL.
     *
     * @param conn the connection to the remote server.
     * @param id the stream ID used in the stream element when authenticating the server.
     * @param fromDomain The originating domain
     * @return the newly created {@link IncomingServerSession}.
     * @throws UnauthorizedException if the local server has not been initialized yet.
     */
    public LocalIncomingServerSession createIncomingServerSession(Connection conn, StreamID id, String fromDomain)
            throws UnauthorizedException {
        if (serverName == null) {
            throw new UnauthorizedException("Server not initialized");
        }
        LocalIncomingServerSession session = new LocalIncomingServerSession(serverName, conn, id, fromDomain);
        conn.init(session);
        // Register to receive close notification on this session so we can
        // remove its route from the sessions set
        conn.registerCloseListener(incomingServerListener, session);

        return session;
    }

    /**
     * Notification message that a new OutgoingServerSession has been created. Register a listener
     * that will react when the connection gets closed.
     *
     * @param session the newly created OutgoingServerSession.
     */
    public void outgoingServerSessionCreated(LocalOutgoingServerSession session) {
        // Register to receive close notification on this session so we can
        // remove its route from the sessions set
        session.getConnection().registerCloseListener(outgoingServerListener, session);
    }

    /**
     * Registers that a server session originated by a remote server is hosting a given domain.
     * Notice that the remote server may be hosting several subdomains as well as virtual hosts so
     * the same IncomingServerSession may be associated with many domains. If the remote server
     * creates many sessions to this server (eg. one for each subdomain) then associate all
     * the sessions with the originating server that created all the sessions.
     *
     * @param domain the domain that is being served by the remote server.
     * @param session the incoming server session to the remote server.
     */
    public void registerIncomingServerSession(String domain, LocalIncomingServerSession session) {
        // Keep local track of the incoming server session connected to this JVM
        StreamID streamID = session.getStreamID();

        Lock lock = incomingServerSessionInfoCache.getLock(streamID);
        lock.lock();
        try {
            // Add this instance (possibly replacing an older version, if the session already existed but now has an additional validated domain).
            localSessionManager.addIncomingServerSessions(streamID, session);
            incomingServerSessionInfoCache.put(streamID, new IncomingServerSessionInfo(session));
        } finally {
            lock.unlock();
        }

        // Update list of sockets/sessions coming from the same remote domain
        CacheUtil.addValueToMultiValuedCache(domainSessionsCache, domain, streamID, ArrayList::new);
    }

    /**
     * Unregisters the specified remote domain that previously originated from the specified session of a remote server.
     * This will retain a cache entry for the session as long as there is one or more validated domains remain
     * associated with the session.
     *
     * @param domain the domain that is no longer being served by the remote server.
     * @param session the session from which to unregister the domain.
     */
    public void unregisterIncomingServerSession(@Nonnull final String domain, @Nonnull final LocalIncomingServerSession session)
    {
        final StreamID streamID = session.getStreamID();
        Log.trace("Unregistering incoming server session for domain {} and stream ID {}", domain, streamID);
        final Set<String> remaining = session.getValidatedDomains().stream().filter(d -> !d.equals(domain)).collect(Collectors.toSet());
        final Lock lock = incomingServerSessionInfoCache.getLock(streamID);
        lock.lock();
        try {
            if (!remaining.isEmpty()) {
                Log.trace("Other validated domain(s) remain ({}). Replace the cache entry with an updated entry", String.join(", ", remaining));
                localSessionManager.addIncomingServerSessions(streamID, session);
                incomingServerSessionInfoCache.put(streamID, new IncomingServerSessionInfo(session));
            } else {
                Log.trace("This session does not have any validated domains anymore. Remove it completely.");
                localSessionManager.removeIncomingServerSessions(streamID);
                incomingServerSessionInfoCache.remove(streamID);
            }
        } finally {
            lock.unlock();
        }

        // Update list of sockets/sessions coming from the same remote domain
        CacheUtil.removeValueFromMultiValuedCache(domainSessionsCache, domain, streamID);
    }

    /**
     * Unregisters a remote server session identified by a stream ID, and disassociates all associated domains.
     *
     * @param streamID identifier for the session to unregister.
     */
    public void unregisterIncomingServerSession(@Nonnull final StreamID streamID)
    {
        Log.trace("Unregistering incoming server session for stream ID {}", streamID);

        final Set<String> domainsToRemove = new HashSet<>();
        final Lock lock = incomingServerSessionInfoCache.getLock(streamID);
        lock.lock();
        try {
            final LocalIncomingServerSession local = localSessionManager.removeIncomingServerSessions(streamID);;
            Log.trace("Found {} local incoming server session to remove for stream ID {}.", local == null ? "NO" : "a", streamID);
            if (local != null) {
                domainsToRemove.addAll(local.getValidatedDomains());
            }
            final IncomingServerSessionInfo cached = incomingServerSessionInfoCache.remove(streamID);
            Log.trace("Found {} cached server session info to remove for stream ID {}", local == null ? "NO" : "a", streamID);
            if (cached != null) {
                domainsToRemove.addAll(cached.getValidatedDomains());
            }
            Log.trace("Removing validated domain(s) for stream ID {}: {}", streamID, String.join(", ", domainsToRemove));
        } finally {
            lock.unlock();
        }

        // Update list of sockets/sessions coming from the same remote domain
        domainsToRemove.forEach(domain -> CacheUtil.removeValueFromMultiValuedCache(domainSessionsCache, domain, streamID));
    }

    /**
     * Add a new session to be managed. The session has been authenticated and resource
     * binding has been done.
     *
     * @param session the session that was authenticated.
     */
    public void addSession(LocalClientSession session) {
        // Add session to the routing table (routing table will know session is not available yet)
        routingTable.addClientRoute(session.getAddress(), session);
        // Remove the pre-Authenticated session but remember to use the temporary ID as the key
        localSessionManager.removePreAuthenticatedSession(session);
        SessionEventDispatcher.EventType event = session.getAuthToken().isAnonymous() ?
                SessionEventDispatcher.EventType.anonymous_session_created :
                SessionEventDispatcher.EventType.session_created;
        // Fire session created event.
        SessionEventDispatcher.dispatchEvent(session, event);
        if (ClusterManager.isClusteringStarted()) {
            // Track information about the session and share it with other cluster nodes
            sessionInfoCache.put(session.getAddress().toString(), new ClientSessionInfo(session));
        }
    }

    /**
     * Notification message sent when a client sent an available presence for the session. Making
     * the session available means that the session is now eligible for receiving messages from
     * other clients. Sessions whose presence is not available may only receive packets (IQ packets)
     * from the server. Therefore, an unavailable session remains invisible to other clients.
     *
     * @param session the session that receieved an available presence.
     * @param presence the presence for the session.
     */
    public void sessionAvailable(LocalClientSession session, Presence presence) {
        if (session.getAuthToken().isAnonymous()) {
            // Anonymous session always have resources so we only need to add one route. That is
            // the route to the anonymous session
            routingTable.addClientRoute(session.getAddress(), session);
        }
        else {
            // A non-anonymous session is now available
            // Add route to the new session
            routingTable.addClientRoute(session.getAddress(), session);
            // Broadcast presence between the user's resources
            broadcastPresenceOfOtherResource(session);
        }
    }

    /**
     * Returns true if the session should broadcast presences to all other resources for the
     * current client. When disabled it is not possible to broadcast presence packets to another
     * resource of the connected user. This is desirable if you have a use case where you have
     * many resources attached to the same user account.
     *
     * @return true if presence should be broadcast to other resources of the same account
     */
    public static boolean isOtherResourcePresenceEnabled() {
        return JiveGlobals.getBooleanProperty("xmpp.client.other-resource.presence", true);
    }

    /**
     * Sends the presences of other connected resources to the resource that just connected.
     *
     * @param session the newly created session.
     */
    private void broadcastPresenceOfOtherResource(LocalClientSession session) {
        if (!SessionManager.isOtherResourcePresenceEnabled()) {
            return;
        }
        Presence presence;
        // Get list of sessions of the same user
        JID searchJID = new JID(session.getAddress().getNode(), session.getAddress().getDomain(), null);
        List<JID> addresses = routingTable.getRoutes(searchJID, searchJID);
        for (JID address : addresses) {
            if (address.equals(session.getAddress())) {
                continue;
            }
            // Send the presence of an existing session to the session that has just changed
            // the presence
            ClientSession userSession = routingTable.getClientRoute(address);
            presence = userSession.getPresence().createCopy();
            presence.setTo(session.getAddress());
            session.process(presence);
        }
    }

    /**
     * Broadcasts presence updates from the originating user's resource to any of the user's
     * existing available resources (including the resource from where the update originates).
     *
     * @param originatingResource the full JID of the session that sent the presence update.
     * @param presence the presence.
     */
    public void broadcastPresenceToResources( JID originatingResource, Presence presence) {
        // RFC 6121 4.4.2 says we always send to the originating resource.
        // Also RFC 6121 4.2.2 for updates.
        presence.setTo(originatingResource);
        routingTable.routePacket(originatingResource, presence);
        if (!SessionManager.isOtherResourcePresenceEnabled()) {
            return;
        }
        // Get list of sessions of the same user
        JID searchJID = new JID(originatingResource.getNode(), originatingResource.getDomain(), null);
        List<JID> addresses = routingTable.getRoutes(searchJID, searchJID);
        for (JID address : addresses) {
            if (!originatingResource.equals(address)) {
                // Send the presence of the session whose presence has changed to
                // this user's other session(s)
                presence.setTo(address);
                routingTable.routePacket(address, presence);
            }
        }
    }

    /**
     * Notification message sent when a client sent an unavailable presence for the session. Making
     * the session unavailable means that the session is not eligible for receiving messages from
     * other clients.
     *
     * <p>The route is left unchanged when another session has replaced this one for its address.
     *
     * @param session the session that received an unavailable presence.
     */
    public void sessionUnavailable(LocalClientSession session) {
        if (routingTable != null && !session.getAddress().toBareJID().trim().isEmpty()) {
            // Ownership is checked and the route updated under one lock, so that a replaced session cannot take back the route of the session that replaced it.
            final Lock lock = routingTable.getClientRouteLock(session.getAddress());
            lock.lock();
            try {
                final ClientSession current = routingTable.getClientRoute(session.getAddress());
                if (current != null && !isSameSession(session, current)) {
                    Log.debug("Not updating the route of '{}' for session {} that became unavailable, as {} has replaced it.", session.getAddress(), session.getStreamID(), describeSession(current));
                    return;
                }
                // Update route to unavailable session (anonymous or not)
                routingTable.addClientRoute(session.getAddress(), session); // Note that _adding_ the route is not a typo, as previously assumed. See OF-2210 and OF-2012.
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Change the priority of a session, that was already available, associated with the sender.
     *
     * @param session   The session whose presence priority has been modified
     * @param oldPriority The old priority for the session
     */
    public void changePriority(LocalClientSession session, int oldPriority) {
        if (session.getAuthToken().isAnonymous()) {
            // Do nothing if the session belongs to an anonymous user
            return;
        }
        int newPriority = session.getPresence().getPriority();
        if (newPriority < 0 || oldPriority >= 0) {
            // Do nothing if new presence priority is not positive and old presence negative
            return;
        }

        // Check presence's priority of other available resources
        JID searchJID = session.getAddress().asBareJID();
        for (JID address : routingTable.getRoutes(searchJID, searchJID)) {
            if (address.equals(session.getAddress())) {
                continue;
            }
            ClientSession otherSession = routingTable.getClientRoute(address);
            if (otherSession.getPresence().getPriority() >= 0) {
                return;
            }
        }

        // User sessions had negative presence before this change so deliver messages
        if (!session.isAnonymousUser() && session.canFloodOfflineMessages()) {
            OfflineMessageStore messageStore = server.getOfflineMessageStore();
            Collection<OfflineMessage> messages = messageStore.getMessages(session.getAuthToken().getUsername(), true);
            for (Message message : messages) {
                session.process(message);
            }
        }
    }

    public boolean isAnonymousClientSession(@Nonnull final String username) {
        // JID's node and resource are the same for anonymous sessions
        final JID address = new JID(username, serverName, username, true);
        return isAnonymousClientSession(address);
    }

    public boolean isAnonymousClientSession(@Nonnull final JID address) {
        // JID's node and resource are the same for anonymous sessions. When provided with a bare JID, 'auto-complete' it.
        final JID correctedJid = address.getResource() != null ? address : new JID(address.getNode(), address.getDomain(), address.getNode(), true);
        final ClientSession session = getSession(correctedJid);
        return session != null && session.isAnonymousUser();
    }

    public boolean isActiveRoute(String username, String resource) {
        boolean hasRoute = false;
        Session session = routingTable.getClientRoute(new JID(username, serverName, resource));
        // Makes sure the session is still active
        if (session != null && !session.isClosed()) {
            hasRoute = session.validate();
        }

        return hasRoute;
    }

    /**
     * Returns the session responsible for this JID data. The returned Session may have never sent
     * an available presence (thus not have a route) or could be a Session that hasn't
     * authenticated yet (i.e. preAuthenticatedSessions).
     *
     * @param from the sender of the packet.
     * @return the <code>Session</code> associated with the JID.
     */
    public ClientSession getSession(JID from) {
        // Return null if the JID is null or belongs to a foreign server. If the server is
        // shutting down then serverName will be null so answer null too in this case.
        if (from == null || serverName == null || !serverName.equals(from.getDomain())) {
            return null;
        }

        // Initially Check preAuthenticated Sessions
        if (from.getResource() != null) {
            ClientSession session = localSessionManager.findPreAuthenticatedSession(from);
            if (session != null) {
                return session;
            }
        }

        if (from.getResource() == null || from.getNode() == null) {
            return null;
        }

        return routingTable.getClientRoute(from);
    }

    /**
     * Returns all sessions responsible for this JID. The returned Sessions may have never sent
     * an available presence (thus not have a route) or could be a Session that hasn't
     * authenticated yet (i.e. preAuthenticatedSessions).
     *
     * If the provided JID is a full JID, this method behaves exactly like {@link #getSession(JID)},
     * but returns the singular result (if any) in a collection of one element. If that method returned null,
     * this method returns an empty collection.
     *
     * @param from the sender of the packet.
     * @return the <code>Session</code> associated with the JID.
     * @see #getSessions(String) returns only 'available' sessions for a user.
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3132">OF-3132: When obtaining user sessions for bare JID, not all sessions are returned</a>
     */
    public Collection<ClientSession> getSessions(JID from) {
        // Return null if the JID is null or belongs to a foreign server. If the server is
        // shutting down then serverName will be null so answer null too in this case.
        if (from == null || serverName == null || !serverName.equals(from.getDomain())) {
            return Collections.emptyList();
        }

        if (from.getResource() != null) {
            final ClientSession fullJidResult = getSession(from);
            return fullJidResult == null ? Collections.emptyList() : List.of(fullJidResult);
        }

        if (from.getNode() == null) {
            return Collections.emptyList();
        }

        return routingTable.getClientsRoutes(false).stream()
            .filter(clientSession -> from.getNode().equals(clientSession.getAddress().getNode())
                && serverName.equals(clientSession.getAddress().getDomain()))
            .toList();
    }

    /**
     * Returns a list that contains all authenticated client sessions connected to the server.
     * The list contains sessions of anonymous and non-anonymous users.
     *
     * @return a list that contains all client sessions connected to the server.
     */
    public Collection<ClientSession> getSessions() {
        return routingTable.getClientsRoutes(false);
    }


    public Collection<ClientSession> getSessions(SessionResultFilter filter) {
        List<ClientSession> results = new ArrayList<>();
        if (filter != null) {
            // Grab all the matching sessions
            results.addAll(getSessions());

            // Now we have a copy of the references so we can spend some time
            // doing the rest of the filtering without locking out session access
            // so let's iterate and filter each session one by one
            List<ClientSession> filteredResults = new ArrayList<>();
            for (ClientSession session : results) {
                // Now filter on creation date if needed
                filteredResults.add(session);
            }

            // Sort list.
            filteredResults.sort(filter.getSortComparator());

            int maxResults = filter.getNumResults();
            if (maxResults == SessionResultFilter.NO_RESULT_LIMIT) {
                maxResults = filteredResults.size();
            }

            // Now generate the final list. I believe it's faster to to build up a new
            // list than it is to remove items from head and tail of the sorted tree
            List<ClientSession> finalResults = new ArrayList<>();
            int startIndex = filter.getStartIndex();
            Iterator<ClientSession> sortedIter = filteredResults.iterator();
            for (int i = 0; sortedIter.hasNext() && finalResults.size() < maxResults; i++) {
                ClientSession result = sortedIter.next();
                if (i >= startIndex) {
                    finalResults.add(result);
                }
            }
            return finalResults;
        }
        return results;
    }

    /**
     * Returns the incoming server session hosted by this JVM that matches the specified stream ID.
     *
     * @param streamID the stream ID that identifies the incoming server session hosted by this JVM.
     * @return the incoming server session hosted by this JVM or null if none was found.
     */
    public LocalIncomingServerSession getIncomingServerSession(StreamID streamID) {
        return localSessionManager.getIncomingServerSession(streamID);
    }

    /**
     * Returns the list of sessions that were originated by a remote server. The list will be
     * ordered chronologically.
     *
     * IncomingServerSession can only receive packets from the remote
     * server but are not capable of sending packets to the remote server.
     *
     * @param domain the name of the remote server.
     * @return the sessions that were originated by a remote server.
     */
    public List<IncomingServerSession> getIncomingServerSessions(String domain) {
        List<StreamID> streamIDs;
        // Get list of sockets/sessions coming from the remote domain
        Lock lock = domainSessionsCache.getLock(domain);
        lock.lock();
        try {
            streamIDs = domainSessionsCache.get(domain);
        }
        finally {
            lock.unlock();
        }

        if (streamIDs == null) {
            return Collections.emptyList();
        }
        else {
            // Collect the sessions associated to the found stream IDs
            List<IncomingServerSession> sessions = new ArrayList<>();
            for (StreamID streamID : streamIDs) {
                // Search in local hosted sessions
                IncomingServerSession session = localSessionManager.getIncomingServerSession(streamID);
                RemoteSessionLocator locator = server.getRemoteSessionLocator();
                if (session == null && locator != null) {
                    // Get the node hosting this session
                    final IncomingServerSessionInfo incomingServerSessionInfo = incomingServerSessionInfoCache.get(streamID);
                    if (incomingServerSessionInfo != null) {
                        session = locator.getIncomingServerSession(incomingServerSessionInfo.getNodeID().toByteArray(), streamID);
                    }
                }
                if (session != null) {
                    sessions.add(session);
                }
            }
            return sessions;
        }
    }

    /**
     * Returns a session that was originated from this server to a remote server.
     * OutgoingServerSession an only send packets to the remote server but are not capable of
     * receiving packets from the remote server.
     *
     * @param pair DomainPair describing the local and remote servers.
     * @return a session that was originated from this server to a remote server.
     */
    public OutgoingServerSession getOutgoingServerSession(DomainPair pair) {
        return routingTable.getServerRoute(pair);
    }
    public List<OutgoingServerSession> getOutgoingServerSessions(String host) {
        List<OutgoingServerSession> sessions = new LinkedList<>();
        for (DomainPair pair : routingTable.getServerRoutes()) {
            if (pair.getRemote().equals(host)) {
                sessions.add(routingTable.getServerRoute(pair));
            }
        }
        return sessions;
    }

    /**
     * Return all user sessions that match the definition of RoutingTable#getRoutes (notably, the sessions are
     * 'available' / have sent initial presence).
     *
     * @param username The user for which to return sessions
     * @return sessions for the user
     * @see #getSessions(JID) can return all sessions of a user (including those that are not 'available').
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3132">OF-3132: When obtaining user sessions for bare JID, not all sessions are returned</a>
     */
    public Collection<ClientSession> getSessions(String username) {
        List<ClientSession> sessionList = new ArrayList<>();
        if (username != null && serverName != null) {
            List<JID> addresses = routingTable.getRoutes(new JID(username, serverName, null, true), null);
            for (JID address : addresses) {
                sessionList.add(routingTable.getClientRoute(address));
            }
        }
        return sessionList;
    }

    /**
     * Returns number of client sessions that are connected to the server. Sessions that
     * are authenticated and not authenticated will be included
     *
     * @param onlyLocal true if only sessions connected to this JVM will be considered. Otherwise count cluster wise.
     * @return number of client sessions that are connected to the server.
     */
    public int getConnectionsCount(boolean onlyLocal) {
        int total = connectionsCounter.get();
        if (!onlyLocal) {
            Collection<Integer> results =
                    CacheFactory.doSynchronousClusterTask(new GetSessionsCountTask(false), false);
            for (Integer result : results) {
                if (result == null) {
                    continue;
                }
                total = total + result;
            }
        }
        return total;
    }

    /**
     * Returns number of client sessions that are authenticated with the server. This includes
     * anonymous and non-anoymous users.
     *
     * @param onlyLocal true if only sessions connected to this JVM will be considered. Otherwise count cluster wise.
     * @return number of client sessions that are authenticated with the server.
     */
    public int getUserSessionsCount(boolean onlyLocal) {
        int total = routingTable.getClientsRoutes(true).size();
        if (!onlyLocal) {
            Collection<Integer> results =
                    CacheFactory.doSynchronousClusterTask(new GetSessionsCountTask(true), false);
            for (Integer result : results) {
                if (result == null) {
                    continue;
                }
                total = total + result;
            }
        }
        return total;
    }

    /**
     * Returns number of sessions coming from remote servers. <i>Current implementation is only counting
     * sessions connected to this JVM and not adding up sessions connected to other cluster nodes.</i>
     *
     * @param onlyLocal true if only sessions connected to this JVM will be considered. Otherwise count cluster wise.
     * @return number of sessions coming from remote servers.
     */
    public int getIncomingServerSessionsCount(boolean onlyLocal) {
        int total = localSessionManager.getIncomingServerSessions().size();
        if (!onlyLocal) {
            // TODO Implement this when needed
        }
        return total;
    }

    /**
     * Returns the number of sessions for a user that are available. For the count
     * of all sessions for the user, including sessions that are just starting
     * or closed.
     *
     * @see #getConnectionsCount(boolean)
     * @param username the user.
     * @return number of available sessions for a user.
     */
    public int getActiveSessionCount(String username) {
        return routingTable.getRoutes(new JID(username, serverName, null, true), null).size();
    }

    public int getSessionCount(String username) {
        return getSessions(new JID(username, serverName, null, true)).size();
    }

    /**
     * Returns a collection with the established sessions from external components.
     *
     * @return a collection with the established sessions from external components.
     */
    public Collection<ComponentSession> getComponentSessions() {
        List<ComponentSession> sessions = new ArrayList<>();
        // Add sessions of external components connected to this JVM
        sessions.addAll(localSessionManager.getComponentsSessions());
        // Add sessions of external components connected to other cluster nodes
        RemoteSessionLocator locator = server.getRemoteSessionLocator();
        if (locator != null) {
            for (Map.Entry<String, HashSet<NodeID>> entry : componentSessionsCache.entrySet()) {
                for (NodeID nodeID : entry.getValue()) {
                    if (!server.getNodeID().equals(nodeID)) {
                        sessions.add(locator.getComponentSession(nodeID.toByteArray(), new JID(entry.getKey())));
                    }
                }
            }
        }
        return sessions;
    }

    /**
     * Returns the session of the component whose domain matches the specified domain.
     *
     * @param domain the domain of the component session to look for.
     * @return the session of the component whose domain matches the specified domain.
     */
    public ComponentSession getComponentSession(String domain) {
        // Search in the external components connected to this JVM
        for (ComponentSession session : localSessionManager.getComponentsSessions()) {
            if (domain.equals(session.getAddress().getDomain())) {
                return session;
            }
        }
        // Search in the external components connected to other cluster nodes
        RemoteSessionLocator locator = server.getRemoteSessionLocator();
        if (locator != null) {
            Set<NodeID> nodeIDs = componentSessionsCache.get(domain);
            if (nodeIDs != null) {
                for (NodeID nodeID : nodeIDs ) {
                    // TODO Think of a better way to pick a component.
                    return locator.getComponentSession( nodeID.toByteArray(), new JID(domain) );
                }
            }
        }
        return null;
    }

    /**
     * Returns a collection with the domain names of the remote servers that currently have an
     * incoming server connection to this server.
     *
     * @return a collection with the domains of the remote servers that currently have an
     *         incoming server connection to this server.
     */
    public Collection<String> getIncomingServers() {
        return domainSessionsCache.keySet();
    }

    /**
     * Returns a collection with the domain names of the remote servers that currently may receive
     * packets sent from this server.
     *
     * @return a collection with the domains of the remote servers that currently may receive
     *         packets sent from this server.
     */
    public Collection<String> getOutgoingServers() {
        return routingTable.getServerHostnames();
    }

    /**
     * Returns remote domains for which the latest outgoing server-to-server connection establishment
     * attempt failed.
     *
     * Entries are cleared when a subsequent outgoing attempt to the same remote domain succeeds.
     *
     * @return a collection of remote server domains.
     */
    public Collection<String> getFailedServers() {
        return OutgoingSessionPromise.getInstance().getFailedServers();
    }

    public Collection<DomainPair> getOutgoingDomainPairs() {
        return routingTable.getServerRoutes();
    }

    /**
     * Broadcasts the given data to all connected sessions. Excellent
     * for server administration messages.
     *
     * @param packet the packet to be broadcast.
     */
    public void broadcast(Message packet) {
        routingTable.broadcastPacket(packet, false);
    }

    /**
     * Broadcasts the given data to all connected sessions for a particular
     * user. Excellent for updating all connected resources for users such as
     * roster pushes.
     *
     * @param username the user to send the boradcast to.
     * @param packet the packet to be broadcast.
     * @throws PacketException if a packet exception occurs.
     */
    public void userBroadcast(String username, Packet packet) throws PacketException {
        for (final ClientSession session : getSessions(new JID(username, serverName, null))) {
            packet.setTo(session.getAddress());
            session.process(packet);
        }
    }

    /**
     * Returns the lock of a full address, which keeps the end of a client session for that address apart from the
     * binding of that address by another session. Unlike the lock of the route, it does not cover the other resources
     * of the user. Take it before the lock of the route, never while holding that.
     *
     * @param address a full address.
     * @return the lock of that address (never null).
     */
    @VisibleForTesting
    Lock getAddressLock(@Nonnull final JID address)
    {
        // OF-3543: Not a lock of a cache that holds data: in a cluster, such a lock also makes writes of that key wait, also those of nodes that do not take this lock.
        return addressLocksCache.getLock(address.toString());
    }

    /**
     * Ends a client session: if it still owns the route for its address, routes an unavailable presence on its behalf,
     * which informs the user's contacts and the entities that the session sent directed presence to, and removes it.
     *
     * <p>The lock of the address is held from that check until the session has been removed. A session that binds the
     * same address meanwhile, which needs that lock, therefore takes the route only after this session is gone: the
     * presence does not apply to that session, is sent before that session can send its own, and the route of this
     * session no longer stands in its way. Other resources of the same user are not held up by this.
     *
     * @param session the session that is ending.
     * @param sendPresence whether to route the unavailable presence when the session owns the route.
     * @param removeWhenReplaced whether to remove the session also when another session replaced it for its address.
     * @return true if the session owned the route for its address.
     */
    private boolean endClientSession(@Nonnull final LocalClientSession session, final boolean sendPresence, final boolean removeWhenReplaced)
    {
        final Lock lock = getAddressLock(session.getAddress());
        lock.lock();
        try {
            final boolean owner = isRouteOwner(session);
            try {
                if (!owner) {
                    // OF-3543: Expected when the client bound the same resource anew, possibly on another cluster node.
                    Log.debug("Ending session '{}' ({}) was replaced by another session for its address: not sending unavailable presence for it{}.", session.getAddress(), session.getStreamID(), removeWhenReplaced ? "" : ", and not removing it");
                } else if (sendPresence) {
                    final Presence presence = new Presence();
                    presence.setType(Presence.Type.unavailable);
                    presence.setFrom(session.getAddress());
                    try {
                        router.route(presence);
                    } catch (final RuntimeException e) {
                        Log.warn("Unable to route the unavailable presence of ending session '{}' ({}).", session.getAddress(), session.getStreamID(), e);
                    }
                }
            } finally {
                if (owner || removeWhenReplaced) {
                    removeSession(session);
                }
            }
            return owner;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Determines whether the supplied session currently owns the client route for its own address.
     *
     * @param session the session being evaluated (may be null).
     * @return true if the session currently owns the route for its own address.
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3318">OF-3318: SessionManager teardown ownership</a>
     */
    private boolean isRouteOwner(final ClientSession session)
    {
        if (session == null) {
            return false;
        }
        // Resource binding holds this lock while it replaces a session, so the answer reflects a replacement in progress.
        final ClientSession current;
        final Lock lock = routingTable.getClientRouteLock(session.getAddress());
        lock.lock();
        try {
            current = routingTable.getClientRoute(session.getAddress());
        } finally {
            lock.unlock();
        }

        // Not decided by object identity: the route can lead to a session on another cluster node (OF-3543).
        return current != null && isSameSession(session, current);
    }

    /**
     * Removes a session.
     *
     * @param session the session.
     * @return true if the requested session was successfully removed.
     */
    public boolean removeSession(LocalClientSession session) {
        // Do nothing if session is null or if the server is shutting down. Note: When the server
        // is shutting down the serverName will be null.
        if (session == null || serverName == null) {
            return false;
        }

        AuthToken authToken = session.getAuthToken();
        // Consider session anonymous (for this matter) if we are closing a session that never authenticated
        boolean anonymous = authToken == null || authToken.isAnonymous();
        return removeSession(session, session.getAddress(), anonymous, false);
    }

    /**
     * Removes a session.
     * <p>
     * A session derived from {@code fullJID} that is hosted on another cluster node is removed only when that node has
     * left the cluster.
     *
     * @param session the session or null when session is derived from fullJID.
     * @param fullJID the address of the session.
     * @param anonymous true if the authenticated user is anonymous.
     * @param forceUnavailable true if an unavailable presence must be created and routed.
     * @return true if the requested session was successfully removed.
     */
    public boolean removeSession(ClientSession session, JID fullJID, boolean anonymous, boolean forceUnavailable) {
        // Do nothing if server is shutting down. Note: When the server
        // is shutting down the serverName will be null.
        if (serverName == null) {
            return false;
        }

        final boolean lookedUp = session == null;
        if (lookedUp) {
            session = getSession(fullJID);
        }

        // OF-3318: Only the session that currently OWNS the route may remove it, emit the server-side unavailable, or
        // clear the session-info cache (two LocalClientSession instances can briefly exist for the same full JID - for
        // example after a reconnect. Only one owns the route). A stale teardown must not tear down the live session's
        // route or mark it offline.
        // Ownership is captured before removal (the route still exists at this point). Bookkeeping (session_destroyed
        // dispatch) is still performed for stale sessions below, so they are not leaked.
        // Ownership is checked and the route removed under one lock: a session that replaces this one installs its route
        // under that lock, and must not lose it to a check that was made before it did.
        final ClientSession current;
        final boolean ownsRoute;
        final boolean removed;
        final Lock routeLock = routingTable.getClientRouteLock(fullJID);
        routeLock.lock();
        try {
            current = (session == null) ? null : routingTable.getClientRoute(fullJID);
            if (current != null && lookedUp && session instanceof RemoteSession) {
                // OF-3517: never ask a looked-up remote session for its stream ID: a node that has left removes it again, endlessly.
                final NodeID lookedUpNode = ((RemoteSession) session).getNodeID();
                final NodeID routeNode = (current instanceof RemoteSession) ? ((RemoteSession) current).getNodeID() : null; // null: a local session
                if (!lookedUpNode.equals(routeNode)) {
                    // OF-3318: the client has bound to this or another cluster node since. Leave that session and its route alone.
                    Log.debug("Not removing {}: it was looked up as a session on cluster node {}, but its route now points to a session on {}.", fullJID, lookedUpNode, routeNode == null ? "this cluster node" : routeNode);
                    return false;
                }
                if (CacheFactory.getClusterNodeInfo(routeNode.toByteArray()) != null) {
                    // OF-3517: both reads name the same node when the client bound there before this call. Only a departed node's route is removed here.
                    Log.debug("Not removing {}: its route points to a session on cluster node {}, which is still part of the cluster.", fullJID, routeNode);
                    return false;
                }
                ownsRoute = true;
            } else {
                ownsRoute = current != null && isSameSession(session, current);
            }

            // Remove route to the removed session (anonymous or not), but only when this session owns it.
            removed = ownsRoute && routingTable.removeClientRoute(fullJID);
        } finally {
            routeLock.unlock();
        }
        final boolean replacedByOther = current != null && !ownsRoute; // a route exists, owned by a different session
        if (replacedByOther) {
            Log.debug("Not removing the route of '{}' for closing session {}, as {} has replaced it.", fullJID, session.getStreamID(), describeSession(current));
        }

        if (removed) {
            // Fire session event.
            SessionEventDispatcher.dispatchEvent(session,
                anonymous ? SessionEventDispatcher.EventType.anonymous_session_destroyed : SessionEventDispatcher.EventType.session_destroyed
            );
        } else if (replacedByOther) {
            // OF-3318: a route for this address exists but is owned by a different session (StreamID mismatch):
            // this instance was replaced. Notify listeners so it is not leaked, without firing for null or
            // pre-auth sessions (which never had a route / never fired session_created).
            SessionEventDispatcher.dispatchEvent(session,
                anonymous ? SessionEventDispatcher.EventType.anonymous_session_destroyed : SessionEventDispatcher.EventType.session_destroyed
            );
        }

        // Remove the session from the pre-Authenticated sessions list (if present)
        boolean preauth_removed = session instanceof LocalClientSession && localSessionManager.removePreAuthenticatedSession((LocalClientSession) session);

        // If the user was still 'available' then send an unavailable presence, however (OF-3318) suppressed this for a
        // session that does not own the route, as routing it would mark the live session (the route owner) offline.
        if (forceUnavailable || (ownsRoute && session.getPresence().isAvailable())) {
            Presence offline = new Presence();
            offline.setFrom(fullJID);
            offline.setTo(new JID(null, serverName, null, true));
            offline.setType(Presence.Type.unavailable);
            router.route(offline);
        }

        // Stop tracking information about the session and share it with other cluster nodes.
        // Note that, unlike other caches, this cache is populated only when clustering is enabled.
        if (ownsRoute) { // OF-3318: only clear when this session owns the route, otherwise the live session's cached info is evicted.
            sessionInfoCache.remove(fullJID.toString());
        }

        if (removed || preauth_removed) {
            // Decrement the counter of user sessions, which counts only the sessions of this cluster node (OF-3517).
            if (!(session instanceof RemoteSession)) {
                connectionsCounter.decrementAndGet();
            }
            return true;
        }
        return false;
    }

    /**
     * Checks whether two client sessions are the same session.
     *
     * <p>A session that is hosted by this cluster node is never the same as a session that is hosted by another one. That
     * case is answered without a call to another cluster node.</p>
     *
     * @param session a client session.
     * @param other another client session.
     * @return true when both are the same session.
     */
    private static boolean isSameSession(@Nonnull final ClientSession session, @Nonnull final ClientSession other) {
        if ((session instanceof RemoteSession) != (other instanceof RemoteSession)) {
            return false;
        }
        return Objects.equals(session.getStreamID(), other.getStreamID());
    }

    /**
     * Describes a client session for a log entry, without a call to another cluster node for a session that it hosts.
     *
     * @param session a client session.
     * @return a short description of the session.
     */
    @Nonnull
    private static String describeSession(@Nonnull final ClientSession session) {
        return session instanceof RemoteSession remoteSession
            ? "a session on cluster node " + remoteSession.getNodeID()
            : "session " + session.getStreamID();
    }

    public int getConflictKickLimit() {
        return conflictLimit;
    }

    /**
     * Resolves any resource-binding conflict for the requested full JID and, if the conflict policy permits, binds the
     * resource to the (already authenticated) session - enforcing the single-session-per-full-JID invariant cluster-wide.
     *
     * Runs off the calling (packet-worker) thread on a dedicated bounded executor, because conflict resolution may
     * block on a synchronous cluster call when the conflicting session is remote (OF-3155/OF-3319). The caller is freed
     * immediately and completes the bind from the returned future.
     *
     * @param session   the authenticated session being bound (not null).
     * @param authToken the session's auth token (not null, not anonymous - anonymous sessions need no
     *                  conflict resolution; see {@link LocalClientSession#setAnonymousAuth()}).
     * @param resource  the already-resourceprep'd resource (not null).
     * @return a future completing with {@link BindResult#BOUND} or {@link BindResult#CONFLICT}; only
     *         unexpected errors complete it exceptionally.
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3319">OF-3319</a>
     */
    public CompletableFuture<BindResult> bindResource(@Nonnull final LocalClientSession session,
                                                      @Nonnull final AuthToken authToken,
                                                      @Nonnull final String resource)
    {
        final String username = authToken.getUsername().toLowerCase();
        final JID desiredJid = new JID(username, serverName, resource, true);

        try {
            return submitBindTask(() -> resolveConflictAndBind(session, authToken, resource, desiredJid));
        } catch (final RejectedExecutionException e) {
            // OF-3319: the dedicated bind-conflict pool is saturated. Fail CLOSED: refuse this bind rather than admit a
            // potentially-duplicate session or block a packet worker.
            Log.warn("Unable to schedule resource-binding conflict resolution for '{}' (bind-conflict executor saturated). Rejecting bind to preserve single-session-per-JID and protect packet processing.", desiredJid);
            return CompletableFuture.completedFuture(BindResult.CONFLICT);
        }
    }

    /**
     * Submits the bind-conflict resolution task to the dedicated executor. Extracted as a seam so tests can simulate
     * executor saturation by overriding this to throw {@link RejectedExecutionException}; production code must not
     * override it.
     *
     * @param task the conflict-resolution-and-install work to run off the calling thread.
     * @return a future completing with the task's result.
     * @throws RejectedExecutionException if the executor cannot accept the task (caller translates this to a fail-closed reject).
     */
    protected CompletableFuture<BindResult> submitBindTask(@Nonnull final Supplier<BindResult> task)
    {
        return CompletableFuture.supplyAsync(task, bindConflictExecutor);
    }

    /**
     * Performs the locked conflict-resolution-and-install for {@link #bindResource}. Runs on
     * {@code bindConflictExecutor}. See {@link #bindResource} for the full contract.
     */
    @VisibleForTesting
    BindResult resolveConflictAndBind(@Nonnull final LocalClientSession session,
                                              @Nonnull final AuthToken authToken,
                                              @Nonnull final String resource,
                                              @Nonnull final JID desiredJid)
    {
        // Lock-free, off-worker: clear a closed/detached prior session cluster-wide BEFORE taking the lock.
        // removeDetached re-enters terminateDetached -> the bare-JID lock on another thread, so it must not run while we hold that lock.
        final ClientSession pre = routingTable.getClientRoute(desiredJid);
        if (pre != null && pre.isClosed()) {
            CacheFactory.doSynchronousClusterTask(new ClientSessionTask(desiredJid, RemoteSessionTask.Operation.removeDetached), true);
        }

        // OF-3543: A session that is ending for this address holds this lock until it is removed, so that its unavailable presence cannot apply to the session bound here.
        final Lock addressLock = getAddressLock(desiredJid);
        final Duration addressLockTimeout = BIND_ADDRESS_LOCK_TIMEOUT.getValue();
        boolean addressLockAcquired;
        try {
            addressLockAcquired = addressLock.tryLock();
            if (!addressLockAcquired) {
                // OF-3543: A bind that waits holds a thread of the bind pool, which refuses all binds when it has none left. Let at most half of it wait for address locks.
                final int maxWaits = (bindConflictExecutor != null ? bindConflictExecutor.getMaximumPoolSize() : BIND_CONFLICT_SERVICE_MAX_POOL_SIZE.getValue()) / 2;
                if (addressLockWaits.incrementAndGet() > maxWaits) {
                    addressLockWaits.decrementAndGet();
                    Log.debug("Rejecting bind of '{}' without waiting for its address lock, as {} other binds already wait for theirs.", desiredJid, maxWaits);
                    return BindResult.CONFLICT;
                }
                try {
                    addressLockAcquired = addressLock.tryLock(addressLockTimeout.toMillis(), TimeUnit.MILLISECONDS);
                } finally {
                    addressLockWaits.decrementAndGet();
                }
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            Log.warn("Interrupted while acquiring the address lock for '{}'. Rejecting bind.", desiredJid);
            return BindResult.CONFLICT;
        }
        if (!addressLockAcquired) {
            Log.warn("Could not acquire the address lock for '{}' within {}, as a session for that address is still ending. Rejecting bind to preserve single-session-per-JID.", desiredJid, addressLockTimeout);
            return BindResult.CONFLICT;
        }
        try {
            return resolveConflictAndBindUnderAddressLock(session, authToken, resource, desiredJid, BIND_CONFLICT_SERVICE_LOCK_TIMEOUT.getValue());
        } finally {
            addressLock.unlock();
        }
    }

    /**
     * Performs the part of {@link #resolveConflictAndBind} that runs while the lock of the address is held: it takes the
     * lock of the route, resolves any conflict and installs the route.
     */
    private BindResult resolveConflictAndBindUnderAddressLock(@Nonnull final LocalClientSession session,
                                                              @Nonnull final AuthToken authToken,
                                                              @Nonnull final String resource,
                                                              @Nonnull final JID desiredJid,
                                                              @Nonnull final Duration timeout)
    {
        final Lock lock = routingTable.getClientRouteLock(desiredJid);

        final boolean acquired;
        try {
            acquired = lock.tryLock(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final InterruptedException e) {
            // The clustered lock implementation reports an interrupt as 'not acquired' and swallows the InterruptedException;
            // restore the flag so shutdown/cancellation remains observable, and fail closed.
            Thread.currentThread().interrupt();
            Log.warn("Interrupted while acquiring bind-conflict lock for '{}'. Rejecting bind.", desiredJid);
            return BindResult.CONFLICT;
        }

        if (!acquired) {
            Log.warn("Could not acquire bind-conflict lock for '{}' within {}. Rejecting bind to preserve single-session-per-JID.", desiredJid, timeout);
            return BindResult.CONFLICT;
        }

        try
        {
            LocalClientSession kickedDetachedSession = null;

            // Re-obtain ClientRoute, now under the lock: The closed session may have just been cleared; a live session
            // may have raced in. Decide based on what the route is NOW, not what it was before the lock.
            final ClientSession oldSession = routingTable.getClientRoute(desiredJid);
            if (oldSession != null && !oldSession.isClosed()) {
                // removeDetached for a closed prior session is handled lock-free above, before this lock was acquired:
                // that task re-enters this same bare-JID lock on another thread and would deadlock if run here. So only
                // a live conflict remains to resolve.
                final int conflictLimit = getConflictKickLimit();

                if (conflictLimit == NEVER_KICK) {
                    Log.debug("Conflict resolution for '{}' is 'NEVER KICK'. Rejecting bind with 'conflict'.", desiredJid);
                    return BindResult.CONFLICT;
                }

                final int conflictCount = oldSession.incrementConflictCount();
                if (conflictCount <= conflictLimit) {
                    Log.debug("Conflict resolution for '{}' does not (yet) permit kicking the existing session. Conflict count: {}, limit: {}. Rejecting bind with 'conflict'.", desiredJid, conflictCount, conflictLimit);
                    return BindResult.CONFLICT;
                }

                // Kick the prior owner. close() may be a bounded synchronous cluster RPC when the old session is remote;
                // it runs here (off-worker) and inside the lock. The old session's route removal happens asynchronously
                // on its hosting node, but that is fine: we install the new route below under the same lock, and route
                // installation is last-write-wins, so our install is authoritative. OF-3318 ensures the (later) teardown
                // of the displaced session will not remove our freshly installed route.
                Log.debug("Kicking existing session for '{}' (conflict count {} exceeds limit {}).", desiredJid, conflictCount, conflictLimit);
                oldSession.close(new StreamError(StreamError.Condition.conflict));

                // OF-1923: a kicked session must never be resumed.
                if (oldSession instanceof LocalClientSession localOldSession && removeDetached(localOldSession)) {
                    kickedDetachedSession = localOldSession;
                }
            }
            // else: oldSession == null (cleared, or never existed) or isClosed (will be gone): safe to install the new session's route..

            // Install the new session's route.
            session.setAuthToken(authToken, resource);
            if (kickedDetachedSession != null) {
                // OF-3442: The kicked session has no connection whose close handles its unacknowledged stanzas. They are handled once the client has the result of this bind.
                session.setSessionData(REPLACED_DETACHED_SESSION, kickedDetachedSession);
            }
            return BindResult.BOUND;
        }
        catch (final RuntimeException e)
        {
            Log.error("Unexpected error while resolving bind conflict for '{}'. Rejecting bind.", desiredJid, e);
            return BindResult.CONFLICT;
        }
        finally
        {
            lock.unlock();
        }
    }

    /**
     * Handles the unacknowledged stanzas of the detached session that a successful bind of a resource to the provided
     * session replaced, if any, like those of any other session that closes without being resumed (XEP-0198 § 4).
     * Messages are routed to the provided session, which now owns the resource, and IQ requests get an error.
     *
     * Invoke this after the result of the bind was delivered to the client, so that the client receives that result
     * before these stanzas. The stanzas are handled asynchronously, unless the replaced session was resumed in the
     * meantime, as it then delivers them itself.
     *
     * @param session the session to which a resource was bound.
     */
    public void handleStanzasOfReplacedDetachedSession(@Nonnull final LocalClientSession session)
    {
        if (!(session.removeSessionData(REPLACED_DETACHED_SESSION) instanceof LocalClientSession replaced)) {
            return;
        }
        TaskEngine.getInstance().submit(() -> {
            if (replaced.getConnection() != null) {
                // OF-3442: A resumption that raced the bind reattached the session, which then delivers its stanzas itself.
                Log.debug("Not handling the unacknowledged stanzas of session '{}' ({}), which was resumed after a bind replaced it.", replaced.getAddress(), replaced.getStreamID());
                return;
            }
            try {
                replaced.getStreamManager().onClose(router, serverAddress);
            } catch (final Throwable t) {
                Log.warn("Unable to handle the unacknowledged stanzas of detached session '{}' ({}), which was replaced by session '{}' for the same resource.", replaced.getAddress(), replaced.getStreamID(), session.getStreamID(), t);
            }
        });
    }

    /**
     * Arranges for any detached session for the provided address on other cluster nodes to be ended once the provided
     * session has bound a resource, or has closed without binding one. Use this when the client of the provided session
     * tried to resume such a session on this cluster node, which is not possible.
     *
     * <p>When the client binds the same resource, the detached session has been replaced by the time that it is ended,
     * so that it ends without sending presence on behalf of the new session. In other cases, its unavailable presence is
     * sent as usual.
     *
     * @param session the session of the client that tried to resume a session.
     * @param address the full address of the session that the client tried to resume.
     * @see #terminateDeferredDetachedSessions(LocalClientSession)
     */
    public void deferTerminationOfDetachedSessions(@Nonnull final LocalClientSession session, @Nonnull final JID address)
    {
        Log.debug("Ending any detached session of '{}' on other cluster nodes once session {} has bound a resource or has closed.", address, session.getStreamID());
        session.setSessionData(DEFERRED_DETACHED_TERMINATION, address);
    }

    /**
     * Asks the other cluster nodes to end any detached session for the address that was provided to
     * {@link #deferTerminationOfDetachedSessions(LocalClientSession, JID)} for the provided session, if any. This does
     * not wait for them to do so. Invoke this after a resource was bound to the session, or when it closes.
     *
     * @param session the session for which ending detached sessions on other cluster nodes may have been deferred.
     */
    public void terminateDeferredDetachedSessions(@Nonnull final LocalClientSession session)
    {
        if (!(session.removeSessionData(DEFERRED_DETACHED_TERMINATION) instanceof JID address)) {
            return;
        }
        Log.debug("Asking other cluster nodes to end any detached session of '{}', as session {} has bound '{}' or is closing.", address, session.getStreamID(), session.getAddress());
        CacheFactory.doClusterTask(new ClientSessionTask(address, RemoteSessionTask.Operation.removeDetached));
    }

    /**
     * Returns true if the specified address belongs to a preauthenticated session. Preauthenticated
     * sessions are only available to the local cluster node when running inside a cluster.
     *
     * @param address the address of the session.
     * @return true if the specified address belongs to a preauthenticated session.
     */
    public boolean isPreAuthenticatedSession(JID address) {
        return localSessionManager.findPreAuthenticatedSession(address) != null;
    }

    public void setConflictKickLimit(int limit) {
        conflictLimit = limit;
        CONFLICT_LIMIT.setValue(limit);
    }

    public Locale getLocaleForSession(JID address)
    {
        if (address == null || !XMPPServer.getInstance().isLocal(address)) {
            return null;
        }

        final ClientSession session = getSession(address);
        if (session == null) {
            return null;
        }

        return session.getLanguage();
    }

    /**
     * Outcome of an attempt to bind a resource to a session.
     *
     * @see #bindResource(LocalClientSession, AuthToken, String)
     */
    public enum BindResult
    {
        /**
         * The resource was bound; the session now owns the route for its full JID.
         */
        BOUND,

        /**
         * The bind was rejected because a conflicting session for the same full JID could not be displaced under the
         * configured policy, or could not be displaced in time / the server was too busy to do so safely. The caller
         * must return a {@code conflict} stream/stanza error and MUST NOT treat the session as bound.
         */
        CONFLICT
    }

    private class ClientSessionListener implements ConnectionCloseListener
    {
        /**
         * Handle a client session that just closed.
         *
         * @param handback The session that just closed
         * @return a Future representing pending completion of the event listener invocation.
         */
        @Override
        public CompletableFuture<Void> onConnectionClosing(Object handback)
        {
            final LocalClientSession session = (LocalClientSession) handback;
            Log.trace("onConnectionClosing invoked for session with address {} and streamID {}: isDetached={}, resume={}, currentConnection={}.", session.getAddress(), session.getStreamID(), session.isDetached(), session.getStreamManager().getResume(), session.getConnection());
            // OF-3543: A session that closes without binding a resource can no longer replace the session that its client tried to resume.
            terminateDeferredDetachedSessions(session);

            // A close notification can arrive for a connection that has since been superseded by a resumed session
            // (XEP-0198, traditional or inline SASL2): the old connection is closed deliberately as part of the
            // handoff, but this listener callback is asynchronous and may run after the session has already been
            // reattached to a different, live connection. Treat that as a no-op rather than tearing down a session
            // that is connected right now.
            final Connection currentConnection = session.getConnection();
            if (currentConnection != null && !currentConnection.isClosed()) {
                Log.debug("Ignoring stale close notification for session with address {} and streamID {}: it already has a different, live connection.", session.getAddress(), session.getStreamID());
                return CompletableFuture.completedFuture(null);
            }

            if (session.isDetached()) {
                Log.debug("Closing client session with address {} and streamID {} is detached already; this is a no-op.", session.getAddress(), session.getStreamID());
                return CompletableFuture.completedFuture(null);
            }
            if (session.getStreamManager().getResume()) {
                Log.debug("Closing client session with address {} and streamID {} has SM enabled; detaching.", session.getAddress(), session.getStreamID());
                session.setDetached();
                return CompletableFuture.completedFuture(null);
            }

            CompletableFuture<Void> result = CompletableFuture.runAsync(() -> Log.debug("Closing client session with address {} and streamID {} that does not have SM resume.", session.getAddress(), session.getStreamID()));

            // OF-3318: Only emit unavailable when this closing session still owns the route (two LocalClientSession instances
            // can briefly exist for the same full JID - for example after a reconnect. Only one owns the route). Verifying
            // ownership (as terminateDetached() does for OF-1923) prevents sending unavailable presence for a live session
            // when a stale session closes.
            // Note that the session can't be removed before the unavailable presence has been sent (as session-provided data is used by the broadcast).
            result = result.thenRunAsync(() -> endClientSession(session, session.getPresence().isAvailable() || !session.wasAvailable(), true));

            // In the completion stage, remove the session if the previous stage failed (which means it'll be removed no matter if that stage had exceptions).
            return result.whenComplete((v,t) -> {
                try {
                    if (t != null) {
                        removeSession(session);
                    }
                } finally {
                    // OF-3442: Only once the session is removed are its unacknowledged stanzas routed like stanzas for an unavailable resource.
                    session.getStreamManager().onClose(router, serverAddress);
                }
            });
        }

        @Override
        public int getPriority() {
            // Openfire's built-in listeners should use a higher priority than listeners implemented by plugins / third parties.
            return ConnectionCloseListener.PRIO_BUILT_IN;
        }
    }

    private class IncomingServerSessionListener implements ConnectionCloseListener
    {
        /**
         * Handle an incoming server-to-server session that just closed.
         *
         * @param handback The session that just closed
         * @return a Future representing pending completion of the event listener invocation.
         */
        @Override
        public CompletableFuture<Void> onConnectionClosing(Object handback)
        {
            final LocalIncomingServerSession session = (LocalIncomingServerSession)handback;

            if (session.isDetached()) {
                Log.debug("Closing incoming server session with address {} and streamID {} is detached already; this is a no-op.", session.getAddress(), session.getStreamID());
                return CompletableFuture.completedFuture(null);
            }
            // OF-2425: When the session is resumed, the connection that closed can be one that it no longer uses. Read once, as resumption changes it.
            final Connection currentConnection = session.getConnection();
            if (currentConnection == null) {
                // Only a session that a resumption took from the detached sessions, or that was ended, has no connection while not detached.
                Log.debug("Ignoring close notification for incoming server session with address {} and streamID {}: it is not detached, and has no connection, as it is being resumed or was ended.", session.getAddress(), session.getStreamID());
                return CompletableFuture.completedFuture(null);
            }
            if (!currentConnection.isClosed()) {
                Log.debug("Ignoring stale close notification for incoming server session with address {} and streamID {}: it already has a different, live connection.", session.getAddress(), session.getStreamID());
                return CompletableFuture.completedFuture(null);
            }
            // OF-2425: A session that can be resumed keeps its validated domains registered until terminateDetached() ends it.
            if (session.getStreamManager().getResume()) {
                if (StreamManager.isServerResumptionEnabled()) {
                    // OF-2425: Detached only while it still uses the connection that closed, as it can have been resumed since the checks above.
                    if (!session.setDetachedIfConnectionIs(currentConnection)) {
                        Log.debug("Ignoring close notification for incoming server session with address {} and streamID {}: it no longer uses the connection that closed, as its stream was resumed meanwhile.", session.getAddress(), session.getStreamID());
                        return CompletableFuture.completedFuture(null);
                    }
                    Log.debug("Closing incoming server session with address {} and streamID {} can be resumed; detached. Its validated domains stay registered: {}", session.getAddress(), session.getStreamID(), session.getValidatedDomains());
                    return CompletableFuture.completedFuture(null);
                }
                Log.debug("Closing incoming server session with address {} and streamID {} is not detached, although its stream can be resumed, as the current settings do not allow resumption on server connections (Stream Management enabled: {}, resumption enabled: {}).", session.getAddress(), session.getStreamID(), StreamManager.SERVER_ACTIVE.getValue(), StreamManager.SERVER_RESUME_ENABLED.getValue());
            }

            CompletableFuture<Void> result = CompletableFuture.runAsync(() -> Log.debug("Closing incoming server session with address {} and streamID {}.", session.getAddress(), session.getStreamID()));

            // Remove all the domains that were registered for this server session.
            final Collection<CompletableFuture<Void>> tasks = new ArrayList<>();
            for (String domain : session.getValidatedDomains()) {
                tasks.add(CompletableFuture.runAsync(() -> unregisterIncomingServerSession(domain, session)));
            }

            return result.thenCompose(e -> CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0])));
        }

        @Override
        public int getPriority() {
            // Openfire's built-in listeners should use a higher priority than listeners implemented by plugins / third parties.
            return ConnectionCloseListener.PRIO_BUILT_IN;
        }
    }

    private class OutgoingServerSessionListener implements ConnectionCloseListener
    {
        /**
         * Handle an outgoing server-to-server session that just closed.
         *
         * @param handback The session that just closed
         * @return a Future representing pending completion of the event listener invocation.
         */
        @Override
        public CompletableFuture<Void> onConnectionClosing(Object handback)
        {
            final OutgoingServerSession session = (OutgoingServerSession)handback;

            if (session instanceof LocalOutgoingServerSession localSession) {
                if (localSession.isDetached()) {
                    Log.debug("Closing outgoing server session with address {} and streamID {} is detached already; this is a no-op.", session.getAddress(), session.getStreamID());
                    return CompletableFuture.completedFuture(null);
                }
                // OF-2425: When the session is resumed, the connection that closed can be one that it no longer uses. Read once, as resumption changes it.
                final Connection currentConnection = localSession.getConnection();
                if (currentConnection == null) {
                    // Only a session that a resumption took from the detached sessions, or that was ended, has no connection while not detached.
                    Log.debug("Ignoring close notification for outgoing server session with address {} and streamID {}: it is not detached, and has no connection, as it is being resumed or was ended.", session.getAddress(), session.getStreamID());
                    return CompletableFuture.completedFuture(null);
                }
                if (!currentConnection.isClosed()) {
                    Log.debug("Ignoring stale close notification for outgoing server session with address {} and streamID {}: it already has a different, live connection.", session.getAddress(), session.getStreamID());
                    return CompletableFuture.completedFuture(null);
                }
                // OF-2425: A session that can be resumed keeps its routes until terminateDetached() ends it (ADR-013).
                if (localSession.getStreamManager().getResume()) {
                    if (StreamManager.isServerResumptionEnabled()) {
                        // OF-2425: Detached only while it still uses the connection that closed, as it can have been resumed since the checks above.
                        if (!localSession.setDetachedIfConnectionIs(currentConnection)) {
                            Log.debug("Ignoring close notification for outgoing server session with address {} and streamID {}: it no longer uses the connection that closed, as its stream was resumed meanwhile.", session.getAddress(), session.getStreamID());
                            return CompletableFuture.completedFuture(null);
                        }
                        Log.debug("Closing outgoing server session with address {} and streamID {} can be resumed; detached, and resuming it on a new connection. Its routes are kept: {}", session.getAddress(), session.getStreamID(), session.getOutgoingDomainPairs());
                        localSession.startResumption();
                        return CompletableFuture.completedFuture(null);
                    }
                    Log.debug("Closing outgoing server session with address {} and streamID {} is not detached, although its stream can be resumed, as the current settings do not allow resumption on server connections (Stream Management enabled: {}, resumption enabled: {}).", session.getAddress(), session.getStreamID(), StreamManager.SERVER_ACTIVE.getValue(), StreamManager.SERVER_RESUME_ENABLED.getValue());
                }
            }

            if (session instanceof LocalOutgoingServerSession localSession) {
                // OF-2425: Per domain pair, the route is removed, then its stanzas are routed again under the mutex, so that newer stanzas follow them.
                final Collection<DomainPair> domainPairs = List.copyOf(session.getOutgoingDomainPairs());
                return CompletableFuture.runAsync(() -> {
                    Log.debug("Closing outgoing server session with address {} and streamID {}. Removing its routes: {}", session.getAddress(), session.getStreamID(), domainPairs);
                    localSession.getStreamManager().onClose(router, serverAddress, domainPairs, server.getRoutingTable()::removeServerRoute);
                });
            }

            CompletableFuture<Void> result = CompletableFuture.runAsync(() -> Log.debug("Closing outgoing server session with address {} and streamID {}.", session.getAddress(), session.getStreamID()));

            // Remove all the domains that were registered for this server session.
            final Collection<CompletableFuture<Void>> tasks = new ArrayList<>();
            for (DomainPair domainPair : session.getOutgoingDomainPairs()) {
                tasks.add(CompletableFuture.runAsync(() -> server.getRoutingTable().removeServerRoute(domainPair)));
            }

            return result.thenCompose(e -> CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0])));
        }

        @Override
        public int getPriority() {
            // Openfire's built-in listeners should use a higher priority than listeners implemented by plugins / third parties.
            return ConnectionCloseListener.PRIO_BUILT_IN;
        }
    }

    private class ConnectionMultiplexerSessionListener implements ConnectionCloseListener
    {
        /**
         * Handle a multiplexer session that just closed.
         *
         * @param handback The session that just closed
         * @return a Future representing pending completion of the event listener invocation.
         */
        @Override
        public CompletableFuture<Void> onConnectionClosing(Object handback)
        {
            final ConnectionMultiplexerSession session = (ConnectionMultiplexerSession)handback;
            final String domain = session.getAddress().getDomain();

            CompletableFuture<Void> result = CompletableFuture.runAsync(() -> Log.debug("Closing multiplexer session with address {} and streamID {}.", session.getAddress(), session.getStreamID()));

            // Remove all the domains that were registered for this server session
            result = result.thenRunAsync(() -> localSessionManager.getConnnectionManagerSessions().remove(session.getAddress().toString()));

            // Remove track of the cluster node hosting the CM connection
            result = result.thenRunAsync(() -> multiplexerSessionsCache.remove(session.getAddress().toString()));

            if (getConnectionMultiplexerSessions(domain).isEmpty()) {
                // Terminate ClientSessions originated from this connection manager
                // that are still active since the connection manager has gone down
                result = result.thenRunAsync(() -> ConnectionMultiplexerManager.getInstance().multiplexerUnavailable(domain));
            }

            return result;
        }

        @Override
        public int getPriority() {
            // Openfire's built-in listeners should use a higher priority than listeners implemented by plugins / third parties.
            return ConnectionCloseListener.PRIO_BUILT_IN;
        }
    }

    @Override
    public void initialize(XMPPServer server) {
        super.initialize(server);
        this.server = server;
        router = server.getPacketRouter();
        routingTable = server.getRoutingTable();
        serverName = server.getServerInfo().getXMPPDomain();
        serverAddress = new JID(serverName);

        if (JiveGlobals.getBooleanProperty("xmpp.audit.active")) {
            streamIDFactory = new AuditStreamIDFactory();
        }
        else {
            streamIDFactory = new BasicStreamIDFactory();
        }

        final int core = BIND_CONFLICT_SERVICE_CORE_POOL_SIZE.getValue();
        int max = BIND_CONFLICT_SERVICE_MAX_POOL_SIZE.getValue();
        if (max < core) {
            Log.warn("xmpp.session.bind.conflict.maximum-pool-size ({}) is below core-pool-size ({}); raising maximum to match core to avoid an invalid thread pool configuration.", max, core);
            max = core;
        }

        bindConflictExecutor = new ThreadPoolExecutor(
            core,
            max,
            BIND_CONFLICT_SERVICE_KEEP_ALIVE_TIME.getValue().toMillis(), TimeUnit.MILLISECONDS,
            new SynchronousQueue<>(),
            new NamedThreadFactory("session-bind-conflict-", Executors.defaultThreadFactory(), true, Thread.NORM_PRIORITY));

        if (JMXManager.isEnabled()) {
            final ThreadPoolExecutorDelegateMBean mBean = new ThreadPoolExecutorDelegate(bindConflictExecutor);
            bindConflictExecutorObjectName = JMXManager.tryRegister(mBean, ThreadPoolExecutorDelegateMBean.BASE_OBJECT_NAME + "session-bind-conflict");
        }

        // Initialize caches.
        componentSessionsCache = CacheFactory.createCache(COMPONENT_SESSION_CACHE_NAME);
        multiplexerSessionsCache = CacheFactory.createCache(CM_CACHE_NAME);
        incomingServerSessionInfoCache = CacheFactory.createCache(ISS_CACHE_NAME);
        domainSessionsCache = CacheFactory.createCache(DOMAIN_SESSIONS_CACHE_NAME);
        sessionInfoCache = CacheFactory.createCache(C2S_INFO_CACHE_NAME);
        addressLocksCache = CacheFactory.createCache(C2S_ADDRESS_LOCKS_CACHE_NAME);

        // Listen to cluster events
        ClusterManager.addListener(this, 15);
    }


    /**
     * Sends a message with a given subject and body to all the active user sessions in the server.
     *
     * @param subject the subject to broadcast.
     * @param body    the body to broadcast.
     */
    public void sendServerMessage(String subject, String body) {
        sendServerMessage(null, subject, body);
    }

    /**
     * Sends a message with a given subject and body to one or more user sessions related to the
     * specified address. If address is null or the address's node is null then the message will be
     * sent to all the user sessions. But if the address includes a node but no resource then
     * the message will be sent to all the user sessions of the requested user (defined by the node).
     * Finally, if the address is a full JID then the message will be sent to the session associated
     * to the full JID. If no session is found then the message is not sent.
     *
     * @param address the address that defines the sessions that will receive the message.
     * @param subject the subject to broadcast.
     * @param body    the body to broadcast.
     */
    public void sendServerMessage(JID address, String subject, String body) {
        Message packet = createServerMessage(subject, body);
        if (address == null || address.getNode() == null) {
            // No address, or no node: broadcast to all active user sessions on the server.
            broadcast(packet);
        }
        else if (address.getResource() == null || address.getResource().isEmpty()) {
            // Node, but no resource: broadcast to all active sessions for the user.
            userBroadcast(address.getNode(), packet);
        }
        else {
            // Full JID: address to the session, if one exists.
            final ClientSession session = routingTable.getClientRoute(address);
            if (session != null){
                packet.setTo(session.getAddress()); // expected to be equal to 'address'.
                session.process(packet);
            }
        }
    }

    private Message createServerMessage(String subject, String body) {
        Message message = new Message();
        message.setFrom(serverAddress);
        message.setType(Message.Type.headline);
        if (subject != null) {
            message.setSubject(subject);
        }
        message.setBody(body);
        return message;
    }

    @Override
    public synchronized void start() throws IllegalStateException {
        super.start();
        localSessionManager.start();

        // Register the XEP-0198 Stream Management handler for SASL2 Bind2 inline feature processing.
        final Bind2StreamManagementHandler localHandler = new Bind2StreamManagementHandler();
        Bind2Request.registerElementHandler(localHandler);
        bind2StreamManagementHandler = localHandler; // Only dereference any previous handler after registration succeeds, otherwise that previous handler can never be removed again.

        startDetachedCleanup();
    }

    /**
     * Schedules the task that ends detached sessions, to run often enough for the shortest of the detach timeouts per
     * session type (see {@link #getDetachedCleanupPeriodForSettings()}), and reschedules it when Stream Management or
     * resumption on server connections is enabled or disabled, or the detach timeout of server sessions changes.
     */
    @VisibleForTesting
    void startDetachedCleanup() {
        // TODO Reschedule the task also when the detach timeout of client sessions changes.
        StreamManager.SERVER_ACTIVE.addListener(serverResumeEnabledListener);
        StreamManager.SERVER_RESUME_ENABLED.addListener(serverResumeEnabledListener);
        SERVER_SESSION_DETACH_TIMEOUT.addListener(serverDetachTimeoutListener);
        synchronized (detachedCleanupLock) {
            scheduleDetachedCleanupTask();
        }
    }

    /**
     * Stops the task that ends detached sessions, and stops rescheduling it when settings change.
     */
    @VisibleForTesting
    void stopDetachedCleanup() {
        StreamManager.SERVER_ACTIVE.removeListener(serverResumeEnabledListener);
        StreamManager.SERVER_RESUME_ENABLED.removeListener(serverResumeEnabledListener);
        SERVER_SESSION_DETACH_TIMEOUT.removeListener(serverDetachTimeoutListener);
        synchronized (detachedCleanupLock) {
            if (detachedCleanupTask != null) {
                TaskEngine.getInstance().cancelScheduledTask(detachedCleanupTask);
                detachedCleanupTask = null;
                detachedCleanupPeriod = null;
            }
        }
    }

    /**
     * Reschedules the task that ends detached sessions when the time between two of its runs no longer suits the
     * settings, unless the task is not scheduled.
     */
    private void rescheduleDetachedCleanupTask() {
        synchronized (detachedCleanupLock) {
            if (detachedCleanupTask == null) {
                Log.trace("Not rescheduling the task that ends detached sessions, as it is not scheduled.");
                return;
            }
            if (getDetachedCleanupPeriodForSettings().equals(detachedCleanupPeriod)) {
                return;
            }
            TaskEngine.getInstance().cancelScheduledTask(detachedCleanupTask);
            scheduleDetachedCleanupTask();
        }
    }

    /**
     * Schedules a new task that ends detached sessions, at the time between two runs that suits the settings. The caller
     * holds {@link #detachedCleanupLock}, and has cancelled any task that was scheduled before.
     */
    private void scheduleDetachedCleanupTask() {
        final Duration period = getDetachedCleanupPeriodForSettings();
        Log.debug("Checking detached sessions every {}, for a detach timeout of {} for client sessions and {} for server sessions (resumption on server connections possible: {}).", period, Duration.ofMillis(getSessionDetachTime()), SERVER_SESSION_DETACH_TIMEOUT.getValue(), StreamManager.isServerResumptionEnabled());
        detachedCleanupTask = new DetachedCleanupTask();
        detachedCleanupPeriod = period;
        TaskEngine.getInstance().scheduleAtFixedRate(detachedCleanupTask, period, period);
    }

    /**
     * Returns the time between two runs of the task that ends detached sessions as it is scheduled.
     *
     * @return the time between two runs, or null when the task is not scheduled.
     */
    @VisibleForTesting
    @Nullable
    Duration getScheduledDetachedCleanupPeriod() {
        synchronized (detachedCleanupLock) {
            return detachedCleanupPeriod;
        }
    }

    @Override
    public synchronized void stop() {
        Log.debug("SessionManager: Stopping server");
        stopDetachedCleanup();

        if (bind2StreamManagementHandler != null) {
            Bind2Request.unregisterElementHandler(bind2StreamManagementHandler);
            bind2StreamManagementHandler = null;
        }

        // Stop threads that are sending packets to remote servers
        OutgoingSessionPromise.getInstance().shutdown();
        if (JiveGlobals.getBooleanProperty("shutdownMessage.enabled")) {
            sendServerMessage(null, LocaleUtils.getLocalizedString("admin.shutdown.now"));
        }
        localSessionManager.stop();
        serverName = null;

        try
        {
            // Purge our own components from the cache for the benefit of other cluster nodes.
            CacheUtil.removeValueFromMultiValuedCache( componentSessionsCache, XMPPServer.getInstance().getNodeID() );
        }
        catch ( Exception e )
        {
            Log.warn( "An exception occurred while trying to remove locally connected external components from the clustered cache. Other cluster nodes might continue to see our external components, even though we this instance is stopping.", e );
        }

        if (bindConflictExecutorObjectName != null) {
            JMXManager.tryUnregister(bindConflictExecutorObjectName);
            bindConflictExecutorObjectName = null;
        }
        if (bindConflictExecutor != null) {
            bindConflictExecutor.shutdown();
        }
    }

    /**
     * Returns true if remote servers are allowed to have more than one connection to this
     * server. Having more than one connection may improve number of packets that can be
     * transfered per second. This setting only used by the server dialback mehod.<p>
     *
     * It is highly recommended that {@link #getServerSessionTimeout()} is enabled so that
     * dead connections to this server can be easily discarded.
     *
     * @return true if remote servers are allowed to have more than one connection to this
     *         server.
     */
    public boolean isMultipleServerConnectionsAllowed() {
        return JiveGlobals.getBooleanProperty("xmpp.server.session.allowmultiple", true);
    }

    /**
     * Sets if remote servers are allowed to have more than one connection to this
     * server. Having more than one connection may improve number of packets that can be
     * transfered per second. This setting only used by the server dialback mehod.<p>
     *
     * It is highly recommended that {@link #getServerSessionTimeout()} is enabled so that
     * dead connections to this server can be easily discarded.
     *
     * @param allowed true if remote servers are allowed to have more than one connection to this
     *        server.
     */
    public void setMultipleServerConnectionsAllowed(boolean allowed) {
        JiveGlobals.setProperty("xmpp.server.session.allowmultiple", Boolean.toString(allowed));
        if (allowed && (ConnectionSettings.Server.IDLE_TIMEOUT_PROPERTY.getValue().isNegative() || ConnectionSettings.Server.IDLE_TIMEOUT_PROPERTY.getValue().isZero()))
        {
            Log.warn("Allowing multiple S2S connections for each domain, without setting a " +
                    "maximum idle timeout for these connections, is unrecommended! Either " +
                    "set xmpp.server.session.allowmultiple to 'false' or change " +
                    "{} to a (large) positive value.", ConnectionSettings.Server.IDLE_TIMEOUT_PROPERTY.getKey());
        }
    }

    /******************************************************
     * Clean up code
     *****************************************************/
    /**
     * Sets the number of milliseconds to elapse between clearing of idle server sessions.
     *
     * @param timeout the number of milliseconds to elapse between clearings.
     */
    public void setServerSessionTimeout(int timeout) {
        if (getServerSessionTimeout() == timeout) {
            return;
        }
        // Set the new property value
        JiveGlobals.setProperty("xmpp.server.session.timeout", Integer.toString(timeout));
    }

    /**
     * Returns the number of milliseconds to elapse between clearing of idle server sessions.
     *
     * @return the number of milliseconds to elapse between clearing of idle server sessions.
     */
    public int getServerSessionTimeout() {
        return JiveGlobals.getIntProperty("xmpp.server.session.timeout", 5 * 60 * 1000);
    }

    public void setServerSessionIdleTime(int idleTime) {
        if (getServerSessionIdleTime() == idleTime) {
            return;
        }
        // Set the new property value
        ConnectionSettings.Server.IDLE_TIMEOUT_PROPERTY.setValue(Duration.ofMillis(idleTime));

        if (idleTime <= 0 && isMultipleServerConnectionsAllowed() )
        {
            Log.warn("Allowing multiple S2S connections for each domain, without setting a " +
                "maximum idle timeout for these connections, is unrecommended! Either " +
                "set xmpp.server.session.allowmultiple to 'false' or change " +
                "{} to a (large) positive value.", ConnectionSettings.Server.IDLE_TIMEOUT_PROPERTY.getKey());
        }
    }

    public int getServerSessionIdleTime() {
        return (int) ConnectionSettings.Server.IDLE_TIMEOUT_PROPERTY.getValue().toMillis();
    }

    public void setSessionDetachTime(int idleTime) {
        if (getSessionDetachTime() == idleTime) {
            return;
        }
        // Set the new property value
        JiveGlobals.setProperty("xmpp.session.detach.timeout", Integer.toString(idleTime));
    }

    public int getSessionDetachTime() {
        return JiveGlobals.getIntProperty("xmpp.session.detach.timeout", 10 * 60 * 1000);
    }

    /**
     * Returns how long the provided session is kept while it is detached, before it is ended. This depends on the type
     * of the session: server sessions use {@link #SERVER_SESSION_DETACH_TIMEOUT}, all other sessions use
     * {@link #getSessionDetachTime()}.
     *
     * For an outgoing server session of which the remote server reported a preferred maximum resumption time (see
     * {@link RequestingStreamManager#getPeerMaximumResumptionTime()}), this is the shorter of that time and the server
     * timeout, as the remote server need not resume the stream after its maximum (ADR-013).
     *
     * @param session the session for which to return the timeout.
     * @return the time that the session is kept while detached. A negative duration, which only the timeout of client
     * sessions can be, means that it is kept until it is resumed.
     */
    @Nonnull
    public Duration getDetachTimeout(@Nonnull final LocalSession session) {
        if (session instanceof LocalOutgoingServerSession outgoingSession && outgoingSession.getStreamManager() != null) {
            final Duration serverTimeout = SERVER_SESSION_DETACH_TIMEOUT.getValue();
            final Duration peerMaximum = outgoingSession.getStreamManager().getPeerMaximumResumptionTime();
            if (peerMaximum != null && peerMaximum.compareTo(serverTimeout) < 0) {
                return peerMaximum;
            }
            return serverTimeout;
        }
        if (session instanceof LocalServerSession) {
            return SERVER_SESSION_DETACH_TIMEOUT.getValue();
        }
        return Duration.ofMillis(getSessionDetachTime());
    }

    /**
     * Returns the time between two runs of the task that ends detached sessions, for the detach timeouts that are
     * configured (see {@link #getDetachedCleanupPeriod(Duration...)}): that of client sessions, and that of server
     * sessions only when streams on server connections can be resumed (see
     * {@link StreamManager#isServerResumptionEnabled()}), as server sessions are not detached otherwise.
     *
     * @return the time between two runs of the task.
     */
    @VisibleForTesting
    Duration getDetachedCleanupPeriodForSettings() {
        final Duration clientTimeout = Duration.ofMillis(getSessionDetachTime());
        if (!StreamManager.isServerResumptionEnabled()) {
            return getDetachedCleanupPeriod(clientTimeout);
        }
        return getDetachedCleanupPeriod(clientTimeout, SERVER_SESSION_DETACH_TIMEOUT.getValue());
    }

    /**
     * Returns the time between two runs of the task that ends detached sessions: a tenth of the shortest of the
     * provided timeouts, ignoring negative ones, but at least one second and at most three minutes. When all provided
     * timeouts are negative, three minutes.
     *
     * @param timeouts the timeouts after which detached sessions are ended, for each type of session.
     * @return the time between two runs of the task.
     */
    @VisibleForTesting
    static Duration getDetachedCleanupPeriod(@Nonnull final Duration... timeouts) {
        final Duration maximum = Duration.ofMinutes(3);
        final Duration minimum = Duration.ofSeconds(1);
        final Duration period = Arrays.stream(timeouts)
            .filter(timeout -> !timeout.isNegative())
            .min(Comparator.naturalOrder())
            .map(timeout -> timeout.dividedBy(10))
            .orElse(maximum);
        if (period.compareTo(minimum) < 0) {
            return minimum;
        }
        return period.compareTo(maximum) > 0 ? maximum : period;
    }

    // Note that, unlike other caches, this cache is populated only when clustering is enabled.
    public Cache<String, ClientSessionInfo> getSessionInfoCache() {
        return sessionInfoCache;
    }

    @Override
    public void joinedCluster()
    {
        // The local node joined a cluster.
        //
        // Upon joining a cluster, clustered caches are reset to their clustered equivalent (by the swap from the local
        // cache implementation to the clustered cache implementation that's done in the implementation of
        // org.jivesoftware.util.cache.CacheFactory.joinedCluster). This means that they now hold data that's
        // available on all other cluster nodes. Data that's available on the local node needs to be added again.
        restoreCacheContent();

        // Register a cache entry event listener that will collect data for entries added by all other cluster nodes,
        // which is intended to be used (only) in the event of a cluster split.
        final ClusteredCacheEntryListener<StreamID, IncomingServerSessionInfo> incomingServerSessionsCacheEntryListener = new ReverseLookupUpdatingCacheEntryListener<>(incomingServerSessionInfoByClusterNode, true);

        // Simulate 'entryAdded' for all data that already exists elsewhere in the cluster.
        incomingServerSessionInfoCache.entrySet().stream()
            // this filter isn't needed if we do this before restoreCacheContent.
            .filter(entry -> !entry.getValue().getNodeID().equals(XMPPServer.getInstance().getNodeID()))
            .forEach(entry -> incomingServerSessionsCacheEntryListener.entryAdded(entry.getKey(), entry.getValue(), entry.getValue().getNodeID()));

        // Register a cache entry event listener that will collect data for entries added by all other cluster nodes,
        // which is intended to be used (only) in the event of a cluster split.
        final ClusteredCacheEntryListener<String, ClientSessionInfo> sessionInfoKeysClusterNodeCacheEntryListener = new ReverseLookupUpdatingCacheEntryListener<>(sessionInfoKeysByClusterNode, true);

        // Simulate 'entryAdded' for all data that already exists elsewhere in the cluster.
        sessionInfoCache.entrySet().stream()
            // this filter isn't needed if we do this before restoreCacheContent.
            .filter(entry -> !entry.getValue().getNodeID().equals(XMPPServer.getInstance().getNodeID()))
            .forEach(entry -> sessionInfoKeysClusterNodeCacheEntryListener.entryAdded(entry.getKey(), entry.getValue(), entry.getValue().getNodeID()));

        // Add the entry listeners to the corresponding caches. Note that, when #joinedCluster() fired, the cache will
        // _always_ have been replaced, meaning that it won't have old event listeners. When #leaveCluster() fires, the
        // cache will be destroyed. This takes away the need to explicitly deregister the listener in that case.
        final boolean includeValues = false; // we're only interested in keys from these caches. Reduce overhead by suppressing value transmission.
        incomingServerSessionInfoCache.addClusteredCacheEntryListener(incomingServerSessionsCacheEntryListener, includeValues, false);
        sessionInfoCache.addClusteredCacheEntryListener(sessionInfoKeysClusterNodeCacheEntryListener, includeValues, false);
    }

    @Override
    public void joinedCluster(byte[] nodeID) {
        // Another node joined a cluster that we're already part of. It is expected that
        // the implementation of #joinedCluster() as executed on the cluster node that just
        // joined will synchronize all relevant data. This method need not do anything.
    }

    @Override
    public void leftCluster() {
        // The local cluster node left the cluster.
        if (XMPPServer.getInstance().isShuttingDown()) {
            // Do not put effort in restoring the correct state if we're shutting down anyway.
            return;
        }

        // Upon leaving a cluster, clustered caches are reset to their local equivalent (by the swap from the clustered
        // cache implementation to the default cache implementation that's done in the implementation of
        // org.jivesoftware.util.cache.CacheFactory.leftCluster). This means that they now hold no data (as a new cache
        // has been created). Data that's available on the local node needs to be added again.
        restoreCacheContent();

        incomingServerSessionInfoByClusterNode.clear();

        // It does not appear to be needed to invoke any kind of event listeners for the data that was lost by leaving
        // the cluster (eg: sessions connected to other cluster nodes, now unavailable to the local cluster node):
        // There are six caches in play here, but only the content of one of them goes accompanied by firing off event
        // listeners (sessionInfoCache). However, when already running in a clustered environment, those events are
        // never broadcasted over the cluster, so there shouldn't be a need to do so for all sessions that were
        // gained/lost when joining or leaving a cluster either.
    }

    @Override
    public void leftCluster(byte[] nodeID)
    {
        // Another node left the cluster.
        final NodeID nodeIDOfLostNode = NodeID.getInstance(nodeID);
        Log.debug("Cluster node {} just left the cluster.", nodeIDOfLostNode);

        // When the local node drops out of the cluster (for example, due to a network failure), then from the perspective
        // of that node, all other nodes leave the cluster. This method is invoked for each of them. In certain
        // circumstances, this can mean that the local node no longer has access to all data (or its backups) that is
        // maintained in the clustered caches. From the perspective of the remaining node, this data is lost. (OF-2297/OF-2300).
        // To prevent this being an issue, most caches have supporting local data structures that maintain a copy of the most
        // critical bits of the data stored in the clustered cache, which is to be used to detect and/or correct such a
        // loss in data. This is done in the next few lines of this method.
        detectAndFixBrokenCaches();

        // When a peer server leaves the cluster, any remote sessions that were associated with the defunct node must be
        // dropped from the session caches (and supporting data structures) that are shared by the remaining cluster member(s).

        // Note: All remaining cluster nodes will be in a race to clean up the same data. We can not depend on cluster
        // seniority to appoint a 'single' cleanup node, because for a small moment we may not have a senior cluster member.

        // Remove incoming server sessions hosted in node that left the cluster
        final Set<StreamID> removedServerSessions = incomingServerSessionInfoByClusterNode.remove(nodeIDOfLostNode);
        if (removedServerSessions != null) {
            removedServerSessions
                .forEach(streamID -> {
                    try {
                        // Remove all the domains that were registered for this server session.
                        unregisterIncomingServerSession(streamID);
                    } catch (Exception e) {
                        Log.error("Node {} left the cluster. Incoming server sessions on that node are no longer available. To reflect this, we're deleting these sessions. While doing this for '{}', this caused an exception to occur.", nodeIDOfLostNode, streamID, e);
                    }
                });
        }

        // For componentSessionsCache and multiplexerSessionsCache there is no clean up to be done, except for removing
        // the value from the cache. Therefore it is unnecessary to create a reverse lookup tracking state per (remote)
        // node.
        CacheUtil.removeValueFromMultiValuedCache(componentSessionsCache, NodeID.getInstance(nodeID));
        CacheUtil.removeValueFromCache(multiplexerSessionsCache, NodeID.getInstance(nodeID));

        // Remove client sessions hosted in node that left the cluster
        final Set<String> removedSessionInfo = sessionInfoKeysByClusterNode.remove(nodeIDOfLostNode);
        if (removedSessionInfo != null) {
            removedSessionInfo.forEach(fullJID -> {
                final JID offlineJID = new JID(fullJID);
                boolean sessionIsAnonymous = false;
                final ClientSessionInfo clientSessionInfoAboutToBeRemoved = sessionInfoCache.remove(fullJID);
                if (clientSessionInfoAboutToBeRemoved != null) {
                    sessionIsAnonymous = clientSessionInfoAboutToBeRemoved.isAnonymous();
                } else {
                    // Apparently there is an inconsistency between sessionInfoKeysByClusterNode and sessionInfoCache.
                    // That's troublesome, so log a warning. For the session removal we can't do more than just assume
                    // the session was not anonymous (which has the highest probability for most use cases).
                    Log.warn("Session information for {} is not available from sessionInfoCache, while it was still expected to be there", fullJID);
                }
                removeSession(null, offlineJID, sessionIsAnonymous, true);
            });
        }

        // In some cache implementations, the entry-set is unmodifiable. To guard against potential
        // future changes of this implementation (that would make the implementation incompatible with
        // these cache implementations), the entry-set that's operated on in this implementation is
        // explicitly wrapped in an unmodifiable collection. That forces this implementation to be
        // compatible with the 'lowest common denominator'.
        final Set<Map.Entry<String, ClientSessionInfo>> entries = Collections.unmodifiableSet(sessionInfoCache.entrySet() );
        for ( final Map.Entry<String, ClientSessionInfo> entry : entries )
        {
            if (entry.getValue().getNodeID().equals( NodeID.getInstance(nodeID) )) {
                sessionInfoCache.remove(entry.getKey());
            }
        }
    }

    @Override
    public void markedAsSeniorClusterMember() {
        // Do nothing
    }

    /**
     * When the local node drops out of the cluster (for example, due to a network failure), then from the perspective
     * of that node, all other nodes leave the cluster. Under certain circumstances, this can mean that the local node
     * no longer has access to all data (or its backups) that is maintained in the clustered caches. From the
     * perspective of the remaining node, this data is lost. (OF-2297/OF-2300). To prevent this being an issue, most
     * caches have supporting local data structures that maintain a copy of the most critical bits of the data stored in
     * the clustered cache. This local copy can be used to detect and/or correct such a loss in data. This is performed
     * by this method.
     *
     * Note that this method is expected to be called as part of {@link #leftCluster(byte[])} only. It will therefor
     * mostly restore data that is considered local to the server node, and won't bother with data that's considered
     * to be pertinent to other cluster nodes only (as that data will be removed directly after invocation of this
     * method anyway).
     */
    private void detectAndFixBrokenCaches()
    {
        // Ensure that 'sessionInfoCache' has content that reflects the locally available (client) sessions (we do not need to
        // restore the info for sessions on other nodes, as those will be dropped right after invoking this method anyway).
        Log.info("Looking for local ClientSessionInfo instances that have 'dropped out' of the cache (likely as a result of a network failure).");
        final Map<String, ClientSession> localClientSessionInfos = XMPPServer.getInstance().getRoutingTable().getClientsRoutes(true).stream().collect(Collectors.toMap(s->s.getAddress().toString(), Function.identity()));
        final Set<String> cachedClientSessionInfos = sessionInfoCache.keySet();
        final Set<String> clientSessionInfosNotInCache = new HashSet<>(localClientSessionInfos.keySet()); // defensive copy - we should not modify localClientSessionInfos!
        clientSessionInfosNotInCache.removeAll(cachedClientSessionInfos);
        if (clientSessionInfosNotInCache.isEmpty()) {
            Log.info("Found no local ClientSessionInfo instances that are missing from the cache.");
        } else {
            Log.warn("Found {} ClientSessionInfo instances that we know locally, but are not (no longer) in the cache. This can occur when a cluster node fails, but should not occur otherwise.", clientSessionInfosNotInCache.size());
            for (final String missing : clientSessionInfosNotInCache) {
                Log.info("Restoring ClientSessionInfo instances for: {}", missing);
                sessionInfoCache.put(missing, new ClientSessionInfo((LocalClientSession) localClientSessionInfos.get(missing)));
            }
        }

        // Ensure that 'componentSessionsCache' has content that reflects the locally available components sessions (we
        // do not need to restore the info for sessions on other nodes, as those will be dropped right after invoking this method anyway).
        Log.info("Looking for local component sessions that have 'dropped out' of the cache (likely as a result of a network failure).");
        final Map<String, LocalComponentSession> localComponentSessions = localSessionManager.getComponentsSessions().stream().collect(Collectors.toMap(s->s.getAddress().toString(), Function.identity()));
        final Set<String> cachedComponentSessions = componentSessionsCache.keySet();
        final Set<String> componentSessionsNotInCache = new HashSet<>(localComponentSessions.keySet()); // defensive copy - we should not modify localComponentSessions!
        componentSessionsNotInCache.removeAll(cachedComponentSessions);
        if (componentSessionsNotInCache.isEmpty()) {
            Log.info("Found no local component sessions that are missing from the cache.");
        } else {
            Log.warn("Found {} component sessions that we know locally, but are not (no longer) in the cache. This can occur when a cluster node fails, but should not occur otherwise.", componentSessionsNotInCache.size());
            for (final String missing : componentSessionsNotInCache) {
                Log.info("Restoring component sessions for: {}", missing);
                CacheUtil.addValueToMultiValuedCache(componentSessionsCache, missing, server.getNodeID(), HashSet::new);
            }
        }

        // Ensure that 'multiplexerSessionsCache' has content that reflects the locally available connection managers sessions (we
        // do not need to restore the info for sessions on other nodes, as those will be dropped right after invoking this method anyway).
        // TODO: if we every want to revive the ConnectionManager interface, we should fix this. I'm not putting in effort now to save some time.
        Log.info("Skip looking for local connection manager sessions that have 'dropped out' of the cache (likely as a result of a network failure), as these deprecated mechanisms aren't supported anymore.");

        // Ensure that 'incomingServerSessionsCache' has content that reflects the locally available incoming server sessions
        // (we do not need to restore the info for sessions on other nodes, as those will be dropped right after invoking this method anyway).
        Log.info("Looking for local incoming server sessions that have 'dropped out' of the cache (likely as a result of a network failure).");
        final Map<StreamID, LocalIncomingServerSession> localIncomingServerSessions = localSessionManager.getIncomingServerSessions().stream().collect(Collectors.toMap(LocalSession::getStreamID, Function.identity()));
        final Set<StreamID> cachedIncomingServerSessions = incomingServerSessionInfoCache.keySet();
        final Set<StreamID> incomingServerSessionsNotInCache = new HashSet<>(localIncomingServerSessions.keySet()); // defensive copy - we should not modify localClientSessionInfos!
        incomingServerSessionsNotInCache.removeAll(cachedIncomingServerSessions);
        if (incomingServerSessionsNotInCache.isEmpty()) {
            Log.info("Found no local incoming server sessions that are missing from the cache.");
        } else {
            Log.warn("Found {} incoming server sessions that we know locally, but are not (no longer) in the cache. This can occur when a cluster node fails, but should not occur otherwise.", incomingServerSessionsNotInCache.size());
            for (final StreamID missing : incomingServerSessionsNotInCache) {
                Log.info("Restoring incoming server session for: {}", missing);
                incomingServerSessionInfoCache.put(missing, new IncomingServerSessionInfo(localIncomingServerSessions.get(missing)));
            }
        }

        // Ensure that 'domainSessionsCache' has content that reflects the locally available incoming server sessions
        // (we do not need to restore the info for sessions on other nodes, as those will be dropped right after invoking this method anyway).
        Log.info("Looking for local domain sessions that have 'dropped out' of the cache (likely as a result of a network failure).");
        final Set<LocalIncomingServerSession> domainSessionsNotInCache = localSessionManager.getIncomingServerSessions().stream()
            .filter(needle -> domainSessionsCache.entrySet().stream().noneMatch(
                entry -> entry.getKey().equals(needle.getAddress().getDomain()) && entry.getValue().contains(needle.getStreamID())))
            .collect(Collectors.toSet());
        if (domainSessionsNotInCache.isEmpty()) {
            Log.info("Found no local domain sessions that are missing from the cache.");
        } else {
            Log.warn("Found {} domain sessions that we know locally, but are not (no longer) in the cache. This can occur when a cluster node fails, but should not occur otherwise.", domainSessionsNotInCache.size());
            for (final LocalIncomingServerSession missing : domainSessionsNotInCache) {
                Log.info("Restoring domain session for: {}", missing);
                CacheUtil.addValueToMultiValuedCache(domainSessionsCache, missing.getAddress().getDomain(), missing.getStreamID(), ArrayList::new);
            }
        }
    }

    /**
     * When the local node is joining or leaving a cluster, {@link org.jivesoftware.util.cache.CacheFactory} will swap
     * the implementation used to instantiate caches. This causes the cache content to be 'reset': it will no longer
     * contain the data that's provided by the local node. This method restores data that's provided by the local node
     * in the cache. It is expected to be invoked right after joining ({@link #joinedCluster()} or leaving
     * ({@link #leftCluster()} a cluster.
     */
    private void restoreCacheContent()
    {
        if (ClusterManager.isClusteringStarted()) {
            Log.trace( "Restoring cache content for cache '{}' by adding all client sessions that are connected to the local cluster node.", sessionInfoCache.getName() );
            routingTable.getClientsRoutes(true).forEach( session -> sessionInfoCache.put(session.getAddress().toString(), new ClientSessionInfo( (LocalClientSession) session ) ) );
        }

        Log.trace( "Restoring cache content for cache '{}' by adding all component sessions that are connected to the local cluster node.", componentSessionsCache.getName() );
        localSessionManager.getComponentsSessions().forEach( session -> CacheUtil.addValueToMultiValuedCache( componentSessionsCache, session.getAddress().toString(), server.getNodeID(), HashSet::new ) );

        Log.trace( "Restoring cache content for cache '{}' by adding all connection manager sessions that are connected to the local cluster node.", multiplexerSessionsCache.getName() );
        localSessionManager.getConnnectionManagerSessions().forEach( (address, session) -> multiplexerSessionsCache.put( address, server.getNodeID() ) );

        Log.trace( "Restoring cache content for cache '{}' and '{}' by adding all incoming server sessions that are connected to the local cluster node.", incomingServerSessionInfoCache.getName(), domainSessionsCache.getName());
        localSessionManager.getIncomingServerSessions().forEach( session -> registerIncomingServerSession( session.getAddress().getDomain(), session ) );
    }

    /**
     * Task that closes detached sessions.
     */
    private class DetachedCleanupTask extends TimerTask {
        /**
         * Close detached sessions that have been detached for longer than the detach timeout of their type (see
         * {@link #getDetachTimeout(LocalSession)}), measured from the moment at which they were most recently detached,
         * or from their last activity when that is later. For an outgoing server session, it is measured from
         * {@link LocalOutgoingServerSession#getDetachedSince()}, which is an earlier detach when the session was detached
         * again before its resumed stream was acknowledged.
         */
        @Override
        public void run() {
            final Instant now = Instant.now();
            for (LocalSession session : detachedSessions) {
                try {
                    final Duration allowableInactivity = getDetachTimeout(session);
                    if (allowableInactivity.isNegative()) {
                        Log.trace("Detached session '{}' ({}) is kept, as the detach timeout for its type of session ({}) is disabled.", session.getAddress(), session.getStreamID(), allowableInactivity);
                        continue;
                    }
                    final Set<TerminationDelegate> delegates = session.getStreamManager().getTerminationDelegates();
                    if (!delegates.isEmpty()) {
                        if (delegates.stream().allMatch(terminationDelegate -> terminationDelegate.shouldTerminate(allowableInactivity))) {
                            Log.debug("Detached session '{}' ({}) uses termination delegation, that does wants to have this session cleaned up. Terminating session now.", session.getAddress(), session.getStreamID());
                            terminateDetached(session);
                        } else {
                            Log.trace("Detached session '{}' ({}) uses termination delegation, that does not want to have this session cleaned up yet.", session.getAddress(), session.getStreamID());
                        }
                    } else {
                        // OF-2425: A series of detaches of an outgoing server session whose resumed streams were never acknowledged shares one deadline, which activity does not move.
                        final Instant sharedDetachedSince = session instanceof LocalOutgoingServerSession outgoingSession ? outgoingSession.getDetachedSince() : null;
                        final Instant lastDetached = session.getLastDetachedDate();
                        final Instant lastActive = session.getLastActiveDate().toInstant();
                        final Instant detachedSince;
                        if (sharedDetachedSince != null) {
                            detachedSince = sharedDetachedSince;
                        } else if (lastDetached != null && !lastActive.isAfter(lastDetached)) {
                            detachedSince = lastDetached;
                        } else {
                            // OF-3459: No detach moment, or one before the last activity: registered without LocalSession#setDetached(), or a stanza was still in flight when it detached.
                            detachedSince = lastActive;
                            Log.debug("Detached session '{}' ({}) has no recorded moment of detaching ({}) that is later than its last activity ({}). It is measured from its last activity.", session.getAddress(), session.getStreamID(), lastDetached, lastActive);
                        }
                        final Duration detachedFor = Duration.between(detachedSince, now);
                        if (detachedFor.compareTo(allowableInactivity) > 0) {
                            Log.debug("Detached session '{}' ({}) has been detached since {} ({}), which is longer than the configured maximum of {}. It will be cleaned up.", session.getAddress(), session.getStreamID(), detachedSince, detachedFor, allowableInactivity);
                            terminateDetached(session);
                        } else {
                            Log.trace("Detached session '{}' ({}) has been detached since {} ({}), which is not longer than the configured maximum of {}. It will not (yet) be cleaned up.", session.getAddress(), session.getStreamID(), detachedSince, detachedFor, allowableInactivity);
                        }
                    }
                }
                catch (Throwable e) {
                    Log.error("An exception occurred while trying processing detached session '{}' ({}).", session.getAddress(), session.getStreamID(), e);
                }
            }
        }
    }

    /**
     * Verifies that {@link #incomingServerSessionInfoCache}, {@link #localSessionManager#getIncomingServerSessions()}
     * and {@link #incomingServerSessionInfoByClusterNode} are in a consistent state.
     *
     * Note that this operation can be costly in terms of resource usage. Use with caution in large / busy systems.
     *
     * The returned multi-map can contain up to four keys: info, fail, pass, data. All entry values are a human readable
     * description of a checked characteristic. When the state is consistent, no 'fail' entries will be returned.
     *
     * @return A consistency state report.
     * @see #incomingServerSessionInfoCache which is the cache that is used tho share data with other cluster nodes.
     * @see LocalSessionManager#getIncomingServerSessions() which holds content added to the caches by the local cluster node.
     * @see #incomingServerSessionInfoByClusterNode which holds content added to the caches by cluster nodes other than the local node.
     */
    public Multimap<String, String> clusteringStateConsistencyReportForIncomingServerSessionInfos() {
        // Pass through defensive copies, that both prevent the diagnostics from affecting cache usage, as well as
        // give a better chance of representing a stable / snapshot-like representation of the state while diagnostics
        // are being performed.

        return ConsistencyChecks.generateReportForSessionManagerIncomingServerSessions(incomingServerSessionInfoCache, localSessionManager.getIncomingServerSessions(), incomingServerSessionInfoByClusterNode);
    }

    /**
     * Verifies that {@link #sessionInfoCache}, {@link #routingTable#getClientsRoutes(boolean)}
     * and {@link #sessionInfoKeysByClusterNode} are in a consistent state.
     *
     * Note that this operation can be costly in terms of resource usage. Use with caution in large / busy systems.
     *
     * The returned multi-map can contain up to four keys: info, fail, pass, data. All entry values are a human readable
     * description of a checked characteristic. When the state is consistent, no 'fail' entries will be returned.
     *
     * @return A consistency state report.
     * @see #sessionInfoCache which is the cache that is used tho share data with other cluster nodes.
     * @see RoutingTable#getClientsRoutes(boolean) which holds content added to the caches by the local cluster node.
     * @see #sessionInfoKeysByClusterNode which holds content added to the caches by cluster nodes other than the local node.
     */
    public Multimap<String, String> clusteringStateConsistencyReportForSessionInfos() {
        // Pass through defensive copies, that both prevent the diagnostics from affecting cache usage, as well as
        // give a better chance of representing a stable / snapshot-like representation of the state while diagnostics
        // are being performed.

        return ConsistencyChecks.generateReportForSessionManagerSessionInfos(sessionInfoCache, routingTable.getClientsRoutes(true), sessionInfoKeysByClusterNode);
    }

}
