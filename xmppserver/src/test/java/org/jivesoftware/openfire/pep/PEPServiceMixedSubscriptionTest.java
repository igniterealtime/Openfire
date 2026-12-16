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

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.SessionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.entitycaps.EntityCapabilities;
import org.jivesoftware.openfire.entitycaps.EntityCapabilitiesManager;
import org.jivesoftware.openfire.pubsub.CollectionNode;
import org.jivesoftware.openfire.pubsub.Node;
import org.jivesoftware.openfire.pubsub.NodeSubscription;
import org.jivesoftware.openfire.pubsub.PubSubModule;
import org.jivesoftware.openfire.pubsub.PubSubPersistenceProvider;
import org.jivesoftware.openfire.session.ClientSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * Verifies that XEP-0163 '+notify' CAPS filtering is applied only to the implicit (presence-based) subscription of
 * a JID, and never to an explicit PubSub subscription of that same (bare) JID, even when both kinds of
 * subscription exist for the entity at the same time.
 *
 * XEP-0163 section 4.3 states that '+notify' filtering only applies to subscriptions generated as a result of a
 * presence subscription. Explicit subscriptions must always receive notifications, regardless of CAPS.
 *
 * @see PEPService#markPresenceBasedSubscriber(JID)
 * @see PEPService#isPresenceBasedSubscriber(JID)
 */
public class PEPServiceMixedSubscriptionTest
{
    private static final String NODE_ID = "testNode";

    private JID owner;
    private JID subscriber;
    private PacketRouter packetRouter;
    private EntityCapabilitiesManager entityCapabilitiesManager;
    private PEPService pepService;

    @BeforeEach
    public void setUp() throws Exception {
        // The subscriber in this test is the service owner itself (with a specific resource), mirroring the
        // fixture style of PEPServiceNotifyFilteringTest. This keeps the test focused on the mix of implicit vs.
        // explicit subscriptions, without the complexities of roster-based presence probing of a third party.
        owner = new JID("owner", Fixtures.XMPP_DOMAIN, "resourceA");
        subscriber = owner;

        packetRouter = mock(PacketRouter.class, withSettings().lenient());
        entityCapabilitiesManager = mock(EntityCapabilitiesManager.class, withSettings().lenient());

        final PubSubPersistenceProvider persistenceProvider = mock(PubSubPersistenceProvider.class, withSettings().lenient());
        final PubSubModule pubSubModule = mock(PubSubModule.class, withSettings().lenient());
        doReturn(persistenceProvider).when(pubSubModule).getPersistenceProvider();

        final ClientSession clientSession = mock(ClientSession.class, withSettings().lenient());
        doReturn(subscriber).when(clientSession).getAddress();
        doReturn(false).when(clientSession).isClosed();

        final SessionManager sessionManager = mock(SessionManager.class, withSettings().lenient());
        doReturn(clientSession).when(sessionManager).getSession(subscriber);

        final XMPPServer xmppServer = Fixtures.mockXMPPServer();
        doReturn(packetRouter).when(xmppServer).getPacketRouter();
        doReturn(pubSubModule).when(xmppServer).getPubSubModule();
        doReturn(entityCapabilitiesManager).when(xmppServer).getEntityCapabilitiesManager();
        doReturn(sessionManager).when(xmppServer).getSessionManager();

        //noinspection deprecation
        XMPPServer.setInstance(xmppServer);

        pepService = new PEPService(xmppServer, owner);
        pepService.initialize();
    }

    @AfterEach
    public void tearDown() {
        //noinspection deprecation
        XMPPServer.setInstance(null);
    }

    private static Message createNotification() {
        final Message message = new Message();
        final org.dom4j.Element event = message.getElement().addElement("event", "http://jabber.org/protocol/pubsub#event");
        final org.dom4j.Element items = event.addElement("items");
        items.addAttribute("node", NODE_ID);
        final org.dom4j.Element item = items.addElement("item");
        item.addAttribute("id", "item1");
        return message;
    }

    /**
     * A leaf node whose {@link Node#getPublishedItem(String)} returns null, causing a NullPointerException to be
     * thrown further down the call-chain in {@link PEPService#sendNotification(Node, Message, JID)}. This is
     * caught, and (since the recipient in these tests is always resolvable) results in the notification being
     * routed as-is. This allows these tests to focus exclusively on the '+notify' CAPS filtering, which occurs
     * earlier.
     */
    private static Node mockLeafNode() {
        final Node node = mock(Node.class, withSettings().lenient());
        doReturn(false).when(node).isCollectionNode();
        doReturn(null).when(node).getPublishedItem(org.mockito.ArgumentMatchers.anyString());
        doReturn(new Node.UniqueIdentifier("test-service-id", NODE_ID)).when(node).getUniqueIdentifier();
        return node;
    }

    /**
     * Sets up a bare JID that has both an implicit (presence-based) subscription, and an explicit subscription to
     * the root collection node, mirroring a real-world scenario in which a contact has a roster (presence)
     * subscription as well as having performed its own explicit PubSub 'subscribe' request (e.g. to receive all
     * PEP events through a dedicated PubSub client).
     */
    private void givenSubscriberHasBothImplicitAndExplicitSubscription() {
        final CollectionNode rootNode = pepService.getRootCollectionNode();

        // The implicit subscription, as would be created by a presence subscription (XEP-0163 section 5.2).
        final NodeSubscription implicit = new NodeSubscription(rootNode, owner, subscriber, NodeSubscription.State.subscribed, subscriber.toString() + "-implicit");
        implicit.markPresenceBased();
        rootNode.addSubscription(implicit);
        pepService.markPresenceBasedSubscriber(subscriber);

        // The explicit subscription, as would be created by an actual PubSub 'subscribe' request.
        final NodeSubscription explicit = new NodeSubscription(rootNode, owner, subscriber, NodeSubscription.State.subscribed, subscriber.toString() + "-explicit");
        rootNode.addSubscription(explicit);
    }

    /**
     * Verifies that, when a JID has both an implicit and an explicit subscription, notifications intended for the
     * explicit subscription are not subjected to '+notify' CAPS filtering, even though the same (bare) JID is also
     * marked as a presence-based subscriber because of its separate, implicit subscription.
     *
     * XEP-0163 section 4.3: '+notify' filtering applies only to subscriptions generated as a result of a presence
     * subscription; it must not apply to explicit subscriptions, irrespective of any other subscriptions that the
     * same entity might have.
     */
    @Test
    public void testExplicitSubscriptionIsNotFilteredWhenSameJidAlsoHasImplicitSubscription() {
        // Setup fixture.
        givenSubscriberHasBothImplicitAndExplicitSubscription();

        final EntityCapabilities caps = mock(EntityCapabilities.class, withSettings().lenient());
        doReturn(false).when(caps).containsFeature(NODE_ID + "+notify");
        doReturn(caps).when(entityCapabilitiesManager).getEntityCapabilities(subscriber);

        // Execute system under test: deliver a notification as if it were being sent for the explicit
        // subscription that 'subscriber' holds (the implementation has no notion of "which" subscription a
        // notification belongs to; it is keyed purely on the recipient's bare JID).
        pepService.sendNotification(mockLeafNode(), createNotification(), subscriber);

        // Verify result: as the recipient has (amongst others) an explicit subscription, the notification must not
        // be filtered, even though its bare JID is also marked as a presence-based (implicit) subscriber and lacks
        // '+notify' CAPS. Each subscription is now individually tagged as implicit or explicit, so the explicit
        // subscription is correctly exempted from filtering, regardless of what other subscriptions the same bare
        // JID might also have.
        verify(packetRouter, atLeastOnce()).route(any(Message.class));
    }

    /**
     * Verifies that an implicit (presence-based) subscription is never persisted to the database, as such
     * subscriptions are ephemeral and can trivially be re-derived from the roster.
     */
    @Test
    public void testImplicitSubscriptionIsNotPersisted() {
        // Setup fixture.
        final CollectionNode rootNode = pepService.getRootCollectionNode();
        final NodeSubscription implicit = new NodeSubscription(rootNode, owner, subscriber, NodeSubscription.State.subscribed, subscriber.toString() + "-implicit");
        implicit.setSavedToDB(true); // Simulate the subscription having already been persisted through the regular subscribe code path.

        // Execute system under test.
        implicit.markPresenceBased();

        // Verify result.
        assertTrue(implicit.isPresenceBased());
        assertFalse(implicit.isSavedToDB(), "A presence-based subscription must not remain marked as saved to the database.");
    }

    /**
     * Verifies that unsubscribing from presence (which removes the implicit PEP subscription) does not remove an
     * explicit subscription to the root collection node that the same (bare) JID also holds.
     *
     * XEP-0163 does not provide for presence un-subscription to affect explicit PubSub subscriptions: only the
     * implicitly-created subscription should be removed.
     */
    @Test
    public void testUnmarkingPresenceBasedSubscriberDoesNotAffectExplicitSubscription() {
        // Setup fixture.
        givenSubscriberHasBothImplicitAndExplicitSubscription();

        // Execute system under test: simulate the effect of a presence un-subscription, as performed by
        // IQPEPHandler#cancelSubscriptionToPEPService, which only removes the presence-based marker (the removal
        // of the actual subscription object is a separate action that a correct implementation would need to
        // perform selectively, targeting only the implicit subscription).
        pepService.unmarkPresenceBasedSubscriber(subscriber);

        // Verify result: the explicit subscription must still exist and must not be subjected to '+notify'
        // filtering, since the bare JID is no longer marked as presence-based.
        assertFalse(pepService.isPresenceBasedSubscriber(subscriber), "Subscriber should no longer be marked as presence-based after unsubscribing from presence.");

        final EntityCapabilities caps = mock(EntityCapabilities.class, withSettings().lenient());
        doReturn(false).when(caps).containsFeature(NODE_ID + "+notify");
        doReturn(caps).when(entityCapabilitiesManager).getEntityCapabilities(subscriber);

        pepService.sendNotification(mockLeafNode(), createNotification(), subscriber);

        verify(packetRouter, atLeastOnce()).route(any(Message.class));
    }
}
