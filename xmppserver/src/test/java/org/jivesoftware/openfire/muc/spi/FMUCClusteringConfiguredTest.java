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
package org.jivesoftware.openfire.muc.spi;

import org.awaitility.Awaitility;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.cluster.ClusterManager;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatManager;
import org.jivesoftware.util.JiveGlobals;
import org.jivesoftware.util.cache.Cache;
import org.jivesoftware.util.cache.CacheWrapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.withSettings;

/**
 * Unit tests of rule R81 of the FMUC profile (doc/plans/2026-11-28-fmuc-federated-muc-rework.md) on a room of a group
 * chat service with its FMUC coordinator, where the room reads clustering from the cluster manager: FMUC stays off
 * while clustering is enabled in the server's configuration ({@code clustering.enabled}), also when clustering has not
 * started, as at start-up before the clustering plugin starts it and after this node leaves a cluster; and once
 * clustering is switched off, the room federates again when the service is told that this node left the cluster.
 *
 * The room is configured as a federated room would be, with FMUC on for the server and the room, an outbound peer
 * (NORTH) and a permitted room (WEST), so that only clustering stands between it and a federation. No clustering
 * plugin is installed, so clustering never starts.
 *
 * @author Matthew Vivian
 */
public class FMUCClusteringConfiguredTest
{
    /** A Jive property that the cluster manager's reload of the Jive properties removes, which tells that it is done. */
    private static final String RELOAD_SENTINEL = "fmuc.test.properties-not-reloaded";

    private static final List<Packet> routed = Collections.synchronizedList(new ArrayList<>());

    private MultiUserChatServiceImpl service;
    private MUCRoom room;

    @BeforeAll
    public static void startServer() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        org.jivesoftware.util.cache.CacheFactory.initialize();
        final XMPPServer server = Fixtures.mockXMPPServer();
        doReturn(mock(MultiUserChatManager.class, withSettings().lenient())).when(server).getMultiUserChatManager();
        final PacketRouter router = mock(PacketRouter.class, invocation -> {
            for (final Object argument : invocation.getArguments()) {
                if (argument instanceof Packet) {
                    routed.add(((Packet) argument).createCopy());
                }
            }
            return null;
        });
        doReturn(router).when(server).getPacketRouter();
        doReturn(mock(org.jivesoftware.openfire.RoutingTable.class, withSettings().lenient())).when(server).getRoutingTable();
        doReturn(org.jivesoftware.openfire.cluster.NodeID.getInstance(new byte[] {1})).when(server).getNodeID();
        //noinspection deprecation
        XMPPServer.setInstance(server);
    }

    @AfterAll
    public static void stopServer() {
        Fixtures.clearExistingProperties();
    }

    @BeforeEach
    public void configureClusteringAndAFederatedRoom() throws Exception {
        enableClusteringInConfiguration();
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(true);
        MultiUserChatManager.MASTER_KEY.setValue("a-site-key-for-occupant-ids");

        service = new MultiUserChatServiceImpl(1L, "talk", null, false);
        room = new MUCRoom(service, "harbour-" + UUID.randomUUID());
        room.unlock(Affiliation.owner);
        room.setFmucEnabled(true);
        room.setFmucOutboundNode(NORTH);
        room.setFmucOutboundMode(FMUCMode.MasterMaster);
        room.setFmucInboundNodes(Set.of(WEST));
        final Field manager = MultiUserChatServiceImpl.class.getDeclaredField("localMUCRoomManager");
        manager.setAccessible(true);
        final Object localRooms = manager.get(service);
        final Method add = localRooms.getClass().getDeclaredMethod("add", MUCRoom.class);
        add.setAccessible(true);
        add.invoke(localRooms, room);
        routed.clear();
    }

    @AfterEach
    public void tearDown() {
        service.getFmucCoordinator().stop();
        JiveGlobals.deleteXMLProperty(ClusterManager.CLUSTER_PROPERTY_NAME);
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
        routed.clear();
    }

    /**
     * Sets {@code clustering.enabled} in the server's configuration, as an administrator does, and waits until the
     * cluster manager has acted on it. The cluster manager listens for the property: when it is set to true, it
     * reloads the Jive properties (which, without a database, empties them) and then tries to start clustering, which
     * does nothing here as no clustering plugin is installed. Waiting for the reload to finish keeps it from removing
     * the properties that the test sets afterwards.
     */
    private static void enableClusteringInConfiguration() {
        // Loads the cluster manager, so that it listens for the property.
        assertFalse(ClusterManager.isClusteringStarted(), "scenario: clustering must not be started; no clustering plugin is installed");
        JiveGlobals.setProperty(RELOAD_SENTINEL, "true");
        JiveGlobals.setXMLProperty(ClusterManager.CLUSTER_PROPERTY_NAME, "true");
        Awaitility.await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(10))
            .until(() -> JiveGlobals.getProperty(RELOAD_SENTINEL) == null);
        assertTrue(ClusterManager.isClusteringEnabled(), "scenario: clustering must be enabled in the configuration");
        assertFalse(ClusterManager.isClusteringStarted(), "scenario: clustering must not be started; no clustering plugin is installed");
    }

    private void localJoins(final String nickname) throws Exception {
        final JID user = new JID(nickname.toLowerCase(Locale.ROOT) + "@" + Fixtures.XMPP_DOMAIN + "/laptop");
        final Presence join = new Presence();
        join.setFrom(user);
        join.setTo(new JID(room.getJID().getNode(), room.getJID().getDomain(), nickname));
        join.addChildElement("x", FMUCTestHarness.MUC_NS);
        room.joinRoom(nickname, null, null, user, join);
    }

    private List<Packet> joinRequestsToNorth() {
        synchronized (routed) {
            return routed.stream()
                .filter(packet -> packet.getTo() != null && NORTH.equals(packet.getTo().asBareJID()))
                .filter(FMUCTestHarness::isJoinRequest)
                .collect(Collectors.toList());
        }
    }

    /**
     * At start-up the group chat service starts before the clustering plugin starts clustering, and a node that has
     * left a cluster keeps {@code clustering.enabled}. In both cases clustering is enabled but not started, and the
     * room must not federate on its own: a local user who enters it does not make it join its outbound peer, and the
     * room's Federation page is given the reason.
     */
    @Test
    @Tag("fmuc-R81")
    public void testRoomDoesNotFederateWhileClusteringIsEnabledButNotStarted() throws Exception {
        // Act
        localJoins("Ada");

        // Assert: the FMUC send thread sends a join request within moments when one is due; none may come.
        final List<Packet> joinRequests = FMUCTestHarness.awaitFromAnotherThread(this::joinRequestsToNorth, requests -> !requests.isEmpty());
        final String reason = service.getFmucCoordinator().getUnavailableReason(room);
        assertAll(
            () -> assertTrue(joinRequests.isEmpty(), "while clustering is enabled, a local user entering the room does not make it join its outbound peer: " + describe(joinRequests)),
            () -> assertTrue(service.getFmucCoordinator().getFederationStatus(room).isEmpty(), "while clustering is enabled, no federation is under way"),
            () -> assertTrue(reason != null && reason.toLowerCase(Locale.ROOT).contains("cluster"), "while clustering is enabled, the room's Federation page is given a reason that names clustering: " + reason));
    }

    /**
     * When an administrator switches clustering off, the cluster manager stops clustering and the service is told
     * that this node left the cluster ({@link MultiUserChatServiceImpl#leftCluster()}); the room then federates again.
     * The test tells the service itself, as the cluster manager's dispatcher would: without a clustering plugin,
     * clustering never started here, so the cluster manager sends no such event.
     */
    @Test
    @Tag("fmuc-R81")
    public void testRoomFederatesAgainOnceClusteringIsSwitchedOff() throws Exception {
        // Arrange
        localJoins("Ada");

        // Act
        ClusterManager.setClusteringEnabled(false);
        service.leftCluster();

        // Assert
        final List<Packet> joinRequests = FMUCTestHarness.awaitFromAnotherThread(this::joinRequestsToNorth, requests -> !requests.isEmpty());
        assertAll(
            () -> assertFalse(ClusterManager.isClusteringEnabled(), "clustering is no longer enabled in the configuration"),
            () -> assertEquals(1, joinRequests.size(), "once clustering is switched off, the room joins its outbound peer: " + describe(joinRequests)),
            () -> assertNull(service.getFmucCoordinator().getUnavailableReason(room), "once clustering is switched off, the room's Federation page is given no reason"),
            () -> assertEquals(List.of(NORTH), service.getFmucCoordinator().getFederationStatus(room).stream().map(FederationStatus::getPeer).collect(Collectors.toList()),
                "once clustering is switched off, the federation with the outbound peer is under way"));
    }

    /**
     * When an administrator switches clustering off on a server where clustering never started (no clustering plugin,
     * or it failed to start), the cluster manager has no cluster to leave and sends no event. The room must federate
     * again all the same, because the configuration alone kept it from federating.
     */
    @Test
    @Tag("fmuc-R81")
    public void testRoomFederatesAgainWhenClusteringIsSwitchedOffWithoutLeavingACluster() throws Exception {
        // Arrange
        service.getFmucCoordinator().start();
        localJoins("Ada");

        // Act: no cluster event follows, as none is sent here.
        ClusterManager.setClusteringEnabled(false);

        // Assert
        final List<Packet> joinRequests = FMUCTestHarness.awaitFromAnotherThread(this::joinRequestsToNorth, requests -> !requests.isEmpty());
        assertAll(
            () -> assertEquals(1, joinRequests.size(), "once clustering is switched off, the room joins its outbound peer without a cluster event: " + describe(joinRequests)),
            () -> assertNull(service.getFmucCoordinator().getUnavailableReason(room), "once clustering is switched off, the room's Federation page is given no reason"));
    }

    /**
     * When this node joins a cluster in which the room already exists, the service merges this node's occupants into
     * the room that the cluster holds, and the room must then still hold the occupants of the other nodes. The test
     * runs the service's own handling of the join ({@link MultiUserChatServiceImpl#joinedCluster()}) on a cache that
     * holds the cluster's copy of the room, as the cache does once it has been swapped for the clustered one; the
     * node-local map keeps this node's copy, which has only this node's occupant.
     *
     * Not covered without a real cluster: the swap of the cache itself, the cluster tasks that tell the other nodes of
     * this node's occupants, and the events and locks of other nodes in the meantime.
     */
    @Test
    @Tag("fmuc-R81")
    public void testJoiningAClusterKeepsTheOccupantsOfTheOtherNodes() throws Exception {
        // Arrange: this node's copy of the room has Ada; the cluster's copy has Bob, of another node.
        localJoins("Ada");
        // The service is not initialised here, so its occupant manager is not told of joins: tell it of Ada, the
        // occupant of this node, as it would be.
        service.getOccupantManager().registerOccupantJoinedLocally(room.getJID(), room.getOccupantsByNickname("Ada").get(0).getUserAddress(), "Ada");
        final Field managerField = MultiUserChatServiceImpl.class.getDeclaredField("localMUCRoomManager");
        managerField.setAccessible(true);
        final LocalMUCRoomManager manager = (LocalMUCRoomManager) managerField.get(service);

        final MUCRoom inCluster = new MUCRoom(service, room.getName());
        inCluster.unlock(Affiliation.owner);
        inCluster.setFmucEnabled(true);
        inCluster.setFmucOutboundNode(NORTH);
        inCluster.setFmucOutboundMode(FMUCMode.MasterMaster);
        inCluster.setFmucInboundNodes(Set.of(WEST));
        final MUCRoom local = room;
        room = inCluster;
        localJoins("Bob");
        room = local;
        joinTheCluster(manager, inCluster);

        // Act
        service.joinedCluster();

        // Assert
        final MUCRoom held = service.getChatRoom(room.getName());
        assertEquals(Set.of("Ada", "Bob"), held.getOccupants().stream().map(MUCOccupant::getNickname).collect(Collectors.toSet()),
            "after this node joined the cluster, the room that the cluster holds has this node's occupant and the other node's");
    }

    /**
     * Puts the service's room cache into the state in which a cluster join leaves it before the service is told: the
     * cache now holds what the cluster holds (here, only the cluster's copy of the room), while the node-local map of
     * rooms keeps this node's copy. A local cache cannot register listeners for the events of other cluster nodes, so
     * that registration does nothing here.
     */
    @SuppressWarnings("unchecked")
    private static void joinTheCluster(final LocalMUCRoomManager manager, final MUCRoom roomInCluster) throws Exception {
        final CacheWrapper<String, MUCRoom> wrapper = (CacheWrapper<String, MUCRoom>) manager.getROOM_CACHE();
        final Cache<String, MUCRoom> clustered = spy(wrapper.getWrappedCache());
        doReturn("no-listener").when(clustered).addClusteredCacheEntryListener(any(), anyBoolean(), anyBoolean());
        final Method swap = CacheWrapper.class.getDeclaredMethod("setWrappedCache", Cache.class);
        swap.setAccessible(true);
        swap.invoke(wrapper, clustered);
        clustered.clear();
        clustered.put(roomInCluster.getName(), roomInCluster);
    }
}
