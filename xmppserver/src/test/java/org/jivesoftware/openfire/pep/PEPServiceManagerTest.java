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
package org.jivesoftware.openfire.pep;

import org.awaitility.Awaitility;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.SessionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.entitycaps.EntityCapabilitiesManager;
import org.jivesoftware.openfire.pubsub.CollectionNode;
import org.jivesoftware.openfire.pubsub.DefaultNodeConfiguration;
import org.jivesoftware.openfire.pubsub.LeafNode;
import org.jivesoftware.openfire.pubsub.Node;
import org.jivesoftware.openfire.pubsub.NodeSubscription;
import org.jivesoftware.openfire.pubsub.PubSubModule;
import org.jivesoftware.openfire.pubsub.PubSubPersistenceProvider;
import org.jivesoftware.openfire.roster.Roster;
import org.jivesoftware.openfire.roster.RosterItem;
import org.jivesoftware.openfire.roster.RosterManager;
import org.jivesoftware.util.CacheableOptional;
import org.jivesoftware.util.cache.Cache;
import org.jivesoftware.util.cache.CacheFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * Verifies that {@link PEPServiceManager} correctly accounts for presence-based (implicit) root subscriptions,
 * which, unlike explicit subscriptions, are never persisted to the database (they're ephemeral, and can trivially
 * be re-derived from the roster).
 *
 * @see PEPServiceManager#getPEPService(JID, boolean)
 * @see PEPServiceManager#findSubscribedNodes(JID, String)
 */
public class PEPServiceManagerTest
{
    private JID owner;
    private JID contact;
    private PubSubPersistenceProvider persistenceProvider;
    private RosterManager rosterManager;
    private IQPEPHandler handler;

    @BeforeEach
    public void setUp() throws Exception
    {
        CacheFactory.initialize();

        owner = new JID("owner", Fixtures.XMPP_DOMAIN, null);
        contact = new JID("contact", Fixtures.XMPP_DOMAIN, null);

        final PacketRouter packetRouter = mock(PacketRouter.class, withSettings().lenient());
        final EntityCapabilitiesManager entityCapabilitiesManager = mock(EntityCapabilitiesManager.class, withSettings().lenient());

        persistenceProvider = mock(PubSubPersistenceProvider.class, withSettings().lenient());
        final PubSubModule pubSubModule = mock(PubSubModule.class, withSettings().lenient());
        doReturn(persistenceProvider).when(pubSubModule).getPersistenceProvider();

        final SessionManager sessionManager = mock(SessionManager.class, withSettings().lenient());
        doReturn(false).when(sessionManager).isAnonymousClientSession(any(JID.class));

        // 'contact' is subscribed to the presence of 'owner', which is a precondition for the presence-access
        // model (used by default on PEP nodes) to allow 'contact' to retrieve items.
        final RosterItem rosterItem = mock(RosterItem.class, withSettings().lenient());
        doReturn(contact).when(rosterItem).getJid();
        doReturn(RosterItem.SUB_BOTH).when(rosterItem).getSubStatus();
        final Roster roster = mock(Roster.class, withSettings().lenient());
        doReturn(Collections.singletonList(rosterItem)).when(roster).getRosterItems();
        doReturn(rosterItem).when(roster).getRosterItem(contact);
        rosterManager = mock(RosterManager.class, withSettings().lenient());
        doReturn(roster).when(rosterManager).getRoster(owner.getNode());

        final XMPPServer xmppServer = Fixtures.mockXMPPServer();
        doReturn(packetRouter).when(xmppServer).getPacketRouter();
        doReturn(pubSubModule).when(xmppServer).getPubSubModule();
        doReturn(entityCapabilitiesManager).when(xmppServer).getEntityCapabilitiesManager();
        doReturn(sessionManager).when(xmppServer).getSessionManager();
        doReturn(rosterManager).when(xmppServer).getRosterManager();

        handler = new IQPEPHandler();
        doReturn(handler).when(xmppServer).getIQPEPHandler();

        //noinspection deprecation
        XMPPServer.setInstance(xmppServer);

        handler.initialize(xmppServer);
        handler.getServiceManager().start();
    }

    @AfterEach
    public void tearDown()
    {
        //noinspection deprecation
        XMPPServer.setInstance(null);
    }

    @SuppressWarnings("unchecked")
    private static void registerPepService(final PEPServiceManager manager, final PEPService service) throws Exception
    {
        final Field field = PEPServiceManager.class.getDeclaredField("pepServices");
        field.setAccessible(true);
        final Cache<JID, CacheableOptional<PEPService>> cache = (Cache<JID, CacheableOptional<PEPService>>) field.get(manager);
        cache.put(service.getAddress().asBareJID(), CacheableOptional.of(service));
    }

    /**
     * Verifies that, when a PEP service gets restored from the database (eg: after a server restart, or because
     * its cache entry was evicted), the roster-derived, presence-based root subscriptions that it previously had
     * are rebuilt, rather than being permanently lost (as they're never persisted to the database in the first
     * place, being ephemeral).
     */
    @Test
    public void testGetPEPServiceRestoredFromDatabaseRebuildsPresenceBasedRootSubscriptions() throws Exception
    {
        // Setup fixture: simulate a PEP service that is not (yet) present in the in-memory cache, but that can be
        // loaded from the database (as would be the case right after a server restart).
        final PEPService pepService = new PEPService(XMPPServer.getInstance(), owner);
        doReturn(pepService).when(persistenceProvider).loadPEPServiceFromDB(owner);

        // Execute system under test.
        final PEPService restored = handler.getServiceManager().getPEPService(owner, false);

        // Verify results.
        assertEquals(pepService, restored, "Precondition failed: the service loaded from the database should have been returned.");
        final CollectionNode rootNode = restored.getRootCollectionNode();
        // Subscription creation is processed asynchronously (see PubSubEngine#subscribeNode), so await it.
        Awaitility.await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
            final Collection<NodeSubscription> subscriptions = rootNode.getSubscriptionsByJID(contact);
            assertEquals(1, subscriptions.size(), "Expected the roster-derived subscription for 'contact' to have been rebuilt upon restoring the service from the database.");
            assertTrue(subscriptions.iterator().next().isPresenceBased(), "Expected the rebuilt subscription to be tagged as presence-based.");
        });
    }

    /**
     * Verifies that {@link PEPServiceManager#findSubscribedNodes(JID, String)} includes a leaf node for which the
     * entity only holds an active, presence-based (and therefore non-persisted) root subscription, rather than
     * relying exclusively on the database-backed lookup (which would never find such a subscription).
     */
    @Test
    public void testFindSubscribedNodesIncludesEphemeralPresenceBasedRootSubscription() throws Exception
    {
        // Setup fixture: a PEP service, registered in the manager's in-memory cache, with a leaf node and an
        // active, presence-based (and therefore non-persisted) root subscription held by 'contact'.
        final PEPService pepService = new PEPService(XMPPServer.getInstance(), owner);
        pepService.initialize();
        registerPepService(handler.getServiceManager(), pepService);

        final CollectionNode rootNode = pepService.getRootCollectionNode();
        // Use the real subscription-creation code path (as a presence-originated request), so that the resulting
        // subscription is accompanied by a matching affiliate, exactly as a genuine presence subscription would.
        rootNode.createSubscription(null, contact.asBareJID(), contact, false, null, true);
        assertEquals(1, rootNode.getSubscriptionsByJID(contact).size(), "Precondition failed: the implicit root subscription should have been created.");
        assertTrue(rootNode.getSubscriptionsByJID(contact).iterator().next().isPresenceBased(), "Precondition failed: the root subscription should be presence-based.");

        final String nodeId = "urn:xmpp:test:leaf";
        final DefaultNodeConfiguration defaultConfig = pepService.getDefaultNodeConfiguration(true);
        final LeafNode leafNode = new LeafNode(pepService.getUniqueIdentifier(), rootNode, nodeId, owner, defaultConfig);
        leafNode.addOwner(owner);
        leafNode.saveToDB();

        // The database-backed lookup would never find the ephemeral, presence-based root subscription.
        doReturn(Collections.emptySet()).when(persistenceProvider).findDirectlySubscribedNodes(contact);

        // Execute system under test.
        final Set<Node> found = handler.getServiceManager().findSubscribedNodes(contact, nodeId);

        // Verify results.
        assertEquals(1, found.size(), "Expected the leaf node to be found through the ephemeral, presence-based root subscription, even though it is not persisted to the database.");
        assertEquals(leafNode.getUniqueIdentifier(), found.iterator().next().getUniqueIdentifier(), "Expected the found node to be the leaf node that 'contact' is (implicitly) subscribed to.");
    }
}
