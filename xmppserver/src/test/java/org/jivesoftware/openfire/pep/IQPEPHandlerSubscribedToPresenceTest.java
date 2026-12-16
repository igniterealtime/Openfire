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
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * Verifies that {@link IQPEPHandler#subscribedToPresence(JID, JID)} correctly reconciles pre-existing, explicit
 * PubSub subscriptions when a new implicit (presence-based) subscription is created for the same (bare) JID.
 *
 * XEP-0163 section 5.2 specifies that an implicit subscription is created as a result of a presence subscription.
 * Since this new, implicit subscription would otherwise duplicate the delivery of notifications that an explicit
 * subscription to the same node(s) already provides, the implementation is expected to cancel any pre-existing
 * explicit subscription for the same entity.
 *
 * @see IQPEPHandler#subscribedToPresence(JID, JID)
 */
public class IQPEPHandlerSubscribedToPresenceTest
{
    private JID owner;
    private JID subscriber;
    private PEPService pepService;
    private IQPEPHandler handler;

    @BeforeEach
    public void setUp() throws Exception
    {
        CacheFactory.initialize();

        owner = new JID("owner", Fixtures.XMPP_DOMAIN, null);
        subscriber = new JID("subscriber", Fixtures.XMPP_DOMAIN, null);

        final PacketRouter packetRouter = mock(PacketRouter.class, withSettings().lenient());
        final EntityCapabilitiesManager entityCapabilitiesManager = mock(EntityCapabilitiesManager.class, withSettings().lenient());

        final PubSubPersistenceProvider persistenceProvider = mock(PubSubPersistenceProvider.class, withSettings().lenient());
        final PubSubModule pubSubModule = mock(PubSubModule.class, withSettings().lenient());
        doReturn(persistenceProvider).when(pubSubModule).getPersistenceProvider();

        final SessionManager sessionManager = mock(SessionManager.class, withSettings().lenient());
        doReturn(false).when(sessionManager).isAnonymousClientSession(any(JID.class));

        // The 'subscriber' is subscribed to the presence of 'owner', which is a precondition for the
        // presence-access model (used by default on PEP nodes) to allow the subscription to be created.
        final RosterItem rosterItem = mock(RosterItem.class, withSettings().lenient());
        doReturn(RosterItem.SUB_BOTH).when(rosterItem).getSubStatus();
        final Roster roster = mock(Roster.class, withSettings().lenient());
        doReturn(rosterItem).when(roster).getRosterItem(subscriber);
        final RosterManager rosterManager = mock(RosterManager.class, withSettings().lenient());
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

        pepService = new PEPService(xmppServer, owner);
        pepService.initialize();

        handler.initialize(xmppServer);
        handler.getServiceManager().start();

        // Register the PEPService in the manager's cache, bypassing the (heavier) auto-create code path, which
        // requires a registered, local user.
        registerPepService(handler.getServiceManager(), pepService);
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
     * Verifies that a pre-existing explicit subscription to the root collection node is cancelled when a new,
     * implicit (presence-based) subscription is created for the same JID.
     */
    @Test
    public void testSubscribedToPresenceCancelsPreExistingExplicitRootSubscription() throws Exception
    {
        // Setup fixture: an explicit subscription to the root node already exists for 'subscriber' (e.g. it
        // previously performed an explicit PubSub 'subscribe' request to the root node).
        final CollectionNode rootNode = pepService.getRootCollectionNode();
        final NodeSubscription explicitRoot = new NodeSubscription(rootNode, subscriber.asBareJID(), subscriber, NodeSubscription.State.subscribed, "explicit-root-subscription");
        rootNode.addSubscription(explicitRoot);
        assertEquals(1, rootNode.getSubscriptionsByJID(subscriber).size(), "Precondition failed: the explicit root subscription should have been registered.");

        // Execute system under test: a presence subscription is established, which ought to create a new,
        // implicit subscription, and reconcile any pre-existing explicit one(s).
        handler.subscribedToPresence(subscriber, owner);

        // Verify result: eventually, exactly one subscription should remain for 'subscriber': the new, implicit
        // one. The old, explicit root subscription must have been cancelled, to avoid duplicate notifications.
        Awaitility.await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
            final java.util.Collection<NodeSubscription> subscriptions = rootNode.getSubscriptionsByJID(subscriber);
            assertEquals(1, subscriptions.size(), "Expected the pre-existing explicit root subscription to have been cancelled/reconciled, leaving only the new, implicit subscription.");
            final NodeSubscription remaining = subscriptions.iterator().next();
            assertTrue(remaining.isPresenceBased(), "The remaining subscription should be the new, implicit (presence-based) one.");
        });
    }

    /**
     * Verifies that a pre-existing, explicit subscription of type 'items' to the root collection node is retained
     * (not cancelled) when a presence subscription is established for the same JID, as the subscription request
     * made on behalf of the new, implicit subscription is treated as a duplicate of the pre-existing one (since
     * multi-subscribe is disabled by default), rather than resulting in the creation of a distinct, new subscription.
     */
    @Test
    public void testSubscribedToPresenceRetainsPreExistingItemsRootSubscriptionOnDuplicate() throws Exception
    {
        // Setup fixture: an explicit subscription of type 'items' to the root node already exists for 'subscriber'
        // (e.g. it previously performed an explicit PubSub 'subscribe' request to the root node, requesting items).
        final CollectionNode rootNode = pepService.getRootCollectionNode();
        final NodeSubscription explicitItemsRoot = new NodeSubscription(rootNode, subscriber.asBareJID(), subscriber, NodeSubscription.State.subscribed, "explicit-items-root-subscription");
        final org.dom4j.Element xElement = org.dom4j.DocumentHelper.createElement(org.dom4j.QName.get("x", "jabber:x:data"));
        final org.xmpp.forms.DataForm typeForm = new org.xmpp.forms.DataForm(xElement);
        final org.xmpp.forms.FormField typeField = typeForm.addField();
        typeField.setVariable("pubsub#subscription_type");
        typeField.addValue("items");
        explicitItemsRoot.configure(null, typeForm);
        rootNode.addSubscription(explicitItemsRoot);
        assertEquals(1, rootNode.getSubscriptionsByJID(subscriber).size(), "Precondition failed: the explicit, items-type root subscription should have been registered.");

        // Execute system under test: a presence subscription is established. The resulting subscription request
        // duplicates the pre-existing 'items' subscription, so no new subscription is created.
        handler.subscribedToPresence(subscriber, owner);

        // Verify result: the pre-existing 'items' subscription must still be present, and must not have been
        // cancelled by the reconciliation logic that runs after the (duplicate) subscription request.
        Awaitility.await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
            final java.util.Collection<NodeSubscription> subscriptions = rootNode.getSubscriptionsByJID(subscriber);
            assertEquals(1, subscriptions.size(), "Expected the pre-existing, items-type root subscription to have been retained, as the subscription request duplicated it.");
            final NodeSubscription remaining = subscriptions.iterator().next();
            assertEquals(explicitItemsRoot.getID(), remaining.getID(), "The remaining subscription should be the pre-existing, items-type subscription, not a new one.");
        });
    }

    /**
     * Verifies that a pre-existing explicit subscription to a leaf (non-root) node is cancelled when a new,
     * implicit (presence-based) subscription to the root node is created for the same JID. This is the
     * counterpart of {@link #testSubscribedToPresenceCancelsPreExistingExplicitRootSubscription()}: this scenario
     * was already known to work prior to this test being added, and is included here to document (and guard
     * against regression of) the existing, correct behavior.
     */
    @Test
    public void testSubscribedToPresenceCancelsPreExistingExplicitLeafSubscription() throws Exception
    {
        // Setup fixture: a leaf node, with an explicit subscription held by 'subscriber'.
        final DefaultNodeConfiguration defaultConfig = pepService.getDefaultNodeConfiguration(true);
        final LeafNode leafNode = new LeafNode(pepService.getUniqueIdentifier(), pepService.getRootCollectionNode(), "urn:xmpp:test:leaf", owner, defaultConfig);
        leafNode.saveToDB(); // registers the node with the service and its parent, as a real 'create' request would.

        final NodeSubscription explicitLeaf = new NodeSubscription(leafNode, subscriber.asBareJID(), subscriber, NodeSubscription.State.subscribed, "explicit-leaf-subscription");
        leafNode.addSubscription(explicitLeaf);
        assertEquals(1, leafNode.getSubscriptionsByJID(subscriber).size(), "Precondition failed: the explicit leaf subscription should have been registered.");

        // Execute system under test.
        handler.subscribedToPresence(subscriber, owner);

        // Verify result: the explicit leaf subscription must have been cancelled, since the entity is now
        // subscribed to the entire PEP service through the (new) root-level, implicit subscription.
        Awaitility.await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
            assertEquals(0, leafNode.getSubscriptionsByJID(subscriber).size(), "The pre-existing, explicit leaf subscription should have been cancelled.")
        );
    }
}
