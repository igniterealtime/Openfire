/*
 * Copyright (C) 2020-2026 Ignite Realtime Foundation. All rights reserved.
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
package org.jivesoftware.openfire.muc.spi;

import org.dom4j.Element;
import org.dom4j.QName;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.*;
import org.jivesoftware.util.SystemProperty;
import org.jivesoftware.util.XMPPDateTimeFormat;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.*;

import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.io.Serializable;
import java.text.ParseException;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.Lock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.function.Supplier;

// TODO: monitor health of s2s connection, somehow?
public class FMUCHandler
{
    private static final Logger Log = LoggerFactory.getLogger( FMUCHandler.class );

    public static final SystemProperty<Boolean> FMUC_ENABLED = SystemProperty.Builder.ofType(Boolean.class)
        .setKey("xmpp.muc.room.fmuc.enabled")
        .setDynamic(true)
        .setDefaultValue(false)
        .addListener( isEnabled -> XMPPServer.getInstance().getMultiUserChatManager().getMultiUserChatServices().forEach(
            service -> service.getAllRoomNames().forEach(
                name -> {
                    final Lock lock = service.getChatRoomLock(name);
                    lock.lock();
                    try {
                        final MUCRoom room = service.getChatRoom(name);
                        room.getFmucHandler().applyConfigurationChanges();

                        // Ensure that other cluster nodes see the changes applied above.
                        service.syncChatRoom(room);
                    } finally {
                        lock.unlock();
                    }
                }
            )
        ))
        .build();

    /**
     * Qualified name of the element that denotes FMUC functionality, as specified by XEP-0289.
     */
    public static final QName FMUC = FMUCStanzas.FMUC;

    /**
     * Sends stanzas through the packet router of the server.
     */
    private static final FMUCOutbox ROUTER_OUTBOX = stanza -> XMPPServer.getInstance().getPacketRouter().route(stanza);

    /**
     * The room for which this handler operates.
     */
    private final FMUCRoom room;

    /**
     * Sends stanzas to other FMUC nodes.
     */
    private final FMUCOutbox outbox;

    /**
     * The source of the current time.
     */
    private final Clock clock;

    /**
     * The source of the durations and limits that govern federations.
     */
    private final Supplier<FMUCSettings> settings;

    /**
     * Runs the task that sends queued stanzas.
     */
    private final Executor executor;

    /**
     * Everything that FMUC remembers for the room.
     */
    private final FMUCState state = new FMUCState();

    /**
     * Whether it has been logged that the room does not federate because its stored outbound mode is primary-replica.
     */
    private boolean primaryReplicaLogged;

    public FMUCHandler(@Nonnull MUCRoom chatroom) {
        this.room = new MUCRoomFMUCAdapter(chatroom);
        this.outbox = ROUTER_OUTBOX;
        this.clock = Clock.systemUTC();
        this.settings = FMUCSettings::defaults;
        this.executor = Runnable::run;
    }

    /**
     * Creates a handler that operates on an abstraction of a room, sends through the given outbox and reads the given
     * clock, which allows it to be used without a running server.
     *
     * @param room what the handler needs from the room for which it operates.
     * @param outbox sends stanzas to other FMUC nodes.
     * @param clock the source of the current time.
     * @param settings the source of the durations and limits that govern federations.
     * @param executor runs the task that sends queued stanzas.
     */
    FMUCHandler(@Nonnull FMUCRoom room, @Nonnull FMUCOutbox outbox, @Nonnull Clock clock, @Nonnull Supplier<FMUCSettings> settings, @Nonnull Executor executor) {
        this.room = room;
        this.outbox = outbox;
        this.clock = clock;
        this.settings = settings;
        this.executor = executor;
    }

    /**
     * Acts on every deadline of the federations of the room that has passed. To be invoked periodically, while
     * holding the lock of the room.
     *
     * @param now the current time.
     */
    void tick(@Nonnull Instant now) {
        throw new UnsupportedOperationException("Not implemented yet.");
    }

    /**
     * Processes an error stanza that was returned by, or on behalf of, a room with which the local room is federated
     * or federating.
     *
     * @param stanza the error stanza.
     */
    void processPeerError(@Nonnull Packet stanza) {
        throw new UnsupportedOperationException("Not implemented yet.");
    }

    /**
     * Processes the answer to a probe that the local room sent to a room with which it is federated.
     *
     * @param answer the answer (a result or an error).
     */
    void processProbeAnswer(@Nonnull IQ answer) {
        throw new UnsupportedOperationException("Not implemented yet.");
    }

    /**
     * Informs the handler that a ping addressed to the local room was received from the bare address of another room.
     *
     * @param from the address that sent the ping.
     */
    void probeReceived(@Nonnull JID from) {
        throw new UnsupportedOperationException("Not implemented yet.");
    }

    /**
     * Returns the federation in which the local room is the joining node.
     *
     * @return the outbound federation, or null when there is none.
     */
    @Nullable
    FMUCFederation getOutboundFederation() {
        return state.getOutbound();
    }

    /**
     * Returns the federations in which the local room is the joined node.
     *
     * @return an unmodifiable view of the inbound federations.
     */
    @Nonnull
    Collection<FMUCFederation> getInboundFederations() {
        return state.getInbound();
    }

    /**
     * Starts federation, which will cause a federation attempt with the outbound ('joined') node, if one is configured,
     * and there currently are occupants in the room.
     */
    public synchronized void startOutbound()
    {
        Log.debug( "(room: '{}'): FMUC outbound federation is being started...", room.getJID() );

        final Collection<MUCOccupant> occupants = room.getOccupants();
        if ( occupants.isEmpty() ) {
            Log.trace("(room: '{}'): No occupants in the room. No need to initiate an FMUC join.", room.getJID());
        } else {
            Log.trace("(room: '{}'): {} occupant(s) in the room. Initiating an FMUC join for each of them.", room.getJID(), occupants.size());
            for ( final MUCOccupant occupant : occupants ) {
                try {
                    Log.trace("(room: '{}'): Making occupant '{}' join the FMUC room.", room.getJID(), occupant.getUserAddress());
                    join( occupant, false, true );
                } catch ( Exception e ) {
                    Log.trace("(room: '{}'): An exception occurred while making occupant '{}' join the FMUC room.", room.getJID(), occupant.getUserAddress(), e);
                }
            }
        }
        Log.debug( "(room: '{}'): Finished starting FMUC outbound federation.", room.getJID() );
    }

    /**
     * Stops federation, which will cause any joined and joining nodes to be disconnected.
     */
    public synchronized void stop()
    {
        Log.debug( "(room: '{}'): FMUC federation is being stopped...", room.getJID() );

        // Keep track of all occupants that are becoming unavailable due to them having joined on remote nodes.
        final Set<JID> removedRemoteOccupants = new HashSet<>();

        final Set<JID> removedOccupantsInbound = doStopInbound();
        final Set<JID> removedOccupantsOutbound = doStopOutbound();
        removedRemoteOccupants.addAll( removedOccupantsInbound );
        removedRemoteOccupants.addAll( removedOccupantsOutbound );

        Log.trace( "(room: '{}'): Done disconnecting inbound and outbound nodes from the node set. Now removing all their ({}) occupants from the room.", room.getJID(), removedRemoteOccupants.size() );
        makeRemoteOccupantLeaveRoom( removedRemoteOccupants );

        state.isStarted = false;
        Log.debug( "(room: '{}'): Finished stopping FMUC federation.", room.getJID() );
    }

    /**
     * Stops inbound federation, which will cause existing federation with all of the inbound ('joining') nodes, if any
     * are established, to be teared down.
     */
    public synchronized void stopInbound() {
        final Set<JID> removedOccupants = doStopInbound();

        Log.trace( "(room: '{}'): Removing all ({}) occupants from the room for remote inbound node(s) that we just disconnected from.", room.getJID(), removedOccupants.size() );
        makeRemoteOccupantLeaveRoom( removedOccupants );

        Log.debug( "(room: '{}'): Finished stopping inbound FMUC federation.", room.getJID() );
    }

    /**
     * Stops inbound federation, which will cause existing federation with one specific inbound ('joining') nodes to be
     * teared down.
     *
     * @param peer the address of the remote node (must be a bare JID).
     */
    public synchronized void stopInbound( @Nonnull JID peer )
    {
        if ( !peer.asBareJID().equals(peer) ) {
            throw new IllegalArgumentException( "Expected argument 'peer' to be a bare JID, but it was not: " + peer );
        }

        final Set<JID> removedOccupants = doStopInbound( peer );

        Log.trace( "(room: '{}'): Removing all ({}) occupants from the room for remote inbound node '{}' that we just disconnected from.", room.getJID(), removedOccupants.size(), peer );
        makeRemoteOccupantLeaveRoom( removedOccupants );

        Log.debug( "(room: '{}'): Finished stopping inbound FMUC federation.", room.getJID() );
    }

    /**
     * The workhorse implementation of stopping inbound federation, that returns a list of JIDs representing the
     * occupants from the remote, joining nodes that are no longer in the room as a result of stopping the federation. For
     * these occupants, a presence stanza should be shared with the remainder of the occupants. It is desirable to send
     * these stanzas only after all any other nodes that are to be disconnected have been disconnected (to prevent
     * sharing updates with other remote nodes that we might also be disconnecting from. This method does
     * therefor not send these stanzas. Instead, it returns the addresses that should be send stanzas. This allows
     * callers to aggregate addresses, and send the stanzas in one iteration.
     *
     * The implementation in this method will inform the remote, joining node that they left the local, joined node by
     * sending it a 'left' message.
     *
     * @return The JIDs of occupants on the remote, joining node that are no longer in the room.
     */
    private synchronized Set<JID> doStopInbound() {
        return doStopInbound( null );
    }

    /**
     * Identical to {@link #doStopInbound()} but used to disconnect just one node, instead of all of them.
     *
     * When null is passed as an argument, all inbound nodes are disconnected (equivalent to a call to {@link #doStopInbound()}).
     *
     * @param peer the address of the remote node (must be a bare JID), or null to remove all nodes.
     * @return The JIDs of occupants on the remote, joining node that are no longer in the room.
     * @see #doStopInbound()
     */
    private synchronized Set<JID> doStopInbound( @Nullable JID peer ) {
        if ( peer != null && !peer.asBareJID().equals(peer) ) {
            throw new IllegalArgumentException( "Expected argument 'peer' to be null or a bare JID, but it was not: " + peer );
        }

        final Set<JID> result = new HashSet<>();
        if ( state.inboundJoins.isEmpty() ) {
            Log.trace( "(room: '{}'): No remote MUC joining us. No need to inform joining nodes that they have now left.", room.getJID() );
        } else {
            final Iterator<Map.Entry<JID, InboundJoin>> iterator = state.inboundJoins.entrySet().iterator();
            while ( iterator.hasNext() )
            {
                final InboundJoin inboundJoin = iterator.next().getValue();
                if ( peer != null && !inboundJoin.getPeer().equals( peer )) {
                    // This is not the peer you're looking for.
                    continue;
                }
                iterator.remove(); // Remove inboundJoin so that it's no longer send stanzas, and incoming stanzas are being treated as if from an unconnected entity.

                result.addAll( inboundJoin.occupants );

                try
                {
                    Log.trace("(room: '{}'): Informing joining node '{}' that it is leaving the FMUC node set.", room.getJID(), inboundJoin.getPeer());
                    final Presence left = FMUCStanzas.left(room.getJID(), inboundJoin.getPeer(), false);
                    outbox.send(left);
                }
                catch ( Exception e )
                {
                    Log.warn("(room: '{}'): An exception occurred while informing joining node '{}' that it is leaving the FMUC node set.", room.getJID(), inboundJoin.getPeer(), e);
                }
            }
        }
        return result;
    }

    /**
     * Stops outbound federation, which will cause existing federation with the outbound ('joined') node, if one is
     * established, to be teared down.
     */
    public synchronized void stopOutbound()
    {
        final Set<JID> removedOccupants = doStopOutbound();

        Log.trace("(room: '{}'): Removing all ({}) occupants from the room for remote outbound node that we just disconnected from.", room.getJID(), removedOccupants.size());
        makeRemoteOccupantLeaveRoom( removedOccupants );

        Log.debug( "(room: '{}'): Finished stopping outbound FMUC federation.", room.getJID() );
    }

    /**
     * The workhorse implementation of stopping outbound federation, that returns a list of JIDs representing the
     * occupants from the remote, joined node that are no longer in the room as a result of stopping the federation. For
     * these occupants, a presence stanza should be shared with the remainder of the occupants. It is desirable to send
     * these stanzas only after all any other nodes that are to be disconnected have been disconnected (to prevent
     * sharing updates with other remote nodes that we might also be disconnecting from. This method does
     * therefor not send these stanzas. Instead, it returns the addresses that should be send stanzas. This allows
     * callers to aggregate addresses, and send the stanzas in one iteration.
     *
     * The implementation in this method will inform the remote, joined node that the local, joining node has left, by
     * sending it presence stanzas for all occupants that the local, joining node has contributed to the FMUC set. After
     * the remote, joined, node has received the last stanza, it should conclude that the local, joining node has left
     * (it should respond with a 'left' message, although this implementation does not depend on that).
     *
     * @return The JIDs of occupants on the remote, joined node that are no longer in the room.
     */
    private synchronized Set<JID> doStopOutbound()
    {
        Log.debug("(room: '{}'): Stopping federation with remote node that we joined (if any).", room.getJID());
        final Set<JID> result = new HashSet<>();

        if ( state.outboundJoinProgress == null ) {
            Log.trace("(room: '{}'): We are not in progress of joining a remote node. No need to abort such an effort.", room.getJID());
        } else {
            Log.trace("(room: '{}'): Aborting the ongoing effort of joining remote node '{}'.", room.getJID(), state.outboundJoinProgress.getPeer());
            abortOutboundJoinProgress();
        }

        if ( state.outboundJoin == null) {
            Log.trace("(room: '{}'): We did not join a remote node. No need to inform one that we have left.", room.getJID());
        } else {
            Log.trace("(room: '{}'): Informing joined node '{}' that we are leaving the FMUC node set.", room.getJID(), state.outboundJoin.getPeer());

            // Remove outboundJoin so that it's no longer send stanzas, and incoming stanzas are being treated as if from an unconnected entity.
            // We'll need to store some state to be able to process things later though.
            final JID peer = state.outboundJoin.getPeer();
            final Set<JID> theirOccupants = state.outboundJoin.occupants;

            state.outboundJoin = null;

            result.addAll( theirOccupants );

            // Find all the occupants that the local node contributed to the FMUC set (those are the occupants that are
            // not joined through the remote, joined node). Note that these can include occupants that are on other nodes!
            final Set<MUCOccupant> occupantsToLeave = new HashSet<>( room.getOccupants() );
            occupantsToLeave.removeIf(occupant -> occupant.getReportedFmucAddress() != null && theirOccupants.contains( occupant.getReportedFmucAddress() ));
            Log.trace("(room: '{}'): Identified {} occupants that the local node contributed to the FMUC set.", room.getJID(), occupantsToLeave.size());

            // Inform the remote, joined node that these are now all gone.
            for ( final MUCOccupant occupantToLeave : occupantsToLeave ) {
                try
                {
                    Log.trace("(room: '{}'): Informing joined node '{}' that occupant '{}' left the MUC.", room.getJID(), peer, occupantToLeave.getUserAddress());

                    final Presence enriched = FMUCStanzas.generateLeaveStanza(occupantToLeave, peer);

                    outbox.send(enriched);
                } catch ( Exception e ) {
                    Log.warn("(room: '{}'): An exception occurred while informing joined node '{}' that occupant '{}' left the MUC.", room.getJID(), peer, occupantToLeave.getUserAddress(), e);
                }
            }
        }

        Log.trace("(room: '{}'): Finished stopping federation with remote node that we joined (if any).", room.getJID());
        return result;
    }

    /**
     * Reads configuration from the room instance that is being services by this handler, and applies relevant changes.
     */
    public synchronized void applyConfigurationChanges()
    {
        if ( state.isStarted != (room.isFederationEnabled() && FMUC_ENABLED.getValue()) ) {
            Log.debug( "(room: '{}'): Changing availability of FMUC functionality to {}.", room.getJID(), (room.isFederationEnabled() && FMUC_ENABLED.getValue()) );
            if ((room.isFederationEnabled() && FMUC_ENABLED.getValue())) {
                startOutbound();
            } else {
                stop();
                return;
            }
        }

        final OutboundJoinConfiguration desiredConfig;
        if ( room.getOutboundPeer() != null && room.getOutboundMode() == FMUCMode.MasterSlave ) {
            // Primary-replica mode is not offered: a room whose stored mode is primary-replica does not federate (R5).
            logPrimaryReplicaOnce();
            desiredConfig = null;
        } else if ( room.getOutboundPeer() != null ) {
            desiredConfig = new OutboundJoinConfiguration( room.getOutboundPeer(), room.getOutboundMode() );
        } else {
            desiredConfig = null;
        }
        Log.debug("(room: '{}'): Changing outbound join configuration. Existing: {}, New: {}", room.getJID(), state.outboundJoinConfiguration, desiredConfig );

        if ( state.outboundJoinProgress != null ) {
            if (desiredConfig == null) {
                Log.trace( "(room: '{}'): Had, but now no longer has, outbound join configuration. Aborting ongoing federation attempt...", room.getJID() );
                abortOutboundJoinProgress();
            } else if ( state.outboundJoinProgress.getPeer().equals( desiredConfig.getPeer() ) ) {
                Log.trace( "(room: '{}'): New configuration matches peer that ongoing federation attempt is made with. Allowing attempt to continue.", room.getJID() );
            } else {
                Log.trace( "(room: '{}'): New configuration targets a different peer that ongoing federation attempt is made with. Aborting attempt.", room.getJID() );
                abortOutboundJoinProgress();
            }
        }

        if ( state.outboundJoinConfiguration == null && desiredConfig != null ) {
            Log.trace( "(room: '{}'): Did not, but now has, outbound join configuration. Starting federation...", room.getJID() );
            state.outboundJoinConfiguration = desiredConfig;
            startOutbound();
        } else if ( state.outboundJoinConfiguration != null && desiredConfig == null ) {
            Log.trace( "(room: '{}'): Had, but now no longer has, outbound join configuration. Stopping federation...", room.getJID() );
            state.outboundJoinConfiguration = desiredConfig;
            stopOutbound();
        } else if ( state.outboundJoinConfiguration != null && desiredConfig != null ) {
            if ( state.outboundJoin == null ) {
                if ( state.outboundJoinConfiguration.equals(desiredConfig ) ) {
                    // no change
                } else {
                    Log.trace( "(room: '{}'): Applying new configuration.", room.getJID() );
                    state.outboundJoinConfiguration = desiredConfig;
                    startOutbound();
                }
            } else {
                if ( state.outboundJoin.getConfiguration().equals( desiredConfig ) ) {
                    Log.trace( "(room: '{}'): New configuration matches configuration of established federation. Not applying any change.", room.getJID() );
                } else {
                    Log.trace( "(room: '{}'): Already had outbound join configuration, now got a different config. Restarting federation...", room.getJID() );
                    stopOutbound();
                    state.outboundJoinConfiguration = desiredConfig;
                    startOutbound();
                }
            }
        }
        state.isStarted = true;
    }

    /**
     * Logs, once for the life of this handler, that the room does not federate because its stored outbound mode is
     * primary-replica, which is not offered.
     */
    private void logPrimaryReplicaOnce()
    {
        if ( !primaryReplicaLogged ) {
            primaryReplicaLogged = true;
            Log.warn( "(room: '{}'): The room is configured to join '{}' in primary-replica mode, which is not supported. The room does not federate until its outbound mode is changed to primary-primary.", room.getJID(), room.getOutboundPeer() );
        }
    }

    /**
     * Propagates a stanza to the FMUC set, if FMUC is active for this room.
     *
     * Note that when a master-slave mode is active, we need to wait for an echo back, before the message can be
     * broadcasted locally. This method will return a CompletableFuture object that is completed as soon as processing
     * can continue. This doesn't necessarily mean that processing/propagating has been completed (eg: when the FMUC
     * is configured to use master-master mode, a completed Future instance will be returned.
     *
     * When FMUC is not active, this method will return a completed Future instance.
     *
     * @param stanza the stanza to be propagated through FMUC.
     * @param sender the occupant data of the sender that is the original author of the stanza.
     * @return A future object that completes when the stanza can be propagated locally.
     */
    public synchronized CompletableFuture<?> propagate( @Nonnull Packet stanza, @Nonnull MUCOccupant sender )
    {
        if ( !(room.isFederationEnabled() && FMUC_ENABLED.getValue()) ) {
            Log.debug( "(room: '{}'): FMUC disabled, skipping FMUC propagation.", room.getJID() );
            return CompletableFuture.completedFuture(null);
        }

        Log.debug( "(room: '{}'): A stanza (type: {}, from: {}) is to be propagated in the FMUC node set.", room.getJID(), stanza.getClass().getSimpleName(), stanza.getFrom() );

        /* TODO this implementation currently is blocking, and synchronous: inbound propagation only occurs after outbound
                propagation has been started. Is this needed? What should happen if outbound propagation fails? When the
                mode used is master/slave, then it is reasonable to assume that a failed outbound propagation makes the
                message propagation fail completely (and thus should not be propagated to the inbound nodes or locally?
        */
        // propagate to joined FMUC node (conditionally blocks, depending on FMUC mode that's in effect).
        final CompletableFuture<?> propagateToOutbound = propagateOutbound( stanza, sender );

        // propagate to all joining FMUC nodes (need never block).
        final CompletableFuture<?> propagateToInbound = propagateInbound( stanza, sender );

        // Return a Future that completes when all of the Futures constructed above complete.
        return CompletableFuture.allOf( propagateToOutbound, propagateToInbound );
    }

    /**
     * Makes a user in our XMPP domain join the FMUC room.
     *
     * The join event is propagated to all nodes in the FMUC set that the room is part of.
     *
     * When 'outbound' federation is desired, but has not yet been established (when this is the first user to join the
     * room), federation is initiated.
     *
     * Depending on the configuration and state of the FMUC set, the join operation is considered 'blocking'. In case of
     * a FMUC based on master-slave mode, for example, the operation cannot continue until the remote FMUC node has
     * echo'd back the join. To accommodate this behavior, this method will return a Future instance. The Future will
     * immediately be marked as 'done' when the operation need not have 'blocking' behavior. Note that in such cases,
     * the Future being 'done' does explicitly <em>not</em> indicate that the remote FMUC node has received, processed
     * and/or accepted the event.
     *
     * If the local room is not configured to federate with another room, an invocation of this method will do nothing.
     *
     * @param occupantData The occupant data in which the user is joining the room.
     * @return A future object that completes when the stanza can be propagated locally.
     */
    public synchronized Future<?> join( @Nonnull MUCOccupant occupantData )
    {
        return join( occupantData, true, true );
    }

    protected synchronized Future<?> join(@Nonnull MUCOccupant occupantData, final boolean includeInbound, final boolean includeOutbound )
    {
        if ( !(room.isFederationEnabled() && FMUC_ENABLED.getValue()) ) {
            Log.debug( "(room: '{}'): FMUC disabled, skipping FMUC join.", room.getJID() );
            return CompletableFuture.completedFuture(null);
        }

        Log.debug( "(room: '{}'): user '{}' (as '{}') attempts to join.", room.getJID(), occupantData.getUserAddress(), occupantData.getOccupantJID() );

        final CompletableFuture<?> propagateToOutbound;
        if ( !includeOutbound ) {
            Log.trace( "(room: '{}'): skip propagating to outbound, as instructed.", room.getJID() );
            propagateToOutbound = CompletableFuture.completedFuture(null);
        } else {
            // Do we need to initiate a new outbound federation (are we configured to have an outbound federation, but has one not been started yet?
            if ( state.outboundJoinConfiguration != null) {
                if ( state.outboundJoin == null ) {
                    if ( state.outboundJoinProgress == null ) {
                        Log.trace("(room: '{}'): FMUC configuration contains configuration for a remote MUC that needs to be joined: {}", room.getJID(), state.outboundJoinConfiguration.getPeer() );
                        // When a new federation is established, there's no need to explicitly propagate the join too - that's implicitly done as part of the initialization of the new federation.
                        propagateToOutbound = initiateFederationOutbound( occupantData );
                    } else {
                        Log.debug("(room: '{}'): Received a FMUC 'join' request for a remote MUC that we're already in process of joining: {}", room.getJID(), state.outboundJoinConfiguration.getPeer() );
                        return state.outboundJoinProgress.addToQueue( generateJoinStanza( occupantData ), occupantData ); // queue a new join stanza to be sent after the ongoing join completes.
                    }
                }
                else
                {
                    // TODO Doesn't this imply some kind of problem - why would we be joining a MUC that we've already joined?
                    Log.warn("(room: '{}'): FMUC configuration contains configuration for a remote MUC: {}. Federation with this MUC has already been established.", room.getJID(), state.outboundJoin.getPeer() );
                    // propagate to existing the existing joined FMUC node (be blocking if master/slave mode!)
                    propagateToOutbound = propagateOutbound( generateJoinStanza( occupantData ), occupantData );
                }
            } else {
                // Nothing to do!
                Log.trace( "(room: '{}'): FMUC configuration does not contain a remote MUC that needs to be joined.", room.getJID() );
                propagateToOutbound = CompletableFuture.completedFuture(null);
            }
        }

        /* TODO this implementation currently is blocking, and synchronous: inbound propagation only occurs after outbound
                propagation has been started. Is this needed? What should happen if outbound propagation fails? When the
                mode used is master/slave, then it is reasonable to assume that a failed outbound join makes the join fail
                (and thus should not be propagated to the inbound nodes. */

        // propagate to all joining FMUC nodes (need never block).
        final CompletableFuture<?> propagateToInbound;
        if ( !includeInbound ) {
            Log.trace( "(room: '{}'): skip propagating to inbound, as instructed.", room.getJID() );
            propagateToInbound = CompletableFuture.completedFuture(null);
        } else {
            propagateToInbound = propagateInbound( generateJoinStanza( occupantData ), occupantData );
        }

        // Return a Future that completes when all of the Futures constructed above complete.
        return CompletableFuture.allOf( propagateToOutbound, propagateToInbound );
    }

    /**
     * Attempt to establish a federation with a remote MUC room. In this relation 'our' room will take the role of
     * 'joining FMUC node'.
     *
     * @param occupantData Occupant that joined the room, triggering the federation to be initiated.
     * @return A future object that completes when the join can be propagated locally.
     */
    private CompletableFuture<?> initiateFederationOutbound( @Nonnull MUCOccupant occupantData )
    {
        Log.debug("(room: '{}'): Attempting to establish federation by joining '{}', triggered by user '{}' (as '{}').", room.getJID(), state.outboundJoinConfiguration.getPeer(), occupantData.getUserAddress(), occupantData.getOccupantJID() );

        final Presence joinStanza = enrichWithFMUCElement( generateJoinStanza( occupantData ), occupantData );
        joinStanza.setFrom( new JID(room.getName(), room.getServiceDomain(), occupantData.getNickname() ) );
        joinStanza.setTo( new JID(state.outboundJoinConfiguration.getPeer().getNode(), state.outboundJoinConfiguration.getPeer().getDomain(), occupantData.getNickname() ) );

        Log.trace("(room: '{}'): Registering a callback to be used when the federation request to '{}' has completed.", room.getJID(), state.outboundJoinConfiguration.getPeer() );
        // A local join never waits for the federation.
        final CompletableFuture<List<Packet>> result = new CompletableFuture<>();
        result.complete( null );

        state.outboundJoinProgress = new OutboundJoinProgress(state.outboundJoinConfiguration.getPeer(), result );

        Log.trace( "(room: '{}'): Sending FMUC join request: {}", room.getJID(), joinStanza.toXML() );
        outbox.send(joinStanza);

        return result;
    }

    /**
     * Sends a stanza to the joined FMUC node, when the local node has established such an outbound join.
     *
     * Note that when a master-slave mode is active, we need to wait for an echo back, before the message can be
     * broadcasted locally. This method will return a CompletableFuture object that is completed as soon as processing
     * can continue. This doesn't necessarily mean that processing/propagating has been completed (eg: when the FMUC
     * is configured to use master-master mode, a completed Future instance will be returned.
     *
     * @param stanza The stanza to be sent.
     * @param sender Representation of the sender of the stanza.
     * @return A future object that completes when the stanza can be propagated locally.
     */
    private CompletableFuture<?> propagateOutbound( @Nonnull Packet stanza, @Nonnull MUCOccupant sender )
    {
        Log.trace("(room: '{}'): Propagate outbound, stanza: {}, sender: {}", room.getJID(), stanza, sender);

        if ( state.outboundJoin == null )
        {
            if ( state.outboundJoinProgress != null ) {
                Log.trace("(room: '{}'): Remote MUC joining in progress. Queuing outbound propagation until after the join has been established.", room.getJID());
                return state.outboundJoinProgress.addToQueue( stanza, sender );
            }
            else
            {
                Log.trace("(room: '{}'): No remote MUC joined. No need to propagate outbound.", room.getJID());
                return CompletableFuture.completedFuture(null);
            }
        }

        if ( !state.outboundJoin.wantsStanzasSentBy( sender ) ) {
            Log.trace("(room: '{}'): Skipping outbound propagation to peer '{}', as this peer needs not be sent stanzas sent by '{}' (potentially because it's a master-master mode joined FMUC and the sender originates on that node).", room.getJID(), state.outboundJoin.getPeer(), sender );
            return CompletableFuture.completedFuture(null);
        }

        final CompletableFuture<?> result = new CompletableFuture<>();
        doPropagateOutbound( stanza, sender, result );

        return result;
    }

    private void doPropagateOutbound(@Nonnull Packet stanza, @Nonnull MUCOccupant sender, @Nonnull CompletableFuture<?> result )
    {
        Log.debug("(room: '{}'): Propagating a stanza (type '{}') from user '{}' (as '{}') to the joined FMUC node {}.", room.getJID(), stanza.getClass().getSimpleName(), sender.getUserAddress(), sender.getOccupantJID(), state.outboundJoin.getPeer() );

        final Packet enriched = enrichWithFMUCElement( stanza, sender );
        enriched.setFrom( new JID(room.getName(), room.getServiceDomain(), sender.getNickname() ) );
        enriched.setTo( new JID(state.outboundJoin.getPeer().getNode(), state.outboundJoin.getPeer().getDomain(), sender.getNickname() ) );

        // Nothing waits for an echo: the stanza is distributed locally at once.
        result.complete( null );

        // Send the outbound stanza.
        outbox.send( enriched );
    }

    /**
     * Sends a stanza to all joined FMUC node, when the local node has accepted such inbound joins from remote peers.
     *
     * Optionally, the address if one particular peer can be provided to avoid propagation of the stanza to that
     * particular node. This is to be used to prevent 'echos back' to the originating FMUC node, when appropriate.
     *
     * @param stanza The stanza to be sent.
     * @param sender Representation of the sender of the stanza.
     * @return A future object that completes when the stanza can be propagated locally.
     */
    private CompletableFuture<?> propagateInbound( @Nonnull Packet stanza, @Nonnull MUCOccupant sender )
    {
        Log.trace("(room: '{}'): Propagate inbound, stanza: {}, sender: {}", room.getJID(), stanza, sender);
        if ( state.inboundJoins.isEmpty() )
        {
            Log.trace("(room: '{}'): No remote MUC joining us. No need to propagate inbound.", room.getJID());
            return CompletableFuture.completedFuture(null);
        }

        Log.trace( "(room: '{}'): Propagating a stanza (type '{}') from user '{}' (as '{}') to the all {} joining FMUC nodes.", room.getJID(), stanza.getClass().getSimpleName(), sender.getUserAddress(), sender.getOccupantJID(), state.inboundJoins.size() );

        for( final InboundJoin inboundJoin : state.inboundJoins.values() )
        {
            if ( !inboundJoin.wantsStanzasSentBy( sender ) ) {
                Log.trace("(room: '{}'): Skipping inbound propagation to peer '{}', as this peer needs not be sent stanzas sent by '{}' (potentially because it's a master-slave mode joined FMUC and the sender originates on that node).", room.getJID(), inboundJoin.getPeer(), sender );
                continue;
            }

            Log.trace( "(room: '{}'): Propagating a stanza (type '{}') from user '{}' (as '{}') to the joining FMUC node '{}'", room.getJID(), stanza.getClass().getSimpleName(), sender.getUserAddress(), sender.getOccupantJID(), inboundJoin.getPeer() );
            final Packet enriched = enrichWithFMUCElement( stanza, sender );
            enriched.setFrom( sender.getOccupantJID() );
            enriched.setTo( inboundJoin.getPeer() );
            outbox.send( enriched );
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Adds an FMUC child element to the stanza, if such an element does not yet exist.
     *
     * This method provides the functionally opposite implementation of {@link #createCopyWithoutFMUC(Packet)}.
     *
     * @param stanza The stanza to which an FMUC child element is to be added.
     * @param sender Representation of the originator of the stanza.
     * @param <S> Type of stanza
     * @return A copy of the stanza, with an added FMUC child element.
     */
    private static <S extends Packet> S enrichWithFMUCElement( @Nonnull S stanza, @Nonnull MUCOccupant sender )
    {
        return FMUCStanzas.enrichWithFMUCElement( stanza, sender );
    }

    /**
     * Adds an FMUC child element to the stanza, if such an element does not yet exist.
     *
     * This method provides the functionally opposite implementation of {@link #createCopyWithoutFMUC(Packet)}.
     *
     * @param stanza The stanza to which an FMUC child element is to be added.
     * @param sender Representation of the originator of the stanza.
     * @param <S> Type of stanza
     * @return A copy of the stanza, with an added FMUC child element.
     */
    private static <S extends Packet> S enrichWithFMUCElement( @Nonnull S stanza, @Nonnull JID sender )
    {
        return FMUCStanzas.enrichWithFMUCElement( stanza, sender );
    }

    /**
     * Removes FMUC child elements from the stanza, if such an element exists.
     *
     * This method provides the functionally opposite implementation of {@link #enrichWithFMUCElement(Packet, MUCOccupant)}.
     *
     * @param stanza The stanza from which an FMUC child element is to be removed.
     * @param <S> Type of stanza
     * @return A copy of the stanza, without FMUC child element.
     */
    public static <S extends Packet> S createCopyWithoutFMUC( S stanza )
    {
        return FMUCStanzas.strip( stanza );
    }

    /**
     * Creates a stanza that represents a room 'join' in a MUC room.
     *
     * @param occupantData Representation of the (local) user that caused the join to be initiated.
     */
    // TODO this does not have any FMUC specifics. Must this exist in this class?
    private Presence generateJoinStanza( @Nonnull MUCOccupant occupantData )
    {
        Log.debug( "(room: '{}'): Generating a stanza that represents the joining of local user '{}' (as '{}').", room.getJID(), occupantData.getUserAddress(), occupantData.getOccupantJID() );
        return FMUCStanzas.generateJoinStanza( occupantData, !room.isSemiAnonymous() );
    }

    public synchronized void process( @Nonnull final Packet stanza )
    {
        if ( !(room.isFederationEnabled() && FMUC_ENABLED.getValue()) ) {
            Log.debug( "(room: '{}'): FMUC disabled, skipping processing of stanza: {}", room.getJID(), stanza.toXML() );
            if ( stanza instanceof IQ && ((IQ) stanza).isRequest() ) {
                final IQ errorResult = FMUCStanzas.serviceUnavailable( (IQ) stanza);
                outbox.send( errorResult );
            }
            return;
        }

        Log.trace( "(room: '{}'): Processing stanza from '{}': {}", room.getJID(), stanza.getFrom(), stanza.toXML() );
        final JID remoteMUC = stanza.getFrom().asBareJID();

        if ( stanza.getElement().element(FMUC) == null ) {
            throw new IllegalArgumentException( "Unable to process stanza that does not have FMUC data: " + stanza.toXML() );
        }

        if ( remoteMUC.getNode() == null ) {
            throw new IllegalArgumentException( "Unable to process stanza that did not originate from a MUC room (the 'from' address has no node-part):" + stanza.toXML() );
        }

        if ( state.outboundJoinProgress != null && state.outboundJoinProgress.getPeer().equals( remoteMUC ) && !state.outboundJoinProgress.isJoinComplete() )
        {
            Log.trace("(room: '{}'): Received stanza from '{}' that is identified as outbound FMUC node for which a join is in progress.", room.getJID(), remoteMUC);

            Log.trace("(room: '{}'): Queueing stanza from '{}' as partial FMUC join response.", room.getJID(), remoteMUC);
            state.outboundJoinProgress.addResponse(stanza);

            if ( state.outboundJoinProgress.isJoinComplete() )
            {
                Log.debug("(room: '{}'): Received a complete FMUC join response from '{}'.", room.getJID(), remoteMUC);
                finishOutboundJoin();
                state.outboundJoinProgress = null;
            }
        }
        else if ( state.outboundJoin != null && state.outboundJoin.getPeer().equals( remoteMUC ) )
        {
            Log.trace("(room: '{}'): Received stanza from '{}' that is identified as outbound FMUC node.", room.getJID(), remoteMUC);
            if ( FMUCStanzas.isFMUCLeft( stanza ) ) {
                processLeftInstruction( (Presence) stanza );
            } else {
                processRegularMUCStanza( stanza );
            }
        }
        else if ( state.inboundJoins.get( remoteMUC.asBareJID() ) != null )
        {
            Log.trace("(room: '{}'): Received stanza from '{}' that is identified as inbound FMUC node.", room.getJID(), remoteMUC);
            processRegularMUCStanza( stanza );
        }
        else
        {
            Log.trace("(room: '{}'): Received stanza from '{}' that is not a known FMUC node.", room.getJID(), remoteMUC ); //Treating as inbound FMUC node join request.", room.getJID(), remoteMUC);
            if ( isFMUCJoinRequest( stanza ) ) {
                try
                {
                    checkAcceptingFMUCJoiningNodePreconditions(remoteMUC);
                    acceptJoiningFMUCNode( (Presence) stanza );
                } catch ( final FMUCException e ) {
                    rejectJoiningFMUCNode( (Presence) stanza, e.getMessage() );
                }
            } else {
                Log.debug("(room: '{}'): Unable to process stanza from '{}'. Ignoring: {}", room.getJID(), remoteMUC, stanza.toXML() );
                if ( stanza instanceof IQ && ((IQ) stanza).isRequest() ) {
                    final IQ errorResult = FMUCStanzas.serviceUnavailable( (IQ) stanza);
                    outbox.send( errorResult );
                }
            }
        }
    }

    /**
     * Process a 'left' notification that is sent to us by the remote joined node.
     *
     * All occupants of the room will be notified that the occupants that joined through the node that has disconnected
     * us are no longer available (in a typical scenario, no such local occupants are expected to be in the room, as the
     * 'left' notification should be trigged by the last occupant having left the room).
     *
     * @param stanza The stanza that informed us that the FMUC peer considers us disconnected.
     */
    private void processLeftInstruction( @Nonnull final Presence stanza )
    {
        if ( stanza.getElement().element(FMUC) == null ) {
            throw new IllegalArgumentException( "Unable to process stanza that does not have FMUC data: " + stanza.toXML() );
        }

        Log.trace("(room: '{}'): FMUC peer '{}' informed us that we left the FMUC set.", room.getJID(), state.outboundJoin.getPeer() );

        // This *should* only occur after all of our local users have left the room. For good measure, send out
        // 'leave' for all occupants from the now disconnected FMUC node anyway.
        makeRemoteOccupantLeaveRoom( state.outboundJoin.occupants );

        state.outboundJoin = null;
        state.outboundJoinProgress = null;
    }

    /**
     * Processes a stanza that is received from another node in the FMUC set, by translating it into 'regular' MUC data.
     *
     * The provided input is expected to be a stanza received from another node in the FMUC set. It is stripped from
     * FMUC data, after which it is distributed to the local users.
     *
     * Additionally, it is sent out to all (other) FMUC nodes that are known.
     *
     * @param stanza The data to be processed.
     */
    private void processRegularMUCStanza( @Nonnull final Packet stanza )
    {
        final Element fmuc = stanza.getElement().element(FMUC);
        if (fmuc == null) {
            throw new IllegalArgumentException( "Provided stanza must have an 'fmuc' child element (but does not).");
        }

        final JID remoteMUC = stanza.getFrom().asBareJID();
        final JID author = new JID( fmuc.attributeValue("from") ); // TODO input validation.
        final MUCOccupant senderOccupantData = room.getOccupantByFullJID( author );
        Log.trace("(room: '{}'): Processing stanza from remote FMUC peer '{}' as regular room traffic. Sender of stanza: {}", room.getJID(), remoteMUC, author );

        // Distribute. Note that this will distribute both to the local node, as well as to all FMUC nodes in the FMUC set.
        if ( stanza instanceof Presence ) {
            RemoteFMUCNode remoteFMUCNode = state.inboundJoins.get(remoteMUC);
            if ( remoteFMUCNode == null && state.outboundJoin != null && remoteMUC.equals(state.outboundJoin.getPeer())) {
                remoteFMUCNode = state.outboundJoin;
            }
            if ( remoteFMUCNode != null )
            {
                final boolean isLeave = ((Presence) stanza).getType() == Presence.Type.unavailable;
                final boolean isJoin = ((Presence) stanza).isAvailable();

                if ( isLeave )
                {
                    Log.trace("(room: '{}'): Occupant '{}' left room on remote FMUC peer '{}'", room.getJID(), author, remoteMUC );
                    makeRemoteOccupantLeaveRoom( (Presence) stanza );
                    remoteFMUCNode.removeOccupant(author); // Remove occupant only after the leave stanzas have been sent, otherwise the author is (no longer) recognized as an occupant of the particular node when the leave is being processed.

                    // The joined room confirms that the joining room has left the set by sending a presence stanza from the bare JID
                    // of the joined room to the bare JID of the joining room with an FMUC payload containing an element 'left'.
                    if ( remoteFMUCNode instanceof InboundJoin && remoteFMUCNode.occupants.isEmpty() ) {
                        Log.trace("(room: '{}'): Last occupant that joined on remote FMUC peer '{}' has now left the room. The peer has left the FMUC node set.", room.getJID(), remoteMUC );
                        final Presence leaveFMUCSet = FMUCStanzas.left( room.getJID(), remoteMUC, true );
                        state.inboundJoins.remove(remoteMUC);

                        outbox.send( leaveFMUCSet );
                    }
                } else if ( isJoin && isPresenceUpdate( (Presence) stanza, remoteFMUCNode, author, senderOccupantData ) ) {
                    applyRemotePresenceUpdate( (Presence) stanza, senderOccupantData );
                } else if ( isJoin ) {
                    Log.trace("(room: '{}'): Occupant '{}' joined room on remote FMUC peer '{}'", room.getJID(), author, remoteMUC );
                    remoteFMUCNode.addOccupant(author);
                    makeRemoteOccupantJoinRoom( (Presence) stanza );
                } else {
                    // FIXME implement sharing of presence.
                    Log.error("Processing of presence stanzas received from other FMUC nodes is pending implementation! Ignored stanza: {}", stanza.toXML(), new UnsupportedOperationException());
                }
            }
            else
            {
                Log.warn( "Unable to process stanza: {}", stanza.toXML() );
            }
        } else if ( isLiveSubjectChange( stanza ) ) {
            applyRemoteSubjectChange( (Message) stanza, senderOccupantData );
        } else {
            if ( senderOccupantData == null ) {
                // OF-3502: the author named by the remote FMUC peer is not an occupant of this room.
                Log.debug("(room: '{}'): Ignoring stanza {} from remote FMUC peer '{}', as the author it names ('{}') is not an occupant of the room.", room.getJID(), stanza.getID(), remoteMUC, author );
                return;
            }

            // Strip all FMUC data.
            final Packet stripped = createCopyWithoutFMUC( stanza );

            // The 'stripped' stanza is going to be distributed locally. Act as if it originates from a local user, instead of the remote FMUC one.
            final JID from;
            from = senderOccupantData.getOccupantJID();
            stripped.setFrom( from );
            stripped.setTo( room.getJID() );

            if ( stripped instanceof Message && ((Message) stripped).getType() == Message.Type.groupchat && stripped.getElement().element( "body" ) != null ) {
                // Delivered, stored and announced to plugins as a local message is (R68).
                room.deliverFederatedMessage( (Message) stripped, senderOccupantData );
            } else {
                room.send( stripped, senderOccupantData );
            }
        }
    }

    /**
     * Checks whether a stanza received from a federated node is a subject change: a groupchat message that carries a
     * subject and no body.
     *
     * @param stanza the stanza that was received.
     * @return true when the stanza is a subject change.
     */
    private static boolean isLiveSubjectChange( @Nonnull final Packet stanza )
    {
        return stanza instanceof Message
            && ((Message) stanza).getType() == Message.Type.groupchat
            && stanza.getElement().element( "body" ) == null
            && stanza.getElement().element( "subject" ) != null;
    }

    /**
     * Applies a subject change that a federated node sent for one of the occupants known through it (R32). The change
     * is stored as the room's subject, shown, passed on and announced to plugins when the room's own rule on who may
     * change the subject is satisfied by the role that the node announced for its author; otherwise it is dropped.
     *
     * The subject is taken to have been set when it was received here; ordering by the time a node puts on it (R33)
     * is not applied yet.
     *
     * @param message the subject change that was received.
     * @param author the occupant that the 'fmuc' element names, or null when the room has none with that address.
     */
    private void applyRemoteSubjectChange( @Nonnull final Message message, @Nullable final MUCOccupant author )
    {
        if ( author == null || !author.isRemoteFmuc() ) {
            Log.debug( "(room: '{}'): Ignoring a subject change from remote FMUC peer '{}' for an author that is not an occupant known through another node: {}", room.getJID(), message.getFrom().asBareJID(), message.toXML() );
            return;
        }

        final Role role = author.getRole();
        final boolean permitted = role == Role.moderator || ( room.canOccupantsChangeSubject() && role == Role.participant );
        if ( !permitted ) {
            Log.debug( "(room: '{}'): Refusing a subject change from remote FMUC peer '{}' by '{}', whose announced role '{}' may not change the subject of this room.", room.getJID(), message.getFrom().asBareJID(), author.getUserAddress(), role );
            return;
        }

        final Message stripped = createCopyWithoutFMUC( message );
        stripped.setFrom( author.getOccupantJID() );
        stripped.setTo( room.getJID() );
        Log.trace( "(room: '{}'): Applying the subject change of '{}' from remote FMUC peer '{}'.", room.getJID(), author.getUserAddress(), message.getFrom().asBareJID() );
        room.applyFederatedSubject( stripped, clock.instant() );
    }

    /**
     * Decides whether an available presence received from a federated node is an update of an occupant that the room
     * already knows through that node, rather than a join (R18).
     *
     * A presence that carries the 'muc' element that marks a join request is left to the join handling, as is a
     * presence under another nickname than the one the occupant has (a nickname change, R20).
     *
     * @param presence the available presence that was received.
     * @param remoteFMUCNode the node that sent it.
     * @param author the user that the presence is about, as named by the 'fmuc' element.
     * @param occupant the occupant of the room that has the author's address, or null.
     * @return true when the presence updates an occupant known through the node.
     */
    private boolean isPresenceUpdate( @Nonnull final Presence presence, @Nonnull final RemoteFMUCNode remoteFMUCNode, @Nonnull final JID author, @Nullable final MUCOccupant occupant )
    {
        return occupant != null
            && occupant.isRemoteFmuc()
            && remoteFMUCNode.getOccupants().contains( author )
            && occupant.getNickname() != null
            && occupant.getNickname().equals( presence.getFrom().getResource() )
            && presence.getElement().element( QName.get( "x", "http://jabber.org/protocol/muc" ) ) == null;
    }

    /**
     * Applies a presence update that a federated node sent for one of the occupants that the room knows through it
     * (R18). An update that changes nothing (the same payloads, role and affiliation) is neither shown to local
     * occupants nor passed on, so that receiving the same presence twice has the effect of receiving it once.
     *
     * @param presence the presence that was received.
     * @param occupant the occupant that it updates.
     */
    private void applyRemotePresenceUpdate( @Nonnull final Presence presence, @Nonnull final MUCOccupant occupant )
    {
        final FMUCStanzas.Parsed parsed = FMUCStanzas.parse( presence, clock.instant() );
        if ( parsed.kind() != FMUCStanzas.Kind.PRESENCE_AVAILABLE ) {
            Log.debug( "(room: '{}'): Ignoring a presence update for '{}' that cannot be read ({}): {}", room.getJID(), occupant.getUserAddress(), parsed.malformedReason(), presence.toXML() );
            return;
        }

        final Presence stripped = createCopyWithoutFMUC( presence );
        if ( parsed.role() == occupant.getRole() && parsed.affiliation() == occupant.getAffiliation() && samePayloads( occupant.getPresence(), stripped ) ) {
            Log.trace( "(room: '{}'): Presence update of '{}' from remote FMUC peer '{}' changes nothing. Ignoring it.", room.getJID(), occupant.getUserAddress(), parsed.peer() );
            return;
        }

        Log.trace( "(room: '{}'): Occupant '{}' updated their presence on remote FMUC peer '{}'.", room.getJID(), occupant.getUserAddress(), parsed.peer() );
        room.updateRemoteOccupant( occupant, parsed.role(), parsed.affiliation(), stripped );
    }

    /**
     * Compares what two presences of one occupant say, ignoring what the room adds itself (the 'muc#user' item and the
     * occupant identifier) and the FMUC and join payloads.
     *
     * @param current the presence that the occupant has.
     * @param received the presence that was received.
     * @return true when both have the same type and the same other child elements, in the same order.
     */
    private static boolean samePayloads( @Nonnull final Presence current, @Nonnull final Presence received )
    {
        return current.getType() == received.getType() && payloads( current ).equals( payloads( received ) );
    }

    private static List<String> payloads( @Nonnull final Presence presence )
    {
        final List<String> result = new LinkedList<>();
        for ( final Element child : presence.getElement().elements() ) {
            final String namespace = child.getNamespaceURI();
            final boolean addedByRoom = ( "x".equals( child.getName() ) && ( "http://jabber.org/protocol/muc#user".equals( namespace ) || "http://jabber.org/protocol/muc".equals( namespace ) ) )
                || ( "occupant-id".equals( child.getName() ) && "urn:xmpp:occupant-id:0".equals( namespace ) )
                || FMUC.equals( child.getQName() );
            if ( !addedByRoom ) {
                result.add( child.asXML() );
            }
        }
        return result;
    }

    private void finishOutboundJoin()
    {
        if ( state.outboundJoinProgress == null ) {
            throw new IllegalStateException( "Cannot finish outbound join from '" + room.getJID() + "' as none is in progress." );
        }
        Log.trace("(room: '{}'): Finish setting up the outbound FMUC join with '{}'.", room.getJID(), state.outboundJoinProgress.getPeer() );
        if ( !state.outboundJoinProgress.isJoinComplete() ) {
            throw new IllegalStateException( "Cannot finish outbound join from '" + room.getJID()+"' to '"+ state.outboundJoinProgress.getPeer()+"', as it is not complete!" );
        }

        List<OutboundJoinProgress.QueuedStanza> queued = state.outboundJoinProgress.purgeQueue();
        if ( state.outboundJoinProgress.isRejected() )
        {
            Log.trace("(room: '{}'): Notifying callback waiting for the complete FMUC join response from '{}' with a rejection.", room.getJID(), state.outboundJoinProgress.getPeer() );
            final FMUCException rejection = new FMUCException(state.outboundJoinProgress.getRejectionMessage());
            state.outboundJoinProgress.getCallback().completeExceptionally(rejection);
            queued.forEach( queuedStanza -> queuedStanza.future.completeExceptionally(rejection));
        }
        else
        {
            Log.trace("(room: '{}'): Synchronizing state of local room with joined FMUC node '{}'.", room.getJID(), state.outboundJoinProgress.getPeer() );
            state.outboundJoin = new OutboundJoin(state.outboundJoinConfiguration);

            // Before processing the data in context of the local FMUC room, ensure that the FMUC metadata state is up-to-date.
            for ( final Packet response : state.outboundJoinProgress.getResponses() ) {
                if ( response instanceof Presence ) {
                    final JID occupantOnJoinedNode = getFMUCFromJID(response);
                    state.outboundJoin.addOccupant( occupantOnJoinedNode );
                }
            }

            // Use a room role that can be used to identify the remote fmuc node (to prevent data from being echo'd back)
            final MUCOccupant occupantData = room.createRoomSelfRepresentation();
            occupantData.setReportedFmucAddress( state.outboundJoin.getPeer() );

            // Use received data to augment state of the local room.
            for ( final Packet response : state.outboundJoinProgress.getResponses() ) {
                try
                {
                    final List<Message> history = new LinkedList<>();
                    if ( response instanceof Presence ) {
                        makeRemoteOccupantJoinRoom((Presence) response);
                    } else if ( response instanceof Message && response.getElement().element("body") != null) {
                        history.add((Message) response);
                    } else if ( response instanceof Message && response.getElement().element("subject") != null) {
                        // When the subject is received, all historic messages must have already been received.
                        addRemoteHistoryToRoom(history);
                        applyRemoteSubjectToRoom((Message) response, occupantData);
                    }
                } catch ( Exception e ) {
                    Log.error( "(room: '{}'): An unexpected exception occurred while processing FMUC join response stanzas.", room.getJID(), e );
                }
            }

            Log.trace("(room: '{}'): Notifying callback waiting for the complete FMUC join response from '{}' with success.", room.getJID(), state.outboundJoinProgress.getPeer() );
            state.outboundJoinProgress.getCallback().complete( null );

            Log.trace("(room: '{}'): Sending {} stanza(s) that were queued, waiting for the complete FMUC join", room.getJID(), queued );
            for ( final OutboundJoinProgress.QueuedStanza queuedStanza : queued ) {
                try {
                    doPropagateOutbound(queuedStanza.stanza, queuedStanza.sender, queuedStanza.future);
                } catch ( Exception e ) {
                    Log.warn( "An exception occurred while trying to process a stanza that was queued pending completion of FMUC join in room " + room.getJID() + ": " + queuedStanza.stanza );
                }
            }
        }
    }

    private void applyRemoteSubjectToRoom( @Nonnull final Message message, @Nonnull final MUCOccupant occupantData )
    {
        try
        {
            Log.trace("(room: '{}'): Received subject from joined FMUC node '{}'. Applying it locally.", room.getJID(), occupantData.getReportedFmucAddress() );
            room.changeSubject(createCopyWithoutFMUC(message), occupantData);
        }
        catch ( ForbiddenException e ) {
            // This should not be possible, as we're using a role above that should bypass the auth checks that throw this exception!
            Log.error( "(room: '{}'): An unexpected exception occurred while processing FMUC join response stanzas.", room.getJID(), e );
        }
    }

    private void addRemoteHistoryToRoom( @Nonnull final List<Message> messages )
    {
        final List<Message> parsedMessages = new LinkedList<>();
        for (final Message message : messages) {
            final Element fmuc = message.getElement().element(FMUC);
            if (fmuc == null) {
                throw new IllegalArgumentException("Argument 'presence' should be an FMUC presence, but it does not appear to be: it is missing the FMUC child element.");
            }

            Log.trace("(room: '{}'): Received history from joined FMUC node '{}'. Applying it locally.", room.getJID(), state.outboundJoinProgress.getPeer());

            final JID userJID = new JID(fmuc.attributeValue("from"));
            final String nickname = message.getFrom().getResource();
            final Date sentDate = FMUCStanzas.parseDelayStamp(message);

            final Message cleanedUpMessage = createCopyWithoutFMUC(message);
            final Message parsed = room.getRoomHistory().parseHistoricMessage(userJID.toString(), nickname, sentDate, cleanedUpMessage.getSubject(), cleanedUpMessage.getBody(), cleanedUpMessage.toXML());
            parsedMessages.add(parsed);
        }

        room.getRoomHistory().addOldMessages(parsedMessages);
    }

    /**
     * Parses the JID from an FMUC stanza.
     *
     * More specifically, this method returns the JID representation of the 'from' attribute value of the 'fmuc' child
     * element in the stanza. A runtime exception is thrown when no such value exists, or when that value is not a
     * valid JID.
     *
     * @param stanza An FMUC stanza
     * @return A JID.
     * @throws RuntimeException when no valid JID value is found in the 'from' attribute of the FMUC child element.
     */
    public static JID getFMUCFromJID( @Nonnull final Packet stanza )
    {
        return FMUCStanzas.getFMUCFromJID( stanza );
    }

    /**
     * Processes a presence stanza that is expected to be an FMUC-flavored 'room join' representation, and adds the
     * remote user to the room.
     *
     * This method will <em>not</em> make modifications to the state of the FMUC node set. It expects those changes to
     * be taken care of by the caller.
     *
     * This method provides the functionally opposite implementation of {@link #makeRemoteOccupantLeaveRoom(Presence)}.
     *
     * @param presence The stanza representing a user on a federated FMUC node joining the room (cannot be null).
     * @see #makeRemoteOccupantLeaveRoom(Presence)
     */
    private void makeRemoteOccupantJoinRoom( @Nonnull final Presence presence )
    {
        // FIXME: better input validation / better problem handling when remote node sends crappy data!
        final Element fmuc = presence.getElement().element(FMUC);
        if ( fmuc == null ) {
            throw new IllegalArgumentException( "Argument 'presence' should be an FMUC presence, but it does not appear to be: it is missing the FMUC child element." );
        }

        final JID remoteMUC = presence.getFrom().asBareJID();
        final String nickname = presence.getFrom().getResource();

        Log.debug( "(room: '{}'): Occupant on remote peer '{}' joins the room with nickname '{}'.", room.getJID(), remoteMUC, nickname );

        final Role role = FMUCStanzas.parseRole( presence );

        final Affiliation affiliation = FMUCStanzas.parseAffiliation( presence );

        final JID userJID = getFMUCFromJID( presence );

        final MUCOccupant joinOccupantData = room.createOccupant(nickname, role, affiliation, userJID, createCopyWithoutFMUC(presence));

        joinOccupantData.setReportedFmucAddress( userJID );

        final boolean clientOnlyJoin = room.alreadyJoinedWithThisNick( userJID, nickname );
        if (clientOnlyJoin)
        {
            Log.warn( "(room: '{}'): Ignoring join of occupant on remote peer '{}' with nickname '{}' as this user is already in the room.", room.getJID(), remoteMUC, nickname );
        }
        else
        {
            // Update the (local) room state to now include this occupant.
            room.addOccupant(joinOccupantData);

            // Send out presence stanzas that signal all other occupants that this occupant has now joined. Unlike a 'regular' join we MUST
            // _not_ sent back presence for all other occupants (that has already been covered by the FMUC protocol implementation).
            room.sendInitialPresenceToExistingOccupants(joinOccupantData);
        }
    }

    /**
     * Removes a remote user from the room.
     *
     * This method is intended to be used when a remote node is being disconnected from the FMUC node set, without having
     * sent 'leave' presence stanzas for its occupants. This method generates such presence stanzas, and delegates
     * further processing to {@link #makeRemoteOccupantLeaveRoom(Presence)}
     *
     * @param removedRemoteOccupants The occupants to be removed from the room.
     */
    private void makeRemoteOccupantLeaveRoom( @Nonnull Set<JID> removedRemoteOccupants ) {
        for ( final JID removedRemoteOccupant : removedRemoteOccupants )
        {
            try
            {
                Log.trace("(room: '{}'): Removing occupant '{}' that was joined through a (now presumably disconnected) remote node.", room.getJID(), removedRemoteOccupant);
                final MUCOccupant occupantData = room.getOccupantByFullJID( removedRemoteOccupant );
                if ( occupantData == null ) {
                    Log.warn("(room: '{}'): Unable to remove '{}' as it currently is not registered as an occupant of this room.", room.getJID(), removedRemoteOccupant);
                    continue;
                }

                final Presence enriched = FMUCStanzas.generateDisconnectLeaveStanza( occupantData );

                makeRemoteOccupantLeaveRoom( enriched );
            }
            catch ( Exception e )
            {
                Log.warn("(room: '{}'): An exception occurred while removing occupant '{}' from a (now presumably disconnected) remote node.", room.getJID(), removedRemoteOccupant, e);
            }
        }
    }

    /**
     * Processes a presence stanza that is expected to be an FMUC-flavored 'leave' representation, and removes the
     * remote user from the room.
     *
     * This method will <em>not</em> make modifications to the state of the FMUC node set. It expects those changes to
     * be taken care of by the caller.
     *
     * This method provides the functionally opposite implementation of {@link #makeRemoteOccupantJoinRoom(Presence)}.
     *
     * @param presence The stanza representing a user on a federated FMUC node leaving the room (cannot be null).
     * @see #makeRemoteOccupantJoinRoom(Presence)
     */
    private void makeRemoteOccupantLeaveRoom( @Nonnull final Presence presence )
    {
        // FIXME: better input validation / better problem handling when remote node sends crappy data!
        final Element fmuc = presence.getElement().element(FMUC);
        if ( fmuc == null ) {
            throw new IllegalArgumentException( "Argument 'presence' should be an FMUC presence, but it does not appear to be: it is missing the FMUC child element." );
        }
        final JID userJID = getFMUCFromJID( presence );

        final MUCOccupant leaveOccupantData = room.getOccupantByFullJID( userJID );
        leaveOccupantData.setPresence( createCopyWithoutFMUC(presence) ); // update presence to reflect the 'leave' - this is used later to broadcast to other occupants.

        // Send presence to inform all occupants of the room that the user has left.
        room.sendLeavePresenceToExistingOccupants( leaveOccupantData )
            // DO NOT use 'thenRunAsync', as that will cause issues with clustering (it uses an executor that overrides the contextClassLoader, causing ClassNotFound exceptions in ClusterExternalizableUtil.
            .thenRun( () -> {
                // Update the (local) room state to no longer include this occupant.
                room.removeOccupant(leaveOccupantData);
            });
    }

    /**
     * Checks if the entity that attempts to join, which is assumed to represent a remote, joining FMUC node, is allowed
     * to join the local ('joined') FMUC node.
     *
     * @param joiningPeer the address of the remote room that attempts to join the local FMUC node.
     * @throws FMUCException when the peer cannot join the local FMUC node.
     */
    private void checkAcceptingFMUCJoiningNodePreconditions( @Nonnull final JID joiningPeer ) throws FMUCException
    {
        if ( !joiningPeer.asBareJID().equals(joiningPeer) ) {
            throw new IllegalArgumentException( "Expected argument 'joiningPeer' to be a bare JID, but it was not: " + joiningPeer );
        }

        if ( !(room.isFederationEnabled() && FMUC_ENABLED.getValue()) )
        {
            Log.info( "(room: '{}'): Rejecting join request of remote joining peer '{}': FMUC functionality is not enabled.", room.getJID(), joiningPeer );
            throw new FMUCException( "FMUC functionality is not enabled." );
        }

        if ( state.outboundJoinConfiguration != null && joiningPeer.equals(state.outboundJoinConfiguration.getPeer()) ) {
            Log.info( "(room: '{}'): Rejecting join request of remote joining peer '{}': The local, joined node is set up to federate with the joining node (cannot have circular federation).", room.getJID(), joiningPeer );
            throw new FMUCException( "The joined node is set up to federate with the joining node (cannot have circular federation)." );
        }

        Log.debug( "(room: '{}'): Accepting join request of remote joining peer '{}'.", room.getJID(), joiningPeer );
    }

    /**
     * Sends a stanza back to a remote, joining FMUC node that represents rejection of an FMUC join request.
     *
     * @param joinRequest The request to join that is being rejected
     * @param rejectionMessage An optional, human readable message that describes the reason for the rejection.
     */
    private void rejectJoiningFMUCNode( @Nonnull final Presence joinRequest, @Nullable final String rejectionMessage )
    {
        Log.trace("(room: '{}'): Rejecting FMUC join request from '{}'.", room.getJID(), joinRequest.getFrom().asBareJID() );
        final Presence rejection = FMUCStanzas.reject( this.room.getJID(), joinRequest.getFrom(), rejectionMessage );
        outbox.send( rejection );
    }

    /**
     * Sends a stanza back to a remote, joining FMUC node that represents acceptance of a FMUC join request.
     *
     * @param joinRequest The request to join that is being accepted.
     */
    private void acceptJoiningFMUCNode( @Nonnull final Presence joinRequest )
    {
        Log.trace("(room: '{}'): Accepting FMUC join request from '{}'.", room.getJID(), joinRequest.getFrom().asBareJID() );
        final JID joiningPeer = joinRequest.getFrom().asBareJID();
        final InboundJoin inboundJoin = new InboundJoin(joiningPeer);
        final JID occupant = getFMUCFromJID(joinRequest);
        inboundJoin.addOccupant( occupant );
        state.inboundJoins.put(joiningPeer, inboundJoin); // TODO make thread safe.
        afterJoinSendOccupants( joiningPeer );
        afterJoinSendHistory( joiningPeer );
        afterJoinSendSubject( joiningPeer );
        makeRemoteOccupantJoinRoom( joinRequest );
    }

    private void afterJoinSendOccupants( @Nonnull final JID joiningPeer )
    {
        if ( !joiningPeer.asBareJID().equals(joiningPeer) ) {
            throw new IllegalArgumentException( "Expected argument 'joiningPeer' to be a bare JID, but it was not: " + joiningPeer );
        }

        Log.trace("(room: '{}'): Sending current occupants to joining node '{}'.", room.getJID(), joiningPeer );

        for ( final MUCOccupant occupant : room.getOccupants() ) {
            if ( occupant.getReportedFmucAddress() != null && occupant.getReportedFmucAddress().asBareJID().equals( joiningPeer ) ) {
                Log.trace("(room: '{}'): Skipping occupant '{}' as that originates from the joining node.", room.getJID(), occupant );
                continue;
            }

            final Presence enriched = FMUCStanzas.generateOccupantPresence( occupant, joiningPeer );

            outbox.send( enriched );
        }
    }

    private void afterJoinSendHistory( @Nonnull final JID joiningPeer )
    {
        if ( !joiningPeer.asBareJID().equals(joiningPeer) ) {
            throw new IllegalArgumentException( "Expected argument 'joiningPeer' to be a bare JID, but it was not: " + joiningPeer );
        }

        // TODO. Can org.jivesoftware.openfire.muc.spi.MUCRoom.sendRoomHistoryAfterJoin be reused to reduce duplicate code and responsibilities?
        Log.trace("(room: '{}'): Sending history to joining node '{}'.", room.getJID(), joiningPeer );
        final MUCRoomHistory roomHistory = room.getRoomHistory();
        final Iterator<Message> history = roomHistory.getMessageHistory();
        while (history.hasNext()) {
            // The message stanza in the history is the original stanza (with original addressing), which we can leverage
            // to obtain the 'real' jid of the sender. Note that this sender need not be in the room any more, so we can't
            // depend on having a MUCOccupant for it.
            final Message oldMessage = history.next();

            final Message enriched = FMUCStanzas.generateStoredMessage( oldMessage, room.getJID(), joiningPeer );

            outbox.send( enriched );
        }
    }

    private void afterJoinSendSubject( @Nonnull final JID joiningPeer )
    {
        if ( !joiningPeer.asBareJID().equals(joiningPeer) ) {
            throw new IllegalArgumentException( "Expected argument 'joiningPeer' to be a bare JID, but it was not: " + joiningPeer );
        }

        Log.trace("(room: '{}'): Sending subject to joining node '{}'.", room.getJID(), joiningPeer );

        // TODO can org.jivesoftware.openfire.muc.spi.MUCRoom.sendRoomSubjectAfterJoin be re-used?
        Message roomSubject = room.getSubjectStanza();
        if (roomSubject == null) {
            roomSubject = FMUCStanzas.generateEmptySubject( room.getJID() );
        }

        final Message enriched = FMUCStanzas.generateStoredMessage( roomSubject, room.getJID(), joiningPeer );

        outbox.send( enriched );
    }

    public static boolean isSubject( @Nonnull final Packet stanza )
    {
        return FMUCStanzas.isSubject( stanza );
    }

    public static boolean isFMUCReject( @Nonnull final Packet stanza )
    {
        return FMUCStanzas.isFMUCReject( stanza );
    }

    public static boolean isFMUCJoinRequest( @Nonnull Packet stanza )
    {
        return FMUCStanzas.isFMUCJoinRequest( stanza );
    }

    public OutboundJoin getOutboundJoin() {
        return state.outboundJoin;
    }

    public OutboundJoinProgress getOutboundJoinProgress() {
        return state.outboundJoinProgress;
    }

    public Collection<InboundJoin> getInboundJoins() {
        return state.inboundJoins.values();
    }

    public void abortOutboundJoinProgress()
    {
        if ( state.outboundJoinProgress != null ) {
            state.outboundJoinProgress.abort();
            state.outboundJoinProgress = null;
        }
    }

    abstract static class RemoteFMUCNode implements Serializable
    {
        private final Logger Log;

        /**
         * The address of the remote MUC room that is federating with us, in which 'our' MUC room takes the role of
         * 'joined FMUC node' while the room that federates with us (who's address is recorded in this field) takes the
         * role of 'joining FMUC node'.
         */
        private final JID peer;

        /**
         * The addresses of the occupants of the MUC that are joined through this FMUC node.
         */
        protected final Set<JID> occupants = new HashSet<>();

        public JID getPeer() {
            return peer;
        }

        RemoteFMUCNode( @Nonnull final JID peer ) {
            this.peer = peer.asBareJID();
            Log = LoggerFactory.getLogger( this.getClass().getName() + ".[peer: " + peer + "]" );
        }

        public boolean wantsStanzasSentBy( @Nonnull final MUCOccupant sender ) {
            // Only send data if the sender is not an entity on this remote FMUC node, or the remote FMUC node itself.
            return sender.getReportedFmucAddress() == null || (!occupants.contains( sender.getReportedFmucAddress() ) && !peer.equals( sender.getReportedFmucAddress()) );
        }

        public boolean addOccupant( @Nonnull final JID occupant ) {
            Log.trace( "Adding remote occupant: '{}'", occupant );
            return occupants.add( occupant );
        }

        public boolean removeOccupant( @Nonnull final JID occupant ) {
            Log.trace( "Removing remote occupant: '{}'", occupant );
            return occupants.remove( occupant );
        }

        public Set<JID> getOccupants() {
            return occupants;
        }
    }

    public static class InboundJoin extends RemoteFMUCNode
    {
        public InboundJoin( @Nonnull final JID peer )
        {
            super(peer);
        }
    }

    public static class OutboundJoinConfiguration
    {
        private final FMUCMode mode;
        private final JID peer;

        public OutboundJoinConfiguration( @Nonnull final JID peer, @Nonnull final FMUCMode mode ) {
            this.mode = mode;
            this.peer = peer;
        }

        public FMUCMode getMode()
        {
            return mode;
        }

        public JID getPeer()
        {
            return peer;
        }

        @Override
        public boolean equals( final Object o )
        {
            if ( this == o ) { return true; }
            if ( o == null || getClass() != o.getClass() ) { return false; }
            final OutboundJoinConfiguration that = (OutboundJoinConfiguration) o;
            return mode == that.mode &&
                peer.equals(that.peer);
        }

        @Override
        public int hashCode()
        {
            return Objects.hash(mode, peer);
        }

        @Override
        public String toString()
        {
            return "OutboundJoinConfiguration{" +
                "peer=" + peer +
                ", mode=" + mode +
                '}';
        }
    }

    public static class OutboundJoin extends RemoteFMUCNode
    {
        private final FMUCMode mode;

        public OutboundJoin( @Nonnull OutboundJoinConfiguration configuration ) {
            super( configuration.getPeer() );
            this.mode = configuration.getMode();
        }

        public OutboundJoin( @Nonnull final JID peer, @Nonnull final FMUCMode mode ) {
            super(peer);
            this.mode = mode;
        }

        public FMUCMode getMode()
        {
            return mode;
        }

        public OutboundJoinConfiguration getConfiguration() {
            return new OutboundJoinConfiguration(getPeer(), getMode() );
        }
    }

    public static class OutboundJoinProgress implements Serializable
    {
        private final Logger Log;

        /**
         * The address of the remote MUC room with which we are attempting to federate, in which 'our' MUC room takes the role of
         * 'joining FMUC node' while the room that federates with us (who's address is recorded in this field) takes the
         * role of 'joined FMUC node'.
         */
        private final JID peer;

        /**
         * The future that is awaiting completion of the join operation.
         */
        private final CompletableFuture<List<Packet>> callback;

        /**
         * A list of stanzas that have been sent from the remote room to the local room as part of the 'join' effort.
         *
         * This list is expected to contain (presence of) each participant, a message history, and a subject stanza.
         */
        private final ArrayList<Packet> responses;

        /**
         * A list of stanzas to be sent to the remote room as soon as federation has been established.
         *
         * This list is expected to contain stanzas that were shared with the joined room between the instant that a
         * federation attempt was started, and was completed.
         */
        private final ArrayList<QueuedStanza> queue;

        /**
         * The state of the federation join. Null means that the request is pending completion. True means a successful
         * join was achieved, while false means that the join request failed or was aborted.
         */
        private Boolean joinResult;

        public OutboundJoinProgress( @Nonnull final JID peer, @Nonnull final CompletableFuture<List<Packet>> callback )
        {
            Log = LoggerFactory.getLogger( this.getClass().getName() + ".[peer: " + peer + "]" );
            this.peer = peer.asBareJID();
            this.callback = callback;
            this.responses = new ArrayList<>();
            this.queue = new ArrayList<>();
        }

        public JID getPeer() {
            return peer;
        }

        public synchronized CompletableFuture<List<Packet>> getCallback() {
            return callback;
        }

        public synchronized ArrayList<Packet> getResponses() {
            return responses;
        }

        synchronized void addResponse( @Nonnull final Packet stanza ) {
            this.responses.add( stanza );
            if (joinResult == null) {
                if ( isSubject( stanza ) ) {
                    joinResult = true;
                }
                if ( isFMUCReject( stanza ) ) {
                    joinResult = false;
                }
            }
        }

        /**
         * Adds a stanza to be sent to the remote, joined MUC as soon as federation has been established.
         *
         * This method is intended to be used only when federation is in progress of being established.
         *
         * @param stanza The stanza to share
         * @param sender The author of the stanza
         * @return A future, indicating if local distribution of the stanza needs to wait.
         */
        public synchronized CompletableFuture<?> addToQueue( @Nonnull final Packet stanza, @Nonnull final MUCOccupant sender ) {
            if( isJoinComplete() ) {
                throw new IllegalStateException( "Queueing a stanza is not expected to occur when federation has already been established." );
            }

            final CompletableFuture<?> result = new CompletableFuture<>();
            if ( callback.isDone() ) {
                result.complete(null);
            }

            Log.trace( "Adding stanza (type {}) from '{}' to queue, to be sent to peer as soon as federation has been established.", stanza.getClass().getSimpleName(), sender.getUserAddress() );
            queue.add( new QueuedStanza( stanza, sender, result ) );

            return result;
        }

        /**
         * Retrieve and clean the list of stanzas that have been queued after federation was initiated, but before it
         * was finished.
         *
         * @return A list of queued stanzas (possibly empty).
         */
        public synchronized List<QueuedStanza> purgeQueue() {
            Log.trace( "Purging queue (size: {}) of stanzas to be sent to peer as soon as federation has been established.", queue.size() );
            final List<QueuedStanza> result = new ArrayList<>( queue );
            queue.clear();
            return result;
        }

        public synchronized boolean isJoinComplete() {
            return joinResult != null;
        }

        public synchronized boolean isRejected() {
            return joinResult != null && !joinResult;
        }

        public synchronized String getRejectionMessage()
        {
            if (!isRejected()) {
                throw new IllegalStateException( "Cannot get rejection message, as rejection did not occur." );
            }

            final Packet stanza = this.responses.get( this.responses.size() -1 );
            final Element fmuc = stanza.getElement().element(FMUC);
            return fmuc.elementText("reject");
        }

        public synchronized boolean isSuccessful() {
            return joinResult != null && joinResult;
        }

        synchronized void abort()
        {
            Log.trace( "Aborting federation attempt." );

            joinResult = false;

            // Messages that are queued to be sent after federation has been established might have threads blocking on that delivery. That now will no longer happen. Make sure that we unblock all threads waiting for such an echo.
            if ( !queue.isEmpty() )
            {
                Log.trace("Completing {} callbacks for queued stanzas might be waiting for federation to be established.", queue.size() );
                for ( final QueuedStanza pendingCallback : queue )
                {
                    try {
                        pendingCallback.future.complete( null ); // TODO maybe completeExceptionally?
                    } catch ( Exception e ) {
                        Log.warn("An exception occurred while completing callback for a queued message.", e);
                    }
                }
            }
            callback.completeExceptionally( new IllegalStateException( "Federation with peer " + peer + " has been aborted.") );
        }

        static class QueuedStanza {
            final Packet stanza;
            final MUCOccupant sender;
            final CompletableFuture<?> future;

            QueuedStanza(final Packet stanza, final MUCOccupant sender, final CompletableFuture<?> future ) {
                this.stanza = stanza;
                this.sender = sender;
                this.future = future;
            }
        }
    }
}
