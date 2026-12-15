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
package org.jivesoftware.openfire.pubsub;

import org.jivesoftware.openfire.pep.PEPService;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.withSettings;

/**
 * Verifies that {@link NodeAffiliate}'s internal '+notify' CAPS filtering decision is based directly on the
 * {@link NodeSubscription#isPresenceBased()} flag of the eligible subscription(s) that back a to-be-sent
 * notification, rather than being re-derived by looking up (possibly unrelated) subscriptions of the root node
 * for the same JID. The latter could incorrectly filter (or fail to filter) a notification when the subscription
 * passed in differs from whatever happens to be found through such a lookup (for example: when a bare JID has an
 * unrelated, stale, presence-based marker, while the subscription actually backing the notification is explicit).
 *
 * @see NodeAffiliate
 * @see org.jivesoftware.openfire.pep.PEPService#appliesNotifyFiltering(JID)
 */
public class NodeAffiliateNotifyFilteringTest
{
    private static boolean requiresNotifyFiltering(NodeAffiliate affiliate, NodeSubscription... subscriptions) throws Exception {
        final Method method = NodeAffiliate.class.getDeclaredMethod("requiresNotifyFiltering", java.util.Collection.class);
        method.setAccessible(true);
        return (boolean) method.invoke(affiliate, Arrays.asList(subscriptions));
    }

    private static NodeAffiliate createAffiliateForPEPNode(JID subscriber) {
        final PEPService service = mock(PEPService.class, withSettings().lenient());
        final Node node = mock(Node.class, withSettings().lenient());
        doReturn(service).when(node).getService();
        return new NodeAffiliate(node, subscriber);
    }

    /**
     * When all the eligible subscriptions for a notification are presence-based, '+notify' CAPS filtering must
     * apply.
     */
    @Test
    public void testAllPresenceBasedSubscriptionsRequireFiltering() throws Exception {
        // Setup fixture.
        final JID subscriber = new JID("contact@example.org");
        final NodeAffiliate affiliate = createAffiliateForPEPNode(subscriber);
        final NodeSubscription implicit = new NodeSubscription(affiliate.getNode(), subscriber, subscriber, NodeSubscription.State.subscribed, "sub-1");
        implicit.markPresenceBased();

        // Execute system under test.
        final boolean result = requiresNotifyFiltering(affiliate, implicit);

        // Verify result.
        assertTrue(result, "Filtering should be applied when the (only) eligible subscription is presence-based.");
    }

    /**
     * When all the eligible subscriptions for a notification are explicit, '+notify' CAPS filtering must never
     * apply, even when the subscriber's bare JID is (perhaps incorrectly, or because of an unrelated subscription
     * elsewhere) also known as a presence-based subscriber at the service level.
     */
    @Test
    public void testAllExplicitSubscriptionsNeverRequireFiltering() throws Exception {
        // Setup fixture.
        final JID subscriber = new JID("contact@example.org");
        final NodeAffiliate affiliate = createAffiliateForPEPNode(subscriber);
        final NodeSubscription explicit = new NodeSubscription(affiliate.getNode(), subscriber, subscriber, NodeSubscription.State.subscribed, "sub-1");

        // Execute system under test.
        final boolean result = requiresNotifyFiltering(affiliate, explicit);

        // Verify result.
        assertFalse(result, "Filtering must never be applied to an explicit subscription, based solely on the subscription itself.");
    }

    /**
     * When the eligible subscriptions for a notification are a mix of presence-based and explicit subscriptions
     * (for example: two subscriptions of a multi-subscribe-enabled node, sharing the same JID), filtering must not
     * apply, since at least one of the group is an explicit subscription.
     */
    @Test
    public void testMixOfPresenceBasedAndExplicitSubscriptionsDoesNotRequireFiltering() throws Exception {
        // Setup fixture.
        final JID subscriber = new JID("contact@example.org");
        final NodeAffiliate affiliate = createAffiliateForPEPNode(subscriber);
        final NodeSubscription implicit = new NodeSubscription(affiliate.getNode(), subscriber, subscriber, NodeSubscription.State.subscribed, "sub-1");
        implicit.markPresenceBased();
        final NodeSubscription explicit = new NodeSubscription(affiliate.getNode(), subscriber, subscriber, NodeSubscription.State.subscribed, "sub-2");

        // Execute system under test.
        final boolean result = requiresNotifyFiltering(affiliate, implicit, explicit);

        // Verify result.
        assertFalse(result, "Filtering must not be applied when any of the eligible subscriptions is explicit.");
    }

    /**
     * Filtering must never apply on a non-PEP service, regardless of the subscriptions' presence-based flags.
     */
    @Test
    public void testNonPEPServiceNeverRequiresFiltering() throws Exception {
        // Setup fixture.
        final JID subscriber = new JID("contact@example.org");
        final PubSubService service = mock(PubSubService.class, withSettings().lenient());
        final Node node = mock(Node.class, withSettings().lenient());
        doReturn(service).when(node).getService();
        final NodeAffiliate affiliate = new NodeAffiliate(node, subscriber);
        final NodeSubscription implicit = new NodeSubscription(node, subscriber, subscriber, NodeSubscription.State.subscribed, "sub-1");
        implicit.markPresenceBased();

        // Execute system under test.
        final boolean result = requiresNotifyFiltering(affiliate, implicit);

        // Verify result.
        assertFalse(result, "Filtering must never be applied when the node's service is not a PEP service.");
    }
}
