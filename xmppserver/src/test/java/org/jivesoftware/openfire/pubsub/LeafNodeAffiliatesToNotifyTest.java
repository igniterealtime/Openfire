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

import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.group.Group;
import org.jivesoftware.openfire.group.GroupManager;
import org.jivesoftware.openfire.pubsub.models.AccessModel;
import org.jivesoftware.openfire.roster.RosterManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Verifies that {@link LeafNode#getAffiliatesToNotify()} correctly combines XEP-0060 access-model restrictions
 * on a leaf node with subscriptions that are inherited from a parent (root) collection node, per the fix tagged
 * OF-2365.
 *
 * Concrete scenario (as used by XEP-0163 PEP, e.g. a 'geoloc' node): the leaf node uses the {@code roster} access
 * model, restricted to a specific roster group (e.g. "Location"). A subscriber has a (presence-based) subscription
 * to the *root* collection node (as created for every contact with a 'from' roster subscription), and would
 * otherwise be eligible to receive notifications for the leaf node through that root-node subscription. However,
 * since that subscriber is not a member of the "Location" group, the leaf node's own access model must exclude it
 * from {@link LeafNode#getAffiliatesToNotify()}, regardless of whether the subscriber advertises XEP-0163 '+notify'
 * CAPS for the node.
 *
 * @see LeafNode#getAffiliatesToNotify()
 * @see org.jivesoftware.openfire.pubsub.models.RosterAccess
 */
public class LeafNodeAffiliatesToNotifyTest
{
    private static final String ALLOWED_GROUP = "Location";

    private XMPPServer originalXMPPServer;
    private boolean xmppServerWasReplaced = false;
    private boolean groupManagerWasReplaced = false;

    @AfterEach
    public void tearDown() throws Exception {
        if (xmppServerWasReplaced) {
            //noinspection deprecation
            XMPPServer.setInstance(originalXMPPServer);
            originalXMPPServer = null;
            xmppServerWasReplaced = false;
        }
        if (groupManagerWasReplaced) {
            // Reset to null (rather than restoring a captured 'original' instance), consistent with how other
            // tests in this codebase reset GroupManager, since merely invoking GroupManager#getInstance() to
            // capture the original would trigger a real (heavyweight, provider-based) initialization.
            setGroupManagerInstance(null);
            groupManagerWasReplaced = false;
        }
    }

    private static void setGroupManagerInstance(GroupManager instance) throws Exception {
        final Method method = GroupManager.class.getDeclaredMethod("setInstance", GroupManager.class);
        method.setAccessible(true);
        method.invoke(null, instance);
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        final Field field = Node.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    /**
     * Sets up a root collection node (with an 'open' access model) and a 'geoloc' leaf node (child of the root)
     * that uses the 'roster' access model, restricted to the {@link #ALLOWED_GROUP} group.
     */
    private static LeafNode createGeolocFixture() throws Exception {
        final JID serviceOwner = new JID("owner@example.org");
        final PubSubService.UniqueIdentifier serviceId = new PubSubService.UniqueIdentifier("test-service-id");
        final PubSubService service = mock(PubSubService.class, withSettings().lenient());
        doReturn(false).when(service).isServiceAdmin(any(JID.class));

        final CollectionNode rootNode = new CollectionNode(serviceId, null, "owner@example.org", serviceOwner, new DefaultNodeConfiguration(false));
        rootNode.setAccessModel(AccessModel.open);
        setField(rootNode, "service", service);

        final LeafNode geoloc = new LeafNode(serviceId, null, "geoloc", serviceOwner, new DefaultNodeConfiguration(true));
        geoloc.setAccessModel(AccessModel.roster);
        geoloc.addAllowedRosterGroup(ALLOWED_GROUP);
        setField(geoloc, "service", service);
        setField(geoloc, "parent", rootNode);

        return geoloc;
    }

    /** Adds a root-node subscription for the given (bare) JID, mirroring a presence-based PEP subscription. */
    private static NodeSubscription givenPresenceBasedRootSubscription(CollectionNode rootNode, JID subscriber) {
        final NodeAffiliate affiliate = new NodeAffiliate(rootNode, subscriber);
        affiliate.setAffiliation(NodeAffiliate.Affiliation.none);
        rootNode.addAffiliate(affiliate);

        final NodeSubscription subscription = new NodeSubscription(rootNode, subscriber, subscriber, NodeSubscription.State.subscribed, subscriber.toString() + "-sub");
        subscription.markPresenceBased();
        rootNode.addSubscription(subscription);
        return subscription;
    }

    private void mockRosterGroupMembership(JID user, boolean isMember) throws Exception {
        final Group group = mock(Group.class, withSettings().lenient());
        final GroupManager groupManager = mock(GroupManager.class, withSettings().lenient());
        doReturn(group).when(groupManager).getGroup(ALLOWED_GROUP);
        setGroupManagerInstance(groupManager);
        groupManagerWasReplaced = true;

        final RosterManager rosterManager = mock(RosterManager.class, withSettings().lenient());
        doReturn(isMember).when(rosterManager).isGroupVisible(eq(group), eq(user));

        final XMPPServer xmppServer = mock(XMPPServer.class, withSettings().lenient());
        doReturn(true).when(xmppServer).isLocal(any(JID.class));
        doReturn(rosterManager).when(xmppServer).getRosterManager();

        originalXMPPServer = XMPPServer.getInstance();
        xmppServerWasReplaced = true;
        //noinspection deprecation
        XMPPServer.setInstance(xmppServer);
    }

    /**
     * XEP-0060 §4/§8.9 + OF-2365: a subscriber that holds only a (presence-based) subscription to the *root*
     * collection node, but who is not a member of the roster group that the leaf node's access model is restricted
     * to, must be excluded from the leaf node's notification recipients - even though it would otherwise be
     * eligible to receive the notification via its root-node subscription.
     */
    @Test
    public void testSubscriberNotInAllowedRosterGroupIsExcludedFromNotification() throws Exception {
        // Setup fixture.
        final LeafNode geoloc = createGeolocFixture();
        final CollectionNode rootNode = geoloc.getParent();

        final JID subscriber = new JID("contact@example.org");
        givenPresenceBasedRootSubscription(rootNode, subscriber);
        mockRosterGroupMembership(subscriber, false);

        // Execute system under test.
        final Set<NodeAffiliate> affiliatesToNotify = geoloc.getAffiliatesToNotify();

        // Verify result: the subscriber must not be notified, as it's not a member of the required roster group.
        assertTrue(
            affiliatesToNotify.stream().noneMatch(a -> subscriber.equals(a.getJID())),
            "Subscriber not in the allowed roster group must be excluded from the leaf node's notification recipients, " +
                "regardless of its (otherwise eligible) root-node subscription."
        );
    }

    /**
     * Complementary test: a subscriber that holds a (presence-based) subscription to the root collection node,
     * and that *is* a member of the roster group the leaf node is restricted to, must be included as a
     * notification recipient for that leaf node.
     */
    @Test
    public void testSubscriberInAllowedRosterGroupIsIncludedInNotification() throws Exception {
        // Setup fixture.
        final LeafNode geoloc = createGeolocFixture();
        final CollectionNode rootNode = geoloc.getParent();

        final JID subscriber = new JID("contact@example.org");
        givenPresenceBasedRootSubscription(rootNode, subscriber);
        mockRosterGroupMembership(subscriber, true);

        // Execute system under test.
        final Set<NodeAffiliate> affiliatesToNotify = geoloc.getAffiliatesToNotify();

        // Verify result: the subscriber is a member of the allowed roster group, so it must be notified.
        assertTrue(
            affiliatesToNotify.stream().anyMatch(a -> subscriber.equals(a.getJID())),
            "Subscriber that is a member of the allowed roster group must be included in the leaf node's notification recipients."
        );
    }
}
