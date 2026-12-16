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
package org.jivesoftware.openfire.pubsub.cluster;

import org.jivesoftware.openfire.pubsub.Node;
import org.jivesoftware.openfire.pubsub.NodeSubscription;
import org.jivesoftware.openfire.pubsub.PubSubService;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.withSettings;

/**
 * Verifies that {@link SubscriptionTask} (and its subclasses, such as {@link NewSubscriptionTask}) carries the
 * {@link NodeSubscription#isPresenceBased()} flag of the subscription that it is the subject of, and preserves that
 * value across (de)serialization, as is used when a cluster task is transmitted to another cluster node. Before this
 * fix, the flag was not part of the task's state, causing a presence-based (implicit) root subscription to be
 * reconstructed as an explicit (non presence-based) subscription on any other cluster node, silently breaking
 * XEP-0163 '+notify' CAPS filtering for that subscription on those nodes.
 *
 * @see NodeSubscription#isPresenceBased()
 */
public class SubscriptionTaskPresenceBasedTest
{
    private static Node mockNode()
    {
        final PubSubService.UniqueIdentifier serviceId = new PubSubService.UniqueIdentifier("test-service");
        final Node.UniqueIdentifier nodeId = new Node.UniqueIdentifier(serviceId, "test-node");
        final Node node = mock(Node.class, withSettings().lenient());
        doReturn(nodeId).when(node).getUniqueIdentifier();
        return node;
    }

    private static NewSubscriptionTask serializeAndDeserialize(final NewSubscriptionTask task) throws Exception
    {
        final ByteArrayOutputStream byteOut = new ByteArrayOutputStream();
        try (final ObjectOutputStream objectOut = new ObjectOutputStream(byteOut)) {
            task.writeExternal(objectOut);
        }

        final NewSubscriptionTask result = new NewSubscriptionTask();
        try (final ObjectInputStream objectIn = new ObjectInputStream(new ByteArrayInputStream(byteOut.toByteArray()))) {
            result.readExternal(objectIn);
        }
        return result;
    }

    /**
     * Verifies that a presence-based subscription retains its presence-based flag after being carried by a
     * {@link NewSubscriptionTask} through a (de)serialization round-trip, as happens when the task is sent to
     * another cluster node.
     */
    @Test
    public void testPresenceBasedSubscriptionRetainsFlagAfterSerializationRoundTrip() throws Exception
    {
        // Setup test fixture.
        final Node node = mockNode();
        final JID jid = new JID("contact@example.org");
        final NodeSubscription subscription = new NodeSubscription(node, jid, jid, NodeSubscription.State.subscribed, "sub-1");
        subscription.markPresenceBased();
        final NewSubscriptionTask task = new NewSubscriptionTask(subscription);

        // Execute system under test.
        final NewSubscriptionTask result = serializeAndDeserialize(task);

        // Verify results.
        assertTrue(result.isPresenceBased(), "A presence-based subscription must remain tagged as presence-based after being carried by a cluster task across a serialization round-trip.");
    }

    /**
     * Verifies that an explicit (non presence-based) subscription is not (incorrectly) tagged as presence-based
     * after being carried by a {@link NewSubscriptionTask} through a (de)serialization round-trip.
     */
    @Test
    public void testExplicitSubscriptionRemainsNotPresenceBasedAfterSerializationRoundTrip() throws Exception
    {
        // Setup test fixture.
        final Node node = mockNode();
        final JID jid = new JID("contact@example.org");
        final NodeSubscription subscription = new NodeSubscription(node, jid, jid, NodeSubscription.State.subscribed, "sub-1");
        final NewSubscriptionTask task = new NewSubscriptionTask(subscription);

        // Execute system under test.
        final NewSubscriptionTask result = serializeAndDeserialize(task);

        // Verify results.
        assertFalse(result.isPresenceBased(), "An explicit subscription must not be tagged as presence-based after being carried by a cluster task across a serialization round-trip.");
    }
}
