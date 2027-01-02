/*
 * Copyright (C) 2026 Ignite Realtime Foundation. All rights reserved.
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
package org.jivesoftware.openfire.streammanagement;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.MapMaker;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.dom4j.QName;
import org.jivesoftware.openfire.Connection;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.auth.UnauthorizedException;
import org.jivesoftware.openfire.server.OutgoingSessionPromise;
import org.jivesoftware.openfire.session.DomainPair;
import org.jivesoftware.openfire.session.LocalOutgoingServerSession;
import org.jivesoftware.openfire.session.LocalSession;
import org.jivesoftware.util.SystemProperty;
import org.jivesoftware.util.TaskEngine;
import org.jivesoftware.util.XMPPDateTimeFormat;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * XEP-0198 Stream Management at the end of a stream that asks for it, and that the peer answers, such as a connection
 * that Openfire opened to another server.
 *
 * Only Openfire asks on such a stream. Every Stream Management element of the peer that this end does not process,
 * including a request to enable Stream Management or to resume a stream, is answered with {@code <failed/>}, without
 * changing the state of Stream Management.
 *
 * Once the peer enabled Stream Management, the stanzas that Openfire sends are tracked until the peer acknowledges
 * them, and acknowledgements are requested, as at the end that answers. Stanzas that are sent while a request to enable
 * Stream Management awaits an answer are counted, as the peer counts them from the request on (XEP-0198 § 4), but are
 * not tracked.
 *
 * When the session closes without being resumed, the stanzas that the peer did not acknowledge are routed again, or
 * returned to their sender as an error, depending on their type (see {@link #onClose(PacketRouter, JID)}). A stanza is
 * sent again at most once: a stanza that was sent again and is unacknowledged when that session closes too, is returned
 * to its sender as an error.
 *
 * When streams on server connections can be resumed ({@link StreamManager#isServerResumptionEnabled()}), Openfire asks
 * the peer for a stream that can be resumed. When the connection of such a stream breaks while that is still so, its
 * session is kept, and stanzas that are delivered to the session are queued, in order, behind the unacknowledged ones,
 * until the stream is resumed or the session ends. Queued stanzas are not sent, and are therefore not counted or tracked. When the session ends
 * without being resumed, they are routed again, after the unacknowledged stanzas are handled. When more stanzas are
 * queued than {@link #MAX_QUEUED_WHILE_BROKEN} allows, the session is ended.
 *
 * Such a session is resumed on a new connection, of which the session asks the peer to resume the stream (see
 * {@link OutboundResumeRequest#send(LocalOutgoingServerSession, Collection)}). When the peer agrees, the connection is attached to
 * the session that is resumed, which then sends the stanzas that the peer did not receive, followed by the queued
 * stanzas (see {@link #onResume(JID, long)}).
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class RequestingStreamManager extends StreamManager
{
    /**
     * The maximum number of stanzas that the peer has not acknowledged, on a connection that Openfire opened to another
     * server. When more are unacknowledged, the session is closed, and its unacknowledged stanzas are returned to their
     * senders as errors, or dropped where no error may be returned, rather than sent again. This is separate from the
     * maximum for clients
     * ({@code stream.management.max-unacked}), as another server decides when it acknowledges stanzas.
     */
    public static final SystemProperty<Integer> MAX_UNACKNOWLEDGED = SystemProperty.Builder.ofType( Integer.class )
        .setKey( "stream.management.server.max-unacked" )
        .setDefaultValue( 10000 )
        .setMinValue( 1 )
        .setDynamic( true )
        .build();

    /**
     * The maximum number of stanzas that are queued on a session of which the connection broke while its stream can be
     * resumed. When more are queued, the session is ended, after which the queued stanzas are routed again.
     */
    public static final SystemProperty<Integer> MAX_QUEUED_WHILE_BROKEN = SystemProperty.Builder.ofType( Integer.class )
        .setKey( "stream.management.server.resume.max-queued" )
        .setDefaultValue( 10000 )
        .setMinValue( 0 )
        .setDynamic( true )
        .build();

    /**
     * Is told of each stanza that the peer did not acknowledge and that Stream Management gives up on without
     * returning an error to its sender (see {@link #onClose(PacketRouter, JID)}): a presence, an IQ result, a stanza of
     * type 'error'. The sender of such a stanza is not told by a stanza that it did not arrive. A part of the server
     * that sends stanzas on which its state depends, such as a group chat service that tells another service of its
     * occupants, can learn it this way.
     *
     * A listener is invoked on the thread that closes or resumes the session, after the errors for other stanzas were
     * routed, without a lock of Stream Management or of routing being held. It is to return quickly.
     */
    @FunctionalInterface
    public interface DroppedStanzaListener
    {
        /**
         * Invoked when an unacknowledged stanza is given up on without an error being returned to its sender.
         *
         * @param stanza the stanza, as it was sent.
         */
        void stanzaDropped( @Nonnull Packet stanza );
    }

    /**
     * The listeners that are told of dropped stanzas.
     */
    private static final List<DroppedStanzaListener> DROPPED_STANZA_LISTENERS = new CopyOnWriteArrayList<>();

    /**
     * Registers a listener that is told of each unacknowledged stanza that is given up on without an error being
     * returned to its sender, on any connection that Openfire opened to another server.
     *
     * @param listener the listener.
     */
    public static void addDroppedStanzaListener( @Nonnull final DroppedStanzaListener listener )
    {
        DROPPED_STANZA_LISTENERS.add( listener );
    }

    /**
     * Removes a listener that was registered with {@link #addDroppedStanzaListener(DroppedStanzaListener)}.
     *
     * @param listener the listener.
     */
    public static void removeDroppedStanzaListener( @Nonnull final DroppedStanzaListener listener )
    {
        DROPPED_STANZA_LISTENERS.remove( listener );
    }

    /**
     * The progress of a request to enable Stream Management that Openfire sent to the peer.
     */
    public enum EnableRequestStatus {
        /**
         * Openfire has not asked the peer to enable Stream Management.
         */
        NOT_SENT,

        /**
         * Openfire asked the peer to enable Stream Management, and has not received an answer yet.
         */
        PENDING,

        /**
         * The peer enabled Stream Management at the request of Openfire.
         */
        ENABLED,

        /**
         * The peer refused to enable Stream Management at the request of Openfire.
         */
        REFUSED,

        /**
         * Openfire decided not to ask the peer to enable Stream Management on this stream, for example because the peer
         * did not offer it (see {@link #skipEnable()}). No request is sent after this.
         */
        SKIPPED
    }

    /**
     * The progress of a request to enable Stream Management that Openfire sent to the peer. Changed under the lock of
     * this instance.
     */
    private volatile EnableRequestStatus enableRequestStatus = EnableRequestStatus.NOT_SENT;

    /**
     * The request to resume the stream of another session on the connection of this stream manager, which is used only
     * when that connection is used for that. Its state is guarded by the lock of this instance.
     */
    private final OutboundResumeRequest resumeRequest = new OutboundResumeRequest( this );

    /**
     * The namespace of the request to enable Stream Management that Openfire sent to the peer, if any. Guarded by the
     * lock of this instance.
     */
    private String requestedNamespace;

    /**
     * Completes when negotiation of Stream Management has finished, with the outcome: {@link EnableRequestStatus#ENABLED}
     * or {@link EnableRequestStatus#REFUSED} when the peer answered a request, or {@link EnableRequestStatus#SKIPPED}
     * when Openfire decided not to ask.
     */
    private final CompletableFuture<EnableRequestStatus> negotiationOutcome = new CompletableFuture<>();

    /**
     * The number of stanzas that Openfire sent while a request to enable Stream Management awaited an answer. Guarded by
     * the lock of this instance.
     */
    private long sentWhilePending = 0;

    /**
     * Whether the request to enable Stream Management that Openfire sent to the peer asked for a stream that can be
     * resumed. Guarded by the lock of this instance.
     */
    private boolean resumeRequested = false;

    /**
     * The preferred maximum resumption time that the peer reported in the 'max' attribute of {@code <enabled/>}, or
     * null when it reported none, or the stream cannot be resumed.
     */
    @Nullable
    private volatile Duration peerMaximumResumptionTime;

    /**
     * The location at which the peer prefers to be reconnected to for resuming the stream, as it reported in the
     * 'location' attribute of {@code <enabled/>}, or null when it reported none, or the stream cannot be resumed.
     */
    @Nullable
    private volatile String peerLocation;

    /**
     * The address of the peer to which the connection was made on which it enabled Stream Management with a stream that
     * can be resumed, or null when that is not known, or the stream cannot be resumed. A location that the peer names is
     * connected to at a private address only when this address is private too (see
     * {@link org.jivesoftware.openfire.net.SocketUtil#locationAddressFilter(InetAddress)}).
     */
    @Nullable
    private volatile InetAddress peerAddress;

    /**
     * Copies of the stanzas that were delivered to the session while its connection was broken, in the order in which
     * they were delivered. They are not sent, and are therefore not counted or tracked. Guarded by the lock of this
     * instance.
     */
    private final Deque<Packet> queuedStanzas = new ArrayDeque<>();

    /**
     * Whether stanzas that are delivered to the session are queued rather than sent. Once set, this stays set until the
     * session ends, or until the queued stanzas are sent on a resumed stream (see {@link #onResume(JID, long)}). Guarded
     * by the lock of this instance.
     */
    private boolean queueing = false;

    /**
     * Whether more stanzas were queued than {@link #MAX_QUEUED_WHILE_BROKEN} allows. Guarded by the lock of this
     * instance.
     */
    private boolean queueLimitExceeded = false;

    /**
     * Whether the stanzas of the session are being handled, or were handled, as the session closed without being resumed
     * (see {@link #onClose(PacketRouter, JID, Collection, Consumer)}). Guarded by the lock of this instance.
     */
    private boolean closing = false;

    /**
     * Whether the stream was abandoned (see {@link #abandon()}), after which none of the stanzas that the peer did not
     * acknowledge is routed again when the session closes. Guarded by the lock of this instance.
     */
    private boolean abandoned = false;

    /**
     * Whether the stream was resumed, and the peer has not sent a valid acknowledgement on it since it was most recently
     * resumed (see {@link #isAcknowledgedSinceResumption()}).
     */
    private volatile boolean resumedWithoutAcknowledgement = false;

    /**
     * Stanzas that are routed again after the session on which they were unacknowledged closed, so that the session that
     * sends them next can track them as sent again. Stanzas are compared by identity, and are held weakly, so that a
     * stanza that is not sent, or not tracked, does not stay in this set.
     */
    private static final Set<Packet> ROUTED_AGAIN = Collections.newSetFromMap( new MapMaker().weakKeys().makeMap() );

    RequestingStreamManager(@Nonnull final LocalSession session)
    {
        super(session);
    }

    @Override
    boolean processNegotiation( @Nonnull final Element element )
    {
        switch ( element.getName() ) {
            case "enabled":
                processEnableResponse( element );
                break;
            case "failed":
                // OF-2425: On a connection on which Openfire asked to resume a stream, <failed/> answers that request.
                if ( resumeRequest.getStatus() != OutboundResumeRequest.Status.NOT_SENT ) {
                    resumeRequest.processResponse( element );
                } else {
                    processEnableResponse( element );
                }
                break;
            case "resumed":
                resumeRequest.processResponse( element );
                break;
            default:
                // OF-2425: The fallback of the base class disables Stream Management, after which the stanzas that it tracks are not handled when the session closes.
                Log.debug( "Refusing '{}' from the peer of session {}, as Openfire asks for Stream Management on this stream.", element.getName(), session );
                refuse( element );
        }
        return true;
    }

    /**
     * Asks the peer to enable Stream Management. A stream that can be resumed is requested when streams on server
     * connections can be resumed (see {@link StreamManager#isServerResumptionEnabled()}). The answer of the peer is processed by
     * {@link #process(Element)}, and its outcome is available from {@link #getEnableRequestStatus()}.
     *
     * Stream management is requested at most once per stream: an invocation after an earlier request, after
     * {@link #skipEnable()}, or while Stream Management is enabled, has no effect.
     *
     * The request is sent under the lock of this instance, under which a stanza that is sent meanwhile is counted (see
     * {@link #sentStanza(Packet)}), so that Openfire counts exactly the stanzas that follow the request, as the peer
     * does (XEP-0198 § 4).
     *
     * @param namespace The namespace of the version of Stream Management that the peer offers.
     */
    public void requestEnable(@Nonnull final String namespace)
    {
        final boolean resume = StreamManager.isServerResumptionEnabled();
        synchronized ( this ) {
            if ( enableRequestStatus != EnableRequestStatus.NOT_SENT || isEnabled() ) {
                Log.debug( "Not asking the peer of session {} to enable Stream Management, as that was asked or skipped before (status: {}) or it is enabled (enabled: {}).", session, enableRequestStatus, isEnabled() );
                return;
            }
            requestedNamespace = namespace;
            resumeRequested = resume;
            enableRequestStatus = EnableRequestStatus.PENDING;
            Log.debug( "Asking the peer of session {} to enable Stream Management ({}), requesting resumption: {}.", session, namespace, resume );
            final Element enable = DocumentHelper.createElement( QName.get( "enable", namespace ) );
            if ( resume ) {
                enable.addAttribute( "resume", "true" );
            }
            session.deliverRawText( enable.asXML() );
        }
    }

    /**
     * Records that Openfire does not ask the peer to enable Stream Management on this stream, for example because the
     * peer did not offer it: the status becomes {@link EnableRequestStatus#SKIPPED}, after which no request is sent.
     * This finishes negotiation, as reported by {@link #getNegotiationOutcome()}.
     *
     * This has no effect after an earlier request, or while Stream Management is enabled.
     */
    public void skipEnable()
    {
        synchronized ( this ) {
            if ( enableRequestStatus != EnableRequestStatus.NOT_SENT || isEnabled() ) {
                Log.trace( "Ignoring that Stream Management is not requested on session {}, as that was asked or skipped before (status: {}) or it is enabled (enabled: {}).", session, enableRequestStatus, isEnabled() );
                return;
            }
            enableRequestStatus = EnableRequestStatus.SKIPPED;
        }
        negotiationOutcome.complete( EnableRequestStatus.SKIPPED );
    }

    /**
     * Returns a future that completes when negotiation of Stream Management has finished: when the peer enabled or
     * refused Stream Management at the request of Openfire, or when Openfire decided not to ask (see
     * {@link #skipEnable()}). The future completes with {@link EnableRequestStatus#ENABLED},
     * {@link EnableRequestStatus#REFUSED} or {@link EnableRequestStatus#SKIPPED} respectively.
     *
     * The future does not complete when the peer does not answer, or when the stream closes before negotiation has
     * finished. Completing the returned future does not affect this instance.
     *
     * @return a future for the outcome of negotiation.
     */
    @Nonnull
    public CompletableFuture<EnableRequestStatus> getNegotiationOutcome()
    {
        return negotiationOutcome.copy();
    }

    /**
     * Returns the progress of a request to enable Stream Management that Openfire sent using
     * {@link #requestEnable(String)}.
     *
     * @return the progress of the request.
     */
    @Nonnull
    public EnableRequestStatus getEnableRequestStatus()
    {
        return enableRequestStatus;
    }

    /**
     * Returns the request to resume the stream of another session on the connection of this stream manager, which is
     * used only when that connection is opened for that.
     *
     * @return the request to resume a stream (never null).
     */
    @Nonnull
    public OutboundResumeRequest getResumeRequest()
    {
        return resumeRequest;
    }

    /**
     * Processes the {@code <enabled/>} or {@code <failed/>} element with which the peer answers a request of Openfire to
     * enable Stream Management. Such an element that does not answer a request of Openfire is refused.
     *
     * @param element The answer of the peer.
     */
    private void processEnableResponse(@Nonnull final Element element)
    {
        final String requested;
        final boolean answersRequest;
        final boolean enabled;
        final boolean resumable;
        synchronized ( this ) {
            requested = requestedNamespace;
            answersRequest = enableRequestStatus == EnableRequestStatus.PENDING;
            // A peer that answers in a version other than the one requested is not taken to have enabled that version.
            enabled = answersRequest && "enabled".equals( element.getName() ) && element.getNamespaceURI().equals( requested );
            // XEP-0198 § 5: a peer that allows resumption sets 'resume' to "true" or "1", and includes an 'id'.
            resumable = enabled && resumeRequested && isTrue( element.attributeValue( "resume" ) ) && element.attributeValue( "id" ) != null && !element.attributeValue( "id" ).isBlank();
            if ( enabled ) {
                // OF-2425: The peer counts the stanzas that were sent since the request (XEP-0198 § 4), so those that follow are numbered after them.
                skipOutboundStanzas( sentWhilePending );
                if ( resumable ) {
                    setSmId( element.attributeValue( "id" ) );
                    peerMaximumResumptionTime = parseMaximumResumptionTime( element.attributeValue( "max" ) );
                    peerLocation = element.attributeValue( "location" );
                    peerAddress = addressOfConnection();
                    setResume( true );
                }
                setNamespace( requested );
                enableRequestStatus = EnableRequestStatus.ENABLED;
            } else if ( answersRequest ) {
                enableRequestStatus = EnableRequestStatus.REFUSED;
            }
        }

        if ( !answersRequest ) {
            Log.debug( "Refusing '{}' from the peer of session {}, as no request of Openfire to enable Stream Management awaits an answer (status: {}).", element.getName(), session, enableRequestStatus );
            refuse( element );
            return;
        }

        if ( resumable ) {
            Log.debug( "The peer of session {} enabled Stream Management ({}), and allows the stream to be resumed (SM-ID: {}, preferred maximum resumption time: {}, location: {}, address of the connection: {}). Stanzas sent while the request awaited an answer, which are counted but not tracked: {}.", session, requested, getSmId(), peerMaximumResumptionTime, peerLocation, peerAddress, sentWhilePending );
        } else if ( enabled ) {
            // An offer of resumption that was not requested, or that lacks an 'id', is not used.
            Log.debug( "The peer of session {} enabled Stream Management ({}), without a stream that can be resumed (requested: {}, 'resume': {}, 'id': {}). Stanzas sent while the request awaited an answer, which are counted but not tracked: {}.", session, requested, resumeRequested, element.attributeValue( "resume" ), element.attributeValue( "id" ), sentWhilePending );
        } else {
            Log.debug( "The peer of session {} did not enable Stream Management ({}). It answered with '{}' in namespace '{}', reporting: {}", session, requested, element.getName(), element.getNamespaceURI(), element.elements().stream().map( Element::getName ).findFirst().orElse( "(no condition)" ) );
        }
        negotiationOutcome.complete( enabled ? EnableRequestStatus.ENABLED : EnableRequestStatus.REFUSED );
    }

    /**
     * Checks whether the value of a boolean attribute is true: "true" or "1" (XML Schema boolean).
     *
     * @param value The value of the attribute (possibly null).
     * @return true if the value is true.
     */
    private static boolean isTrue(@Nullable final String value)
    {
        return "true".equals( value ) || "1".equals( value );
    }

    /**
     * Parses the 'max' attribute of {@code <enabled/>}: the preferred maximum resumption time of the peer, in seconds.
     *
     * @param value The value of the attribute (possibly null).
     * @return the preferred maximum resumption time, or null when there is none, or it is not a positive number.
     */
    @Nullable
    private Duration parseMaximumResumptionTime(@Nullable final String value)
    {
        if ( value == null ) {
            return null;
        }
        try {
            final long seconds = Long.parseLong( value.trim() );
            if ( seconds > 0 ) {
                return Duration.ofSeconds( seconds );
            }
        } catch ( NumberFormatException e ) {
            // Handled below.
        }
        Log.debug( "Ignoring the preferred maximum resumption time of the peer of session {}, as it is not a positive number of seconds: '{}'", session, value );
        return null;
    }

    /**
     * Returns the preferred maximum resumption time that the peer reported when it enabled Stream Management with a
     * stream that can be resumed (the 'max' attribute of {@code <enabled/>}, XEP-0198 § 3).
     *
     * @return the preferred maximum resumption time of the peer, or null when it reported none, or the stream cannot be resumed.
     */
    @Nullable
    public Duration getPeerMaximumResumptionTime()
    {
        return peerMaximumResumptionTime;
    }

    /**
     * Returns the location at which the peer prefers to be reconnected to for resuming the stream, as it reported when it
     * enabled Stream Management with a stream that can be resumed (the 'location' attribute of {@code <enabled/>},
     * XEP-0198 § 3). The value is as the peer sent it: a domain name or IP address, optionally followed by a port (see
     * {@link org.jivesoftware.openfire.net.SocketUtil#createSocketToLocation(String, String, int, Duration, java.util.function.Predicate)}).
     *
     * @return the location that the peer reported, or null when it reported none, or the stream cannot be resumed.
     */
    @Nullable
    public String getPeerLocation()
    {
        return peerLocation;
    }

    /**
     * Returns the address of the peer to which the connection was made on which it enabled Stream Management with a
     * stream that can be resumed. A location that the peer names (see {@link #getPeerLocation()}) is connected to at a
     * private address only when this address is private too (see
     * {@link org.jivesoftware.openfire.net.SocketUtil#locationAddressFilter(InetAddress)}).
     *
     * @return the address, or null when it is not known, or the stream cannot be resumed.
     */
    @Nullable
    public InetAddress getPeerAddress()
    {
        return peerAddress;
    }

    /**
     * Returns the address of the peer of the current connection of the session.
     *
     * @return the address, or null when the session has no connection, or its address cannot be determined.
     */
    @Nullable
    private InetAddress addressOfConnection()
    {
        final Connection connection = session.getConnection();
        if ( connection == null ) {
            return null;
        }
        try {
            return InetAddress.getByAddress( connection.getAddress() );
        } catch ( UnknownHostException | RuntimeException e ) {
            Log.debug( "Unable to determine the address of the peer of session {}.", session, e );
            return null;
        }
    }

    @Override
    int getMaximumUnacknowledgedStanzas()
    {
        return MAX_UNACKNOWLEDGED.getValue();
    }

    /**
     * Asks the peer to acknowledge the stanzas that it received ({@code <r/>}), when Stream Management is enabled and
     * stanzas are unacknowledged. This is for a connection that has gone quiet: an acknowledgement is otherwise only
     * requested after a number of stanzas (see {@code stream.management.requestFrequency}), so the last stanzas that are
     * sent before a connection goes quiet would stay unacknowledged, and would be sent again or returned to their
     * senders when the connection is closed for being idle.
     *
     * @return true if an acknowledgement was requested.
     */
    public boolean requestAcknowledgementOfUnacknowledgedStanzas()
    {
        final int unacknowledged;
        synchronized ( this ) {
            unacknowledged = getUnacknowledgedEntries().size();
            if ( !isEnabled() || unacknowledged == 0 ) {
                return false;
            }
            requestOutboundAcknowledgement();
        }
        Log.debug( "Requested an acknowledgement from the peer of session {}, which has {} unacknowledged stanza(s) on a connection that has gone quiet.", session, unacknowledged );
        return true;
    }

    /**
     * Checks whether the peer sent a valid acknowledgement ({@code <a/>}) on the stream since it was most recently
     * resumed (see {@link #onResume(JID, long)}), which shows that the resumed stream works. This is also true when the
     * stream was never resumed.
     *
     * @return false if the stream was resumed and the peer has not acknowledged anything on it since, otherwise true.
     */
    public boolean isAcknowledgedSinceResumption()
    {
        return !resumedWithoutAcknowledgement;
    }

    @Override
    void outboundAcknowledgementProcessed()
    {
        if ( resumedWithoutAcknowledgement ) {
            Log.debug( "The peer of session {} acknowledged stanzas on the resumed stream.", session );
            resumedWithoutAcknowledgement = false;
        }
    }

    /**
     * Records that the connection of the session broke while its stream can be resumed, after which stanzas that are
     * delivered to the session are queued rather than sent (see {@link #queue(Packet, boolean)}). This has no effect
     * when Stream Management is not enabled.
     */
    public synchronized void startQueueing()
    {
        if ( isEnabled() && !queueing ) {
            Log.debug( "Queueing stanzas for session {} from now on, as its connection broke while its stream can be resumed.", session );
            queueing = true;
        }
    }

    /**
     * Queues a stanza that is delivered to the session, if it is not to be sent: after {@link #startQueueing()}, or when
     * the connection of the session is broken while its stream can be resumed and resumption on server connections is
     * enabled. A copy of the stanza is queued, which keeps the marker of a stanza that is routed again (see
     * {@link #copyRoutedAgainMarker(Packet, Packet)}). A queued stanza is not counted or tracked, as it is not sent.
     *
     * When more stanzas are queued than {@link #MAX_QUEUED_WHILE_BROKEN} allows, the stanza is queued, and the session
     * is ended, which routes the queued stanzas again.
     *
     * The caller that holds the lock of this instance while it decides between this and sending a stanza, can rely on
     * a stanza not being sent once stanzas are queued.
     *
     * @param packet The stanza that is delivered to the session.
     * @param connectionBroken Whether the session has no connection, or its connection is closed.
     * @return true if the stanza is queued, false if it is to be handled otherwise.
     */
    public boolean queue(@Nonnull final Packet packet, final boolean connectionBroken)
    {
        final int size;
        final boolean limitExceeded;
        synchronized ( this ) {
            if ( !isEnabled() ) {
                // OF-2425: onClose() handled the queued stanzas already, so a stanza that is queued now would never be handled.
                return false;
            }
            if ( !queueing ) {
                if ( !connectionBroken || !getResume() || !StreamManager.isServerResumptionEnabled() ) {
                    return false;
                }
                Log.debug( "Queueing stanzas for session {} from now on, as its connection broke while its stream can be resumed.", session );
                queueing = true;
            }
            final Packet copy = packet.createCopy();
            copyRoutedAgainMarker( packet, copy );
            queuedStanzas.add( copy );
            size = queuedStanzas.size();
            limitExceeded = !queueLimitExceeded && size > MAX_QUEUED_WHILE_BROKEN.getValue();
            if ( limitExceeded ) {
                queueLimitExceeded = true;
            }
        }
        Log.trace( "Queued '{}' stanza of type '{}' with ID '{}' for session {}, of which the connection is broken. Queued stanzas: {}", packet.getElement().getName(), packet.getElement().attributeValue( "type" ), packet.getID(), session, size );
        if ( limitExceeded ) {
            endForExceedingQueueLimit( size );
        }
        return true;
    }

    /**
     * Returns the stanzas that are queued, as an unmodifiable copy that does not reflect later changes.
     *
     * @return the queued stanzas, in the order in which they were queued.
     */
    @Nonnull
    synchronized List<Packet> getQueuedStanzas()
    {
        return List.copyOf( queuedStanzas );
    }

    /**
     * Ends the session after more stanzas were queued than {@link #MAX_QUEUED_WHILE_BROKEN} allows (ADR-013),
     * as when the session is not resumed in time: the stream is made non-resumable, so that a session that is
     * not detached yet is not detached, and a session that is detached is ended. Ending it is done by another thread.
     * A session that is being resumed is no longer detached, and is not ended: its queued stanzas are sent on the resumed
     * stream, which can then not be resumed again.
     *
     * @param size The number of queued stanzas.
     */
    private void endForExceedingQueueLimit(final int size)
    {
        Log.debug( "Ending session {}, as {} stanzas are queued while its connection is broken, while the maximum is {}.", session, size, MAX_QUEUED_WHILE_BROKEN.getValue() );
        formalClose();
        final Connection connection = session.getConnection();
        if ( connection != null ) {
            // OF-2425: Its close listener can have detached the session before resumption was disabled. End it then.
            connection.getCloseFuture().thenRun( () -> {
                if ( session.isDetached() ) {
                    TaskEngine.getInstance().submit( () -> XMPPServer.getInstance().getSessionManager().terminateDetached( session ) );
                }
            } );
        } else {
            TaskEngine.getInstance().submit( () -> XMPPServer.getInstance().getSessionManager().terminateDetached( session ) );
        }
    }

    /**
     * Registers that Openfire sends a stanza to the peer. While a request to enable Stream Management awaits an answer,
     * the stanza is only counted, as the peer counts it once it enables Stream Management. Otherwise, this behaves as
     * {@link StreamManager#sentStanza(Packet)}: the stanza is tracked while Stream Management is enabled. A stanza that
     * is routed again after another session closed (see {@link #onClose(PacketRouter, JID)}) is tracked as sent again.
     *
     * @param packet The stanza that is sent.
     */
    @Override
    public void sentStanza(Packet packet)
    {
        synchronized ( this ) {
            if ( enableRequestStatus == EnableRequestStatus.PENDING ) {
                sentWhilePending++;
                return;
            }
            super.sentStanza( packet, isRoutedAgain( packet ) );
        }
    }

    /**
     * Gives a copy of a stanza the marker that records that the stanza is routed again after the session on which it was
     * unacknowledged closed, if the stanza has that marker. Code that copies a stanza on its way to an outgoing server
     * session, and sends the copy instead of the stanza, invokes this so that the session that sends the copy tracks it
     * as sent again, and does not send it again a second time.
     *
     * The marker is kept in memory on this cluster node only. A stanza that is delivered by another cluster node, or
     * that is serialized, loses it.
     *
     * @param original The stanza that is copied.
     * @param copy The copy that is sent instead of the stanza.
     */
    public static void copyRoutedAgainMarker(@Nonnull final Packet original, @Nonnull final Packet copy)
    {
        if ( ROUTED_AGAIN.contains( original ) ) {
            ROUTED_AGAIN.add( copy );
        }
    }

    /**
     * Checks whether a stanza is routed again after the session on which it was unacknowledged closed.
     *
     * @param packet The stanza to check.
     * @return true if the stanza is routed again.
     */
    @VisibleForTesting
    static boolean isRoutedAgain(@Nonnull final Packet packet)
    {
        return ROUTED_AGAIN.contains( packet );
    }

    /**
     * Abandons the stream, before its session is closed while its connection may still deliver what was written to it,
     * as when the connection is closed because it stalled rather than because it broke. Resumption is disabled for
     * good, so that the session is closed rather than detached: the close ends the stream for the peer, which can
     * then not resume it. When the session closes, none of the stanzas that the peer did not acknowledge is routed
     * again: each is handled as a stanza that was sent again before (see {@link #onClose(PacketRouter, JID)}). Openfire
     * cannot tell whether the peer received them, and the abandoned connection can still deliver them, so that a copy
     * routed over a new connection would reach the peer twice. Stanzas that were queued and never sent are routed as
     * usual.
     *
     * A session that is being resumed when its stream is abandoned has no connection for its owner to close. The
     * connection that it is resumed on is closed as soon as the resumption completes (see {@link #onResume(JID, long)}).
     */
    public void abandon()
    {
        synchronized ( this ) {
            abandoned = true;
            // Under the same lock as the abandonment, so that a resumption that completes in between cannot leave the session to be detached rather than closed.
            formalClose();
        }
    }

    /**
     * Answers an element of the peer that is unexpected on this stream with {@code <failed/>}, in the namespace of that
     * element. Unlike {@link #sendError(PacketError)}, this leaves the state of Stream Management as it is.
     *
     * @param element The unexpected element.
     */
    void refuse(@Nonnull final Element element)
    {
        session.deliverRawText( buildFailedElement( element.getNamespaceURI(), PacketError.Condition.unexpected_request ).asXML() );
    }

    /**
     * Handles the stanzas that the peer did not acknowledge, for a session that closed without being resumed, and
     * disables Stream Management for the session.
     *
     * Openfire cannot know whether the peer received these stanzas. Messages, presences and IQ responses (of type
     * 'result' or 'error') are routed again, so that they can reach their recipient over another connection. Messages
     * and presences that are routed again get a delay stamp (XEP-0203) with the time at which they were first sent, if
     * they do not have one. An IQ request (of type 'get' or 'set') is not routed again, as it can have side effects that
     * must not be repeated: its sender receives a 'service-unavailable' error instead, as RFC 6120 § 8.2.3 requires a
     * response to every IQ request.
     *
     * A stanza is sent again at most once, so that a stanza that makes the peer close the connection does not do so on
     * every new connection. A stanza that was sent again, and is unacknowledged when this session closes, is returned to
     * its sender as a 'service-unavailable' error. When the session was closed because more stanzas went unacknowledged
     * than {@link #MAX_UNACKNOWLEDGED} allows, no stanza is sent again: each is handled as one that was sent again
     * before. Openfire cannot tell whether the peer received them, and sent again in one go, they would exceed the
     * maximum on the new connection before the peer could acknowledge them. The same applies when the stream was
     * abandoned ({@link #abandon()}), as the abandoned connection can still deliver them. No error is returned for a stanza of type
     * 'error' (RFC 6120 § 8.3.1),
     * an IQ result (RFC 6120 § 8.2.3), or a presence, of any type (RFC 6121 § 8.5.3.2.2): those are dropped. A stanza
     * that is routed again keeps a marker in memory, with which the session that sends it next tracks it as sent again
     * (see {@link #copyRoutedAgainMarker(Packet, Packet)}).
     *
     * An error that returns a stanza names this server as the entity that generated it (see
     * {@link #isErrorGeneratedBy(Packet, String)}). Of a stanza that is dropped, the listeners registered with
     * {@link #addDroppedStanzaListener(DroppedStanzaListener)} are told, after the errors are routed.
     *
     * Stanzas that were sent while a request to enable Stream Management awaited an answer are not tracked, and are
     * therefore not handled. When Stream Management is not enabled, no stanzas are handled.
     *
     * Stanzas that were queued while the connection of the session was broken (see {@link #queue(Packet, boolean)})
     * were never sent. They are routed again after the unacknowledged stanzas, in the order in which they were queued,
     * without a delay stamp, and keep the marker of a stanza that was routed again before. No stanza is queued after
     * this. The errors that return stanzas to their senders are routed after all other stanzas.
     *
     * This must be invoked after the routes of the session are removed. While the session is a route, a stanza that is
     * routed again reaches that session rather than another connection. To have the routes removed as part of this,
     * use {@link #onClose(PacketRouter, JID, Collection, Consumer)}.
     *
     * @param router the router used to route the stanzas.
     * @param serverAddress this server's bare-domain address, used to stamp delay information on messages and presences.
     */
    @Override
    public void onClose(PacketRouter router, JID serverAddress)
    {
        onClose( router, serverAddress, List.of(), domainPair -> {} );
    }

    /**
     * Removes the routes of the provided domain pairs of the session, and handles the stanzas of the session as
     * {@link #onClose(PacketRouter, JID)} describes, for a session that closed without being resumed.
     *
     * This is done one domain pair at a time: the route of the domain pair is removed, and then, while holding the mutex
     * with which stanzas for a domain pair are routed ({@link OutgoingSessionPromise#getMutex(DomainPair)}), its
     * stanzas are handled, its unacknowledged ones first. A stanza for the domain pair that is routed while they are
     * handled waits for that mutex, and then follows them to another connection. The route is removed without holding
     * that mutex, as removing it can wait for a cluster-wide lock, which another cluster node can hold while it
     * connects for the same domain pair: a stanza that is routed after the route is removed, but before the mutex is
     * taken, can go out ahead of them. Stanzas that this stream manager queued until then are among the stanzas that
     * are handled. The stanzas that belong to none of the provided domain pairs are handled after that, without
     * holding a mutex. The routes are removed also when Stream Management is not enabled, in which case no stanzas are
     * handled.
     *
     * The errors that are returned to the senders of stanzas are routed last, without holding a mutex: they go to local
     * senders, which can route other stanzas in turn, for example to another remote domain, of which the mutex can be
     * held by another thread that waits for one held here.
     *
     * This must be invoked without holding the lock of this instance.
     *
     * @param router the router used to route the stanzas.
     * @param serverAddress this server's bare-domain address, used to stamp delay information on messages and presences.
     * @param domainPairs the domain pairs of the session, of which the routes are to be removed.
     * @param removeRoute removes the route of a domain pair. A failure to remove one does not keep the stanzas of that
     *                    domain pair from being handled, or the other routes from being removed.
     */
    public void onClose(@Nonnull final PacketRouter router, @Nonnull final JID serverAddress, @Nonnull final Collection<DomainPair> domainPairs, @Nonnull final Consumer<DomainPair> removeRoute)
    {
        final List<UnacknowledgedStanzaQueue.Entry> unacknowledged = new ArrayList<>();
        final boolean handleStanzas;
        final boolean exceededMaximum;
        final boolean wasAbandoned;
        synchronized ( this ) {
            // OF-2425: Sent again in one go, more stanzas than the maximum would exceed it on the new connection too, before the peer could acknowledge them.
            exceededMaximum = hasExceededMaximumUnacknowledgedStanzas();
            // The abandoned connection can still deliver them, so that a copy sent over a new connection would arrive twice.
            wasAbandoned = abandoned;
            // OF-2425: Stays enabled until all domain pairs are done, so that stanzas that are queued meanwhile are handled below.
            handleStanzas = isEnabled() && !closing;
            if ( handleStanzas ) {
                closing = true;
                unacknowledged.addAll( getUnacknowledgedEntries() );
            }
        }
        final int unacknowledgedCount = unacknowledged.size();

        Handled handled = new Handled( 0, 0, 0 );
        int queuedCount = 0;
        final List<Packet> errors = new ArrayList<>();
        final List<Packet> dropped = new ArrayList<>();
        for ( final DomainPair domainPair : domainPairs ) {
            // OF-2425: Not under the mutex: removing a route can wait for a cluster lock, held by a node that connects meanwhile.
            try {
                removeRoute.accept( domainPair );
            } catch ( Exception e ) {
                Log.warn( "Unable to remove route {} of session {}, which closed without being resumed.", domainPair, session, e );
            }
            if ( !handleStanzas ) {
                continue;
            }
            // OF-2425: One mutex at a time, never nested. The lock of this instance is taken inside it.
            synchronized ( OutgoingSessionPromise.getInstance().getMutex( domainPair ) ) {
                final List<Packet> queued;
                synchronized ( this ) {
                    queued = takeOf( queuedStanzas, domainPair );
                }
                handled = handled.plus( routeAgainOrReturn( takeOf( unacknowledged, domainPair, UnacknowledgedStanzaQueue.Entry::getPacket ), !exceededMaximum && !wasAbandoned, router, serverAddress, errors, dropped ) );
                routeQueued( queued, router );
                queuedCount += queued.size();
            }
        }
        if ( !handleStanzas ) {
            return;
        }

        final List<Packet> queued;
        synchronized ( this ) {
            queued = new ArrayList<>( queuedStanzas );
            queuedStanzas.clear();
            setNamespace( null );
        }
        // OF-2425: The stanzas are routed without holding the lock, as routing can deliver them to another session.
        handled = handled.plus( routeAgainOrReturn( unacknowledged, !exceededMaximum && !wasAbandoned, router, serverAddress, errors, dropped ) );
        routeQueued( queued, router );
        queuedCount += queued.size();
        routeErrors( errors, router );
        tellOfDropped( dropped );
        if ( unacknowledgedCount > 0 || queuedCount > 0 ) {
            Log.debug( "Session {} closed without being resumed, with {} unacknowledged stanza(s): {} routed again, {} returned to the sender as an error, {} dropped as no error can be returned for them. None routed again, as the maximum of unacknowledged stanzas was exceeded: {}, or the stream was abandoned: {}. Queued stanzas that were never sent, routed again: {}. Routes removed first: {}", session, unacknowledgedCount, handled.sentAgain(), handled.returned(), handled.dropped(), exceededMaximum, wasAbandoned, queuedCount, domainPairs );
        }
    }

    /**
     * Removes the stanzas of a domain pair from a collection, and returns them.
     *
     * @param stanzas The stanzas, from which those of the domain pair are removed.
     * @param domainPair The domain pair.
     * @return the stanzas of the domain pair, in the order of the collection.
     */
    @Nonnull
    private static List<Packet> takeOf(@Nonnull final Collection<Packet> stanzas, @Nonnull final DomainPair domainPair)
    {
        return takeOf( stanzas, domainPair, packet -> packet );
    }

    /**
     * Removes the elements of a collection of which the stanza belongs to a domain pair, and returns them.
     *
     * @param elements The elements, from which those of the domain pair are removed.
     * @param domainPair The domain pair.
     * @param stanzaOf Gives the stanza of an element.
     * @return the elements of the domain pair, in the order of the collection.
     */
    @Nonnull
    private static <T> List<T> takeOf(@Nonnull final Collection<T> elements, @Nonnull final DomainPair domainPair, @Nonnull final Function<T, Packet> stanzaOf)
    {
        final List<T> result = new ArrayList<>();
        for ( final Iterator<T> iterator = elements.iterator(); iterator.hasNext(); ) {
            final T element = iterator.next();
            if ( domainPair.equals( pairOf( stanzaOf.apply( element ) ) ) ) {
                iterator.remove();
                result.add( element );
            }
        }
        return result;
    }

    /**
     * The number of unacknowledged stanzas that were routed again, returned to their sender as an error, or dropped.
     */
    private record Handled(int sentAgain, int returned, int dropped)
    {
        private Handled plus(@Nonnull final Handled other)
        {
            return new Handled( sentAgain + other.sentAgain, returned + other.returned, dropped + other.dropped );
        }
    }

    /**
     * Handles stanzas that the peer did not acknowledge, and that are not sent again on this stream: each is routed
     * again, or returned to its sender as an error, or dropped, as described in {@link #onClose(PacketRouter, JID)}.
     * The errors are not routed, but added to the provided list, to be routed with {@link #routeErrors(List, PacketRouter)}.
     * This must be invoked without holding the lock of this instance.
     *
     * @param unacknowledged The unacknowledged stanzas, in the order in which they were sent.
     * @param mayRouteAgain whether stanzas may be routed again. When false, each is handled as one that was sent again before.
     * @param router the router used to route the stanzas.
     * @param serverAddress this server's bare-domain address, used to stamp delay information on messages and presences.
     * @param errors the list to which the errors that are to be returned to the senders of stanzas are added.
     * @param droppedStanzas the list to which the stanzas that are dropped are added, of which the listeners are to be
     *                       told with {@link #tellOfDropped(List)}.
     * @return how the stanzas were handled.
     */
    @Nonnull
    private Handled routeAgainOrReturn(@Nonnull final Collection<UnacknowledgedStanzaQueue.Entry> unacknowledged, final boolean mayRouteAgain, @Nonnull final PacketRouter router, @Nonnull final JID serverAddress, @Nonnull final List<Packet> errors, @Nonnull final List<Packet> droppedStanzas)
    {
        int sentAgain = 0;
        int returned = 0;
        int dropped = 0;
        for ( final UnacknowledgedStanzaQueue.Entry entry : unacknowledged ) {
            final Packet packet = entry.getPacket();
            try {
                if ( mayRouteAgain && isToBeSentAgain( entry ) ) {
                    Log.trace( "Routing unacknowledged '{}' stanza of type '{}' with ID '{}' of session {} again.", packet.getElement().getName(), packet.getElement().attributeValue( "type" ), packet.getID(), session );
                    final Packet copy = copyForSendingAgain( entry, serverAddress );
                    ROUTED_AGAIN.add( copy );
                    router.route( copy );
                    sentAgain++;
                    continue;
                }
                final Packet error = createErrorResponse( packet, serverAddress );
                Log.trace( "Not routing unacknowledged '{}' stanza of type '{}' with ID '{}' of session {} again (sent again before: {}, maximum of unacknowledged stanzas exceeded: {}). Returning it to its sender as an error: {}", packet.getElement().getName(), packet.getElement().attributeValue( "type" ), packet.getID(), session, entry.isSentAgain(), !mayRouteAgain, error != null );
                if ( error != null ) {
                    errors.add( error );
                    returned++;
                } else {
                    droppedStanzas.add( packet );
                    dropped++;
                }
            } catch ( Exception e ) {
                // The stanza itself is not logged, as it can have private content.
                Log.warn( "Unable to handle an unacknowledged '{}' stanza of type '{}' with ID '{}', of session {} that closed.", packet.getElement().getName(), packet.getElement().attributeValue( "type" ), packet.getID(), session, e );
            }
        }
        return new Handled( sentAgain, returned, dropped );
    }

    /**
     * Routes errors that return stanzas to their senders, in order. This must be invoked without holding the lock of this
     * instance or a mutex of {@link OutgoingSessionPromise#getMutex(DomainPair)}: the errors go to local senders, which
     * can route other stanzas in turn, for example to a remote domain of which another thread holds the mutex while it
     * waits for one held here.
     *
     * @param errors The errors.
     * @param router the router used to route the errors.
     */
    private void routeErrors(@Nonnull final List<Packet> errors, @Nonnull final PacketRouter router)
    {
        for ( final Packet error : errors ) {
            try {
                router.route( error );
            } catch ( Exception e ) {
                Log.warn( "Unable to route the '{}' error with ID '{}' that returns an unacknowledged stanza of session {} to its sender.", error.getElement().getName(), error.getID(), session, e );
            }
        }
    }

    /**
     * Routes stanzas that were queued, and never sent, again, in order, so that they go out over another
     * connection. This must be invoked without holding the lock of this instance.
     *
     * @param queued The stanzas, in the order in which they were delivered.
     * @param router the router used to route the stanzas.
     */
    private void routeQueued(@Nonnull final Collection<Packet> queued, @Nonnull final PacketRouter router)
    {
        // OF-2425: Queued stanzas were never sent, so they go out over a new connection after the unacknowledged ones (ADR-013).
        for ( final Packet packet : queued ) {
            try {
                router.route( packet );
            } catch ( Exception e ) {
                Log.warn( "Unable to route a queued '{}' stanza of type '{}' with ID '{}', of session {} that closed.", packet.getElement().getName(), packet.getElement().attributeValue( "type" ), packet.getID(), session, e );
            }
        }
    }

    /**
     * Decides whether a stanza that the peer did not acknowledge when the session closed is to be sent again, rather than
     * returned to its sender as an error. Messages, presences and IQ responses are sent again, IQ requests are not. A
     * stanza that was sent again before is not sent again a second time.
     *
     * @param entry The unacknowledged stanza.
     * @return true if the stanza is to be sent again.
     */
    private static boolean isToBeSentAgain(@Nonnull final UnacknowledgedStanzaQueue.Entry entry)
    {
        return !entry.isSentAgain() && !( entry.getPacket() instanceof IQ iq && iq.isRequest() );
    }

    /**
     * Returns a copy of an unacknowledged stanza to route again. A message or presence gets a delay stamp (XEP-0203)
     * with the time at which it was first sent, unless it has one already.
     *
     * @param entry The unacknowledged stanza.
     * @param serverAddress this server's bare-domain address, which is recorded as the entity that delayed the stanza.
     * @return a copy of the stanza.
     */
    @Nonnull
    private static Packet copyForSendingAgain(@Nonnull final UnacknowledgedStanzaQueue.Entry entry, @Nonnull final JID serverAddress)
    {
        final Packet copy = entry.getPacket().createCopy();
        if ( ( copy instanceof Message || copy instanceof Presence ) && copy.getExtension( "delay", "urn:xmpp:delay" ) == null ) {
            final Element delayInformation = copy.getElement().addElement( "delay", "urn:xmpp:delay" );
            delayInformation.addAttribute( "stamp", XMPPDateTimeFormat.format( entry.getTimestamp() ) );
            delayInformation.addAttribute( "from", serverAddress.toBareJID() );
        }
        return copy;
    }

    /**
     * Creates the error with which the sender of a stanza learns that the stanza may not have reached its recipient, if
     * an error can be returned for it. The condition is 'service-unavailable', with type 'cancel': XEP-0198 § 4 says to
     * treat unacknowledged stanzas as stanzas sent to an unavailable resource, and for an IQ sent to such a resource a
     * server returns 'service-unavailable' (RFC 6121 § 8.5.3.2.3). 'recipient-unavailable' is not used, as the error is
     * returned whatever the availability of the recipient, and RFC 6120 § 8.3.3.19 requires 'service-unavailable' where
     * 'recipient-unavailable' would reveal that availability to an entity that is not authorized to know it. The error
     * swaps the addresses of the stanza, and has its ID (RFC 6120 § 8.3.1), but does not include its content.
     *
     * The error names this server as the entity that generated it, in the 'by' attribute of its error element (RFC 6120
     * § 8.3.2). It comes from the address that the stanza was sent to, as any error for it does, so without that
     * attribute its sender could not tell it from an error that the recipient returned, which shows that the recipient
     * can be reached.
     *
     * No error is returned for:
     * <ul>
     *     <li>a stanza of type 'error', as an error must not be answered with an error (RFC 6120 § 8.3.1);</li>
     *     <li>an IQ result, as it must not be answered with an IQ response (RFC 6120 § 8.2.3);</li>
     *     <li>a presence without a type or of type 'unavailable', which a server "MUST silently ignore" when it is sent
     *     to an unavailable resource (RFC 6121 § 8.5.3.2.2);</li>
     *     <li>a presence of type 'probe', which a server sends on behalf of a user (RFC 6121 § 4.3), so that no client of
     *     that user awaits an answer;</li>
     *     <li>a presence of type 'subscribe', 'subscribed', 'unsubscribe' or 'unsubscribed', which a server stamps with
     *     the bare JID of the user (RFC 6121 § 3), to which Openfire does not route a presence.</li>
     * </ul>
     *
     * @param packet The stanza.
     * @param serverAddress this server's bare-domain address, which the error names as the entity that generated it.
     * @return the error response, or null when no error is to be returned for the stanza.
     */
    @Nullable
    private static Packet createErrorResponse(@Nonnull final Packet packet, @Nonnull final JID serverAddress)
    {
        if ( "error".equals( packet.getElement().attributeValue( "type" ) ) ) {
            return null;
        }
        if ( packet instanceof IQ iq ) {
            if ( !iq.isRequest() ) {
                return null;
            }
            final IQ error = IQ.createResultIQ( iq );
            error.setError( PacketError.Condition.service_unavailable );
            markAsGeneratedBy( error, serverAddress );
            return error;
        }
        if ( packet instanceof Message message ) {
            final Message error = new Message();
            error.setID( message.getID() );
            error.setTo( message.getFrom() );
            error.setFrom( message.getTo() );
            error.setThread( message.getThread() );
            error.setType( Message.Type.error );
            error.setError( PacketError.Condition.service_unavailable );
            markAsGeneratedBy( error, serverAddress );
            return error;
        }
        // OF-2425: A presence of any type is dropped, as RFC 6121 § 8.5.3.2.2 says for one sent to an unavailable resource.
        return null;
    }

    /**
     * The name of the attribute of an error element that names the entity that generated the error (RFC 6120 § 8.3.2).
     */
    public static final String ERROR_GENERATED_BY_ATTRIBUTE = "by";

    /**
     * Names this server as the entity that generated the error of a stanza.
     *
     * @param error A stanza that has an error element.
     * @param serverAddress this server's bare-domain address.
     */
    private static void markAsGeneratedBy(@Nonnull final Packet error, @Nonnull final JID serverAddress)
    {
        final Element element = error.getElement().element( "error" );
        if ( element != null ) {
            element.addAttribute( ERROR_GENERATED_BY_ATTRIBUTE, serverAddress.getDomain() );
        }
    }

    /**
     * Returns whether a stanza is an error that this server generated for a stanza that Stream Management gave up on,
     * rather than one that the entity that it comes from returned: its error element names this server in its 'by'
     * attribute (RFC 6120 § 8.3.2).
     *
     * @param stanza A stanza.
     * @param serverDomain the domain of this server.
     * @return true when the stanza carries an error that names the domain as the entity that generated it.
     */
    public static boolean isErrorGeneratedBy(@Nonnull final Packet stanza, @Nonnull final String serverDomain)
    {
        final Element element = stanza.getElement().element( "error" );
        return element != null && serverDomain.equalsIgnoreCase( element.attributeValue( ERROR_GENERATED_BY_ATTRIBUTE ) );
    }

    /**
     * Tells the listeners of stanzas that were given up on without an error being returned to their senders. This must
     * be invoked without holding the lock of this instance or a mutex of
     * {@link OutgoingSessionPromise#getMutex(DomainPair)}, as {@link #routeErrors(List, PacketRouter)} is. A listener
     * that throws does not keep the others from being told.
     *
     * @param dropped The stanzas, in the order in which they were sent.
     */
    private void tellOfDropped(@Nonnull final List<Packet> dropped)
    {
        if ( dropped.isEmpty() || DROPPED_STANZA_LISTENERS.isEmpty() ) {
            return;
        }
        for ( final Packet stanza : dropped ) {
            for ( final DroppedStanzaListener listener : DROPPED_STANZA_LISTENERS ) {
                try {
                    listener.stanzaDropped( stanza );
                } catch ( Exception e ) {
                    // The stanza itself is not logged, as it can have private content.
                    Log.warn( "A listener threw an exception when told that an unacknowledged '{}' stanza with ID '{}' of session {} was dropped.", stanza.getElement().getName(), stanza.getID(), session, e );
                }
            }
        }
    }

    /**
     * Completes the resumption of the session on a new connection, which is attached to the session already, after the
     * peer resumed the stream with {@code <resumed/>}, and sends what the peer did not receive.
     *
     * The stanzas that 'h' acknowledges are removed. The stanzas that remain unacknowledged are sent again, in order,
     * and each is marked as sent again as it is sent: messages and presences get a delay stamp (XEP-0203) with the time
     * at which they were first sent, if they do not have one. A stanza is sent again at most once (ADR-009): a stanza that was
     * sent again before is not sent again, but returned to its sender as an error, or dropped, as when the session closes
     * without being resumed (see {@link #onClose(PacketRouter, JID)}). The stanzas that were queued while the connection
     * was broken are sent after that, in order, and are tracked as they are sent. Then queueing stops, and an
     * acknowledgement is requested, also when nothing was sent, so that the peer confirms that the resumed stream works
     * (see {@link #isAcknowledgedSinceResumption()}).
     *
     * This holds the lock of this instance until queueing stops. A stanza that is delivered to the session meanwhile is
     * queued, under the same lock, so it is sent after the queued stanzas, and no stanza is sent on the new connection
     * before the unacknowledged ones. When the connection closes while the unacknowledged stanzas are sent again, the
     * stanzas that were not sent again stay unacknowledged, without being marked as sent again. When it closes while the
     * queued stanzas are sent, the stanzas that were not sent stay queued, and queueing continues.
     *
     * When the maximum number of unacknowledged stanzas was exceeded while the session was detached, the stream is
     * closed instead, after which the session closes as one that cannot be resumed.
     *
     * When the stream was abandoned (see {@link #abandon()}) while the session was detached or being resumed, the new
     * connection is closed instead, under the lock that guards the abandonment, so that an abandoned stream never
     * carries on: nothing is sent on it, and the session closes as an abandoned one, which handles the stanzas that
     * 'h' does not acknowledge without routing any of them again.
     *
     * The caller validated 'h' (see {@link #validateOutboundAcknowledgement(long)}).
     *
     * @param serverAddress this server's bare-domain address, used to stamp delay information on stanzas sent again.
     * @param h the number of stanzas that the peer reports to have handled.
     */
    @Override
    public void onResume(JID serverAddress, long h)
    {
        final List<UnacknowledgedStanzaQueue.Entry> notSentAgain;
        synchronized ( this ) {
            acknowledgeOutboundStanzas( h );
            if ( hasExceededMaximumUnacknowledgedStanzas() ) {
                // OF-3434: as at the end that answers, the stream is closed under this lock, so that no stanza is sent on it without being tracked.
                closeForExceedingMaximum( getUnacknowledgedEntries().size() );
                return;
            }
            final Connection connection = session.getConnection();
            if ( abandoned ) {
                // Whoever abandoned the stream found the session without a connection to close, as it was being resumed.
                Log.debug( "Closing resumed session {}, as its stream was abandoned before it was resumed. Nothing is sent on it.", session );
                if ( connection != null ) {
                    connection.close();
                }
                return;
            }
            if ( !isEnabled() || connection == null ) {
                Log.debug( "Not sending stanzas on resumed session {}, as Stream Management is not enabled ({}) or it has no connection ({}).", session, isEnabled(), connection );
                return;
            }
            resumedWithoutAcknowledgement = true;

            notSentAgain = removeSentAgainAndRenumber();
            int sentAgain = 0;
            for ( final UnacknowledgedStanzaQueue.Entry entry : getUnacknowledgedEntries() ) {
                if ( connection.isClosed() ) {
                    // OF-2425: The stanzas that are not sent keep their number, and have not used their one retry (ADR-009).
                    break;
                }
                final Packet packet = entry.getPacket();
                if ( ( packet instanceof Message || packet instanceof Presence ) && packet.getExtension( "delay", "urn:xmpp:delay" ) == null ) {
                    final Element delayInformation = packet.getElement().addElement( "delay", "urn:xmpp:delay" );
                    delayInformation.addAttribute( "stamp", XMPPDateTimeFormat.format( entry.getTimestamp() ) );
                    delayInformation.addAttribute( "from", serverAddress.toBareJID() );
                }
                deliverOnResumedConnection( connection, packet );
                entry.markSentAgain();
                sentAgain++;
            }

            int sentQueued = 0;
            while ( !queuedStanzas.isEmpty() && !connection.isClosed() ) {
                final Packet packet = queuedStanzas.removeFirst();
                deliverOnResumedConnection( connection, packet );
                // OF-2425: Queued stanzas were never sent, so they are numbered now, after the ones that are sent again.
                sentStanza( packet, isRoutedAgain( packet ) );
                sentQueued++;
            }
            if ( queuedStanzas.isEmpty() ) {
                queueing = false;
            }
            Log.debug( "Resumed session {} (h: {}): sent again {} unacknowledged stanza(s), not sent again {} that were sent again before, sent {} queued stanza(s). Stanzas that remain unacknowledged without being sent again, and that remain queued, as the connection closed: {}, {}", session, h, sentAgain, notSentAgain.size(), sentQueued, getUnacknowledgedEntries().size() - sentAgain, queuedStanzas.size() );
            // OF-2425: Also when nothing was sent, so that an acknowledgement shows that the resumed stream works (see isAcknowledgedSinceResumption).
            requestOutboundAcknowledgement();
        }

        // OF-2425: Routed without holding the lock, as routing can deliver them to another session.
        if ( !notSentAgain.isEmpty() ) {
            final PacketRouter router = XMPPServer.getInstance().getPacketRouter();
            final List<Packet> dropped = new ArrayList<>();
            for ( final UnacknowledgedStanzaQueue.Entry entry : notSentAgain ) {
                final Packet packet = entry.getPacket();
                try {
                    final Packet error = createErrorResponse( packet, serverAddress );
                    Log.trace( "Not sending unacknowledged '{}' stanza of type '{}' with ID '{}' of resumed session {} again, as it was sent again before. Returning it to its sender as an error: {}", packet.getElement().getName(), packet.getElement().attributeValue( "type" ), packet.getID(), session, error != null );
                    if ( error != null ) {
                        router.route( error );
                    } else {
                        dropped.add( packet );
                    }
                } catch ( Exception e ) {
                    // The stanza itself is not logged, as it can have private content.
                    Log.warn( "Unable to return an unacknowledged '{}' stanza of type '{}' with ID '{}', of resumed session {}, to its sender.", packet.getElement().getName(), packet.getElement().attributeValue( "type" ), packet.getID(), session, e );
                }
            }
            tellOfDropped( dropped );
        }
    }

    /**
     * Returns the domain pair of a stanza: the domain of its sender and the domain of its recipient.
     *
     * @param packet The stanza.
     * @return the domain pair, or null when the stanza is not addressed.
     */
    @Nullable
    private static DomainPair pairOf(@Nonnull final Packet packet)
    {
        final JID from = packet.getFrom();
        final JID to = packet.getTo();
        return from == null || to == null ? null : new DomainPair( from.getDomain(), to.getDomain() );
    }

    /**
     * Delivers a stanza on the connection of a resumed session.
     *
     * @param connection The connection.
     * @param packet The stanza.
     */
    private void deliverOnResumedConnection(@Nonnull final Connection connection, @Nonnull final Packet packet)
    {
        try {
            connection.deliver( packet );
        } catch ( UnauthorizedException e ) {
            Log.warn( "Unable to deliver a '{}' stanza of type '{}' with ID '{}' on the connection of resumed session {}.", packet.getElement().getName(), packet.getElement().attributeValue( "type" ), packet.getID(), session, e );
        }
    }
}
