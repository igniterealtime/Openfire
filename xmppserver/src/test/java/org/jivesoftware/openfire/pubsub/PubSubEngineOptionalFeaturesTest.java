/*
 * Copyright (C) 2025-2026 Ignite Realtime Foundation. All rights reserved.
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
package org.jivesoftware.openfire.pubsub;

import org.dom4j.Element;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.pubsub.models.AccessModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.PacketError;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies behavior of {@link PubSubEngine} for error conditions and (optional) features of XEP-0060 that are
 * not covered by {@link PubSubEngineTest}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class PubSubEngineOptionalFeaturesTest
{
    private static final String NS = "http://jabber.org/protocol/pubsub";
    private static final String NS_OWNER = "http://jabber.org/protocol/pubsub#owner";
    private static final String NS_ERRORS = "http://jabber.org/protocol/pubsub#errors";

    private final JID user = new JID("user", "example.org", "res");

    private final PacketRouter mockRouter = Mockito.mock(PacketRouter.class);
    private final PubSubEngine engine = new PubSubEngine(mockRouter);
    private final PubSubService mockService = Mockito.mock(PubSubService.class);

    private IQ build(final IQ.Type type, final String namespace, final String action, final JID from, final String... attributes)
    {
        final IQ iq = new IQ(type);
        iq.setFrom(from);
        final Element pubsub = iq.setChildElement("pubsub", namespace);
        final Element actionElement = pubsub.addElement(action);
        for (int i = 0; i < attributes.length; i += 2) {
            actionElement.addAttribute(attributes[i], attributes[i + 1]);
        }
        return iq;
    }

    private IQ capture()
    {
        final ArgumentCaptor<IQ> captor = ArgumentCaptor.forClass(IQ.class);
        Mockito.verify(mockRouter).route(captor.capture());
        return captor.getValue();
    }

    private void assertError(final IQ response, final PacketError.Condition condition, final String pubsubCondition)
    {
        assertEquals(IQ.Type.error, response.getType());
        assertEquals(condition, response.getError().getCondition());
        if (pubsubCondition != null) {
            final Element detail = response.getError().getElement().element(pubsubCondition);
            assertNotNull(detail, "Expected pubsub error condition '" + pubsubCondition + "'");
            assertEquals(NS_ERRORS, detail.getNamespaceURI());
        }
    }

    /**
     * XEP-0060 §6.1.3.1: If the 'jid' attribute is missing from a subscription request, the service MUST return a
     * &lt;bad-request/&gt; error (the XEP lists the 'jid-required' pubsub-specific condition for unsubscribe/options).
     */
    @Test
    public void testSubscribeWithoutJidReturnsBadRequest() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS, "subscribe", user, "node", "n");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.bad_request, "jid-required");
    }

    /**
     * XEP-0060 §6.1.3.1: If the JID in the 'jid' attribute does not match the bare JID of the requester (and the
     * requester is not a trusted proxy), the service MUST return a &lt;bad-request/&gt; error with 'invalid-jid'.
     */
    @Test
    public void testSubscribeWithMismatchedJidReturnsInvalidJid() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS, "subscribe", user, "node", "n", "jid", "other@example.org");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.bad_request, "invalid-jid");
    }

    /**
     * XEP-0060 §6.1.3.2: Subscribing to a non-existent node MUST result in &lt;item-not-found/&gt;.
     */
    @Test
    public void testSubscribeToNonExistentNodeReturnsItemNotFound() throws Exception
    {
        Mockito.when(mockService.getNode("n")).thenReturn(null);
        final IQ iq = build(IQ.Type.set, NS, "subscribe", user, "node", "n", "jid", user.toBareJID());

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.item_not_found, null);
    }

    /**
     * XEP-0060 §6.1.3.3: If the node has a 'whitelist' access model and the requester is not on the whitelist, the
     * service MUST return a &lt;not-allowed/&gt; error with a 'closed-node' pubsub condition.
     */
    @Test
    public void testSubscribeToWhitelistNodeReturnsNotAllowedClosedNode() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.getAccessModel()).thenReturn(AccessModel.whitelist);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS, "subscribe", user, "node", "n", "jid", user.toBareJID());

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.not_allowed, "closed-node");
    }

    /**
     * XEP-0060 §6.1.3.4: If the node has a 'presence' access model and the requester has no presence subscription to
     * the node owner, the service MUST return &lt;not-authorized/&gt; with 'presence-subscription-required'.
     */
    @Test
    public void testSubscribeToPresenceNodeWithoutPresenceSubscriptionReturnsNotAuthorized() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.getAccessModel()).thenReturn(AccessModel.presence);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS, "subscribe", user, "node", "n", "jid", user.toBareJID());

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.not_authorized, "presence-subscription-required");
    }

    /**
     * XEP-0060 §6.2.3.1: If the 'jid' attribute is missing in an unsubscribe request, the service MUST return a
     * &lt;bad-request/&gt; error with 'jid-required'.
     */
    @Test
    public void testUnsubscribeWithoutJidReturnsJidRequired() throws Exception
    {
        final IQ iq = build(IQ.Type.set, NS, "unsubscribe", user, "node", "n");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.bad_request, "jid-required");
    }

    /**
     * XEP-0060 §6.2.3.2: Unsubscribing from a non-existent node MUST result in &lt;item-not-found/&gt;.
     */
    @Test
    public void testUnsubscribeFromNonExistentNodeReturnsItemNotFound() throws Exception
    {
        Mockito.when(mockService.getNode("n")).thenReturn(null);
        final IQ iq = build(IQ.Type.set, NS, "unsubscribe", user, "node", "n", "jid", user.toBareJID());

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.item_not_found, null);
    }

    /**
     * XEP-0060 §6.2.3.3: If the requesting entity has multiple subscriptions to the node but does not specify a
     * subid, the service MUST return &lt;bad-request/&gt; with 'subid-required'.
     */
    @Test
    public void testUnsubscribeWithMultipleSubscriptionsAndNoSubidReturnsSubidRequired() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.getSubscriptionsByJID(Mockito.any(JID.class)))
                .thenReturn(List.of(Mockito.mock(NodeSubscription.class), Mockito.mock(NodeSubscription.class)));
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS, "unsubscribe", user, "node", "n", "jid", user.toBareJID());

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.bad_request, "subid-required");
    }

    /**
     * XEP-0060 §6.2.3.2: If the requesting entity is not subscribed, the service MUST return
     * &lt;unexpected-request/&gt; with 'not-subscribed'.
     */
    @Test
    public void testUnsubscribeWithoutSubscriptionReturnsNotSubscribed() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.getSubscriptionsByJID(Mockito.any(JID.class))).thenReturn(List.of());
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS, "unsubscribe", user, "node", "n", "jid", user.toBareJID());

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.unexpected_request, "not-subscribed");
    }

    /**
     * XEP-0060 §6.2.3.5: If the specified subid does not exist, the service MUST return &lt;not-acceptable/&gt; with
     * 'invalid-subid'.
     */
    @Test
    public void testUnsubscribeWithUnknownSubidReturnsInvalidSubid() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.getSubscription("bogus")).thenReturn(null);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS, "unsubscribe", user, "node", "n", "jid", user.toBareJID(), "subid", "bogus");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.not_acceptable, "invalid-subid");
    }

    /**
     * XEP-0060 §6.2.3.4: If the requester is not allowed to cancel the subscription (it belongs to another entity),
     * the service MUST return &lt;forbidden/&gt; (spec text: not-authorized for unprivileged cases).
     */
    @Test
    public void testUnsubscribeOfSomeoneElsesSubscriptionIsRejected() throws Exception
    {
        final JID victim = new JID("victim", "example.org", null);
        final NodeSubscription subscription = Mockito.mock(NodeSubscription.class);
        Mockito.when(subscription.getJID()).thenReturn(victim);
        Mockito.when(subscription.canModify(user)).thenReturn(false);
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isSubscriptionEnabled()).thenReturn(true);
        Mockito.when(node.getSubscriptionsByJID(Mockito.any(JID.class))).thenReturn(List.of(subscription));
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS, "unsubscribe", user, "node", "n", "jid", victim.toBareJID());

        engine.process(mockService, iq);

        final IQ response = capture();
        assertEquals(IQ.Type.error, response.getType());
        assertEquals(PacketError.Condition.forbidden, response.getError().getCondition());
        Mockito.verify(node, Mockito.never()).cancelSubscription(Mockito.any(NodeSubscription.class));
    }

    /**
     * XEP-0060 §7.2.3.1 (persistent-items): Retracting an item from a node that does not persist items MUST result
     * in &lt;feature-not-implemented/&gt; with an 'unsupported' condition for 'persistent-items'.
     */
    @Test
    public void testRetractFromNodeWithoutPersistentItemsReturnsUnsupported() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isItemRequired()).thenReturn(false);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS, "retract", user, "node", "n");
        iq.getChildElement().element("retract").addElement("item").addAttribute("id", "i1");

        engine.process(mockService, iq);

        final IQ response = capture();
        assertError(response, PacketError.Condition.feature_not_implemented, "unsupported");
        assertEquals("persistent-items", response.getError().getElement().element("unsupported").attributeValue("feature"));
    }

    /**
     * XEP-0060 §7.2.3.4: A retract request without an &lt;item/&gt; element MUST result in &lt;bad-request/&gt; with
     * 'item-required'.
     */
    @Test
    public void testRetractWithoutItemReturnsItemRequired() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS, "retract", user, "node", "n");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.bad_request, "item-required");
    }

    /**
     * XEP-0060 §7.2.3.4: Retracting an item that does not exist MUST result in &lt;item-not-found/&gt;.
     */
    @Test
    public void testRetractNonExistentItemReturnsItemNotFound() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isItemRequired()).thenReturn(true);
        Mockito.when(node.getPublishedItem("i1")).thenReturn(null);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS, "retract", user, "node", "n");
        iq.getChildElement().element("retract").addElement("item").addAttribute("id", "i1");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.item_not_found, null);
    }

    /**
     * XEP-0060 §7.2.3.3: A requester that is not allowed to delete the item MUST be rejected with
     * &lt;forbidden/&gt;, and the item must not be deleted.
     */
    @Test
    public void testRetractWithoutPrivilegesReturnsForbidden() throws Exception
    {
        final PublishedItem item = Mockito.mock(PublishedItem.class);
        Mockito.when(item.canDelete(user)).thenReturn(false);
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isItemRequired()).thenReturn(true);
        Mockito.when(node.getPublishedItem("i1")).thenReturn(item);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS, "retract", user, "node", "n");
        iq.getChildElement().element("retract").addElement("item").addAttribute("id", "i1");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.forbidden, null);
        Mockito.verify(node, Mockito.never()).deleteItems(Mockito.anyList());
    }

    /**
     * XEP-0060 §7.2.2: A successful retract returns an IQ result and deletes the item.
     */
    @Test
    public void testRetractExistingItemSucceeds() throws Exception
    {
        final PublishedItem item = Mockito.mock(PublishedItem.class);
        Mockito.when(item.canDelete(user)).thenReturn(true);
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isItemRequired()).thenReturn(true);
        Mockito.when(node.getPublishedItem("i1")).thenReturn(item);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS, "retract", user, "node", "n");
        iq.getChildElement().element("retract").addElement("item").addAttribute("id", "i1");

        engine.process(mockService, iq);

        assertEquals(IQ.Type.result, capture().getType());
        Mockito.verify(node).deleteItems(List.of(item));
    }

    /**
     * XEP-0060 §8.4.3.1: Deleting a node as a non-owner MUST result in &lt;forbidden/&gt;.
     */
    @Test
    public void testDeleteNodeAsNonOwnerReturnsForbidden() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isAdmin(user)).thenReturn(false);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS_OWNER, "delete", user, "node", "n");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.forbidden, null);
        Mockito.verify(node, Mockito.never()).delete();
    }

    /**
     * XEP-0060 §8.4.3.2: Deleting a non-existent node MUST result in &lt;item-not-found/&gt;.
     */
    @Test
    public void testDeleteNonExistentNodeReturnsItemNotFound() throws Exception
    {
        Mockito.when(mockService.getNode("n")).thenReturn(null);
        final IQ iq = build(IQ.Type.set, NS_OWNER, "delete", user, "node", "n");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.item_not_found, null);
    }

    /**
     * XEP-0060 §8.4.3.3: Deleting a node without a node identifier MUST result in &lt;bad-request/&gt;
     * ('nodeid-required' is the pubsub-specific condition for requests lacking a node).
     */
    @Test
    public void testDeleteNodeWithoutNodeIdReturnsNodeIdRequired() throws Exception
    {
        final IQ iq = build(IQ.Type.set, NS_OWNER, "delete", user);

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.bad_request, "nodeid-required");
    }

    /**
     * XEP-0060 §8.4.2: Deleting a node as the owner returns an IQ result and deletes the node.
     */
    @Test
    public void testDeleteNodeAsOwnerSucceeds() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isAdmin(user)).thenReturn(true);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS_OWNER, "delete", user, "node", "n");

        engine.process(mockService, iq);

        assertEquals(IQ.Type.result, capture().getType());
        Mockito.verify(node).delete();
    }

    /**
     * XEP-0060 §8.5.3.2 (purge-nodes): Purging a node that does not persist items MUST result in
     * &lt;feature-not-implemented/&gt; with an 'unsupported' condition for 'persistent-items'.
     */
    @Test
    public void testPurgeNodeWithoutPersistentItemsReturnsUnsupported() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isAdmin(user)).thenReturn(true);
        Mockito.when(node.isPersistPublishedItems()).thenReturn(false);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS_OWNER, "purge", user, "node", "n");

        engine.process(mockService, iq);

        final IQ response = capture();
        assertError(response, PacketError.Condition.feature_not_implemented, "unsupported");
        assertEquals("persistent-items", response.getError().getElement().element("unsupported").attributeValue("feature"));
    }

    /**
     * XEP-0060 §8.5.3.1: Purging as a non-owner MUST result in &lt;forbidden/&gt;.
     */
    @Test
    public void testPurgeNodeAsNonOwnerReturnsForbidden() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isAdmin(user)).thenReturn(false);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS_OWNER, "purge", user, "node", "n");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.forbidden, null);
        Mockito.verify(node, Mockito.never()).purge();
    }

    /**
     * XEP-0060 §8.5.2: Purging a persistent node as the owner returns an IQ result and purges the node.
     */
    @Test
    public void testPurgeNodeAsOwnerSucceeds() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isAdmin(user)).thenReturn(true);
        Mockito.when(node.isPersistPublishedItems()).thenReturn(true);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.set, NS_OWNER, "purge", user, "node", "n");

        engine.process(mockService, iq);

        assertEquals(IQ.Type.result, capture().getType());
        Mockito.verify(node).purge();
    }

    /**
     * XEP-0060 §8.8.1 (manage-subscriptions): A non-owner retrieving the subscriptions of a node MUST be rejected
     * with &lt;forbidden/&gt;.
     */
    @Test
    public void testRetrieveNodeSubscriptionsAsNonOwnerReturnsForbidden() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isAdmin(user)).thenReturn(false);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.get, NS_OWNER, "subscriptions", user, "node", "n");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.forbidden, null);
        Mockito.verify(node, Mockito.never()).sendSubscriptions(Mockito.any(IQ.class));
    }

    /**
     * XEP-0060 §8.8.1 (manage-subscriptions): An owner retrieving the subscriptions of a node is served by the node.
     */
    @Test
    public void testRetrieveNodeSubscriptionsAsOwnerDelegatesToNode() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isAdmin(user)).thenReturn(true);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.get, NS_OWNER, "subscriptions", user, "node", "n");

        engine.process(mockService, iq);

        Mockito.verify(node).sendSubscriptions(iq);
    }

    /**
     * XEP-0060 §8.9.1 (modify-affiliations): A non-owner retrieving the affiliations of a node MUST be rejected with
     * &lt;forbidden/&gt;.
     */
    @Test
    public void testRetrieveNodeAffiliationsAsNonOwnerReturnsForbidden() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isAdmin(user)).thenReturn(false);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.get, NS_OWNER, "affiliations", user, "node", "n");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.forbidden, null);
    }

    /**
     * XEP-0060 §8.2.3.5: A configure request without a node attribute from a non-service-admin MUST result in
     * &lt;bad-request/&gt; with 'nodeid-required'.
     */
    @Test
    public void testConfigureWithoutNodeIdReturnsNodeIdRequired() throws Exception
    {
        Mockito.when(mockService.isServiceAdmin(user)).thenReturn(false);
        final IQ iq = build(IQ.Type.get, NS_OWNER, "configure", user);

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.bad_request, "nodeid-required");
    }

    /**
     * XEP-0060 §8.2.3.3: Configuring a non-existent node MUST result in &lt;item-not-found/&gt;.
     */
    @Test
    public void testConfigureNonExistentNodeReturnsItemNotFound() throws Exception
    {
        Mockito.when(mockService.getNode("n")).thenReturn(null);
        final IQ iq = build(IQ.Type.get, NS_OWNER, "configure", user, "node", "n");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.item_not_found, null);
    }

    /**
     * XEP-0060 §8.2.3.1: A non-owner requesting the node configuration form MUST be rejected with
     * &lt;forbidden/&gt;.
     */
    @Test
    public void testConfigureAsNonOwnerReturnsForbidden() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isAdmin(user)).thenReturn(false);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        final IQ iq = build(IQ.Type.get, NS_OWNER, "configure", user, "node", "n");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.forbidden, null);
    }

    /**
     * XEP-0060 §6.3.4 (subscription-options): Requesting subscription options without a 'jid' attribute MUST result
     * in &lt;bad-request/&gt; with 'jid-required'.
     */
    @Test
    public void testGetSubscriptionOptionsWithoutJidReturnsJidRequired() throws Exception
    {
        final IQ iq = build(IQ.Type.get, NS, "options", user, "node", "n");

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.bad_request, "jid-required");
    }

    /**
     * XEP-0060 §6.3.4 (subscription-options): Requesting subscription options for a non-existent node MUST result in
     * &lt;item-not-found/&gt;.
     */
    @Test
    public void testGetSubscriptionOptionsForNonExistentNodeReturnsItemNotFound() throws Exception
    {
        Mockito.when(mockService.getNode("n")).thenReturn(null);
        final IQ iq = build(IQ.Type.get, NS, "options", user, "node", "n", "jid", user.toBareJID());

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.item_not_found, null);
    }

    /**
     * XEP-0060 §6.1 / RFC 6120 §8.2.3: A pubsub request carrying an unrecognised action child MUST be answered
     * with an error (&lt;bad-request/&gt;) rather than being silently dropped.
     */
    @Test
    public void testUnknownPubsubActionReturnsBadRequest() throws Exception
    {
        final IQ iq = build(IQ.Type.get, NS, "bogus", user);

        engine.process(mockService, iq);

        assertError(capture(), PacketError.Condition.bad_request, null);
    }
}
