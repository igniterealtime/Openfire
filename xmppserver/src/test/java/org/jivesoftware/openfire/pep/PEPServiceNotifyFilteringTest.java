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
import org.jivesoftware.openfire.pubsub.Node;
import org.jivesoftware.openfire.pubsub.PubSubModule;
import org.jivesoftware.openfire.pubsub.PubSubPersistenceProvider;
import org.jivesoftware.openfire.session.ClientSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.xmpp.packet.Message;
import org.xmpp.packet.JID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Verifies that {@link PEPService#sendNotification(Node, Message, JID)} applies XEP-0163 '+notify' CAPS filtering
 * only to subscriptions that were created implicitly, as a result of a presence subscription, and not to
 * subscriptions that were created explicitly, through a PubSub 'subscribe' request.
 *
 * @see PEPService#markPresenceBasedSubscriber(JID)
 * @see PEPService#isPresenceBasedSubscriber(JID)
 */
public class PEPServiceNotifyFilteringTest
{
    private static final String NODE_ID = "testNode";
    private static final String ITEM_ID = "item1";

    private JID owner;
    private PacketRouter packetRouter;
    private EntityCapabilitiesManager entityCapabilitiesManager;
    private PEPService pepService;

    @BeforeEach
    public void setUp() throws Exception {
        owner = new JID("owner", Fixtures.XMPP_DOMAIN, "resourceA");

        packetRouter = mock(PacketRouter.class, withSettings().lenient());
        entityCapabilitiesManager = mock(EntityCapabilitiesManager.class, withSettings().lenient());

        final PubSubPersistenceProvider persistenceProvider = mock(PubSubPersistenceProvider.class, withSettings().lenient());
        final PubSubModule pubSubModule = mock(PubSubModule.class, withSettings().lenient());
        doReturn(persistenceProvider).when(pubSubModule).getPersistenceProvider();

        final ClientSession clientSession = mock(ClientSession.class, withSettings().lenient());
        doReturn(owner).when(clientSession).getAddress();
        doReturn(false).when(clientSession).isClosed();

        final SessionManager sessionManager = mock(SessionManager.class, withSettings().lenient());
        doReturn(clientSession).when(sessionManager).getSession(owner);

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

    /**
     * Creates a notification message, as would be sent as the result of an item being published to a leaf node.
     */
    private static Message createNotification() {
        final Message message = new Message();
        final org.dom4j.Element event = message.getElement().addElement("event", "http://jabber.org/protocol/pubsub#event");
        final org.dom4j.Element items = event.addElement("items");
        items.addAttribute("node", NODE_ID);
        final org.dom4j.Element item = items.addElement("item");
        item.addAttribute("id", ITEM_ID);
        return message;
    }

    /**
     * A leaf node whose {@link Node#getPublishedItem(String)} returns null, causing a NullPointerException to be
     * thrown further down the call-chain in {@link PEPService#sendNotification(Node, Message, JID)}. This is caught,
     * and (as the recipient in these tests is always the service owner) results in the notification being routed
     * as-is. This allows these tests to focus exclusively on the '+notify' CAPS filtering, which occurs earlier.
     */
    private static Node mockLeafNode() {
        final Node node = mock(Node.class, withSettings().lenient());
        doReturn(false).when(node).isCollectionNode();
        doReturn(null).when(node).getPublishedItem(anyString());
        doReturn(new Node.UniqueIdentifier("test-service-id", NODE_ID)).when(node).getUniqueIdentifier();
        return node;
    }

    @Test
    public void testPresenceBasedSubscriberWithoutNotifyCapsIsFiltered() {
        // Setup fixture.
        pepService.markPresenceBasedSubscriber(owner);

        final EntityCapabilities caps = mock(EntityCapabilities.class, withSettings().lenient());
        doReturn(false).when(caps).containsFeature(NODE_ID + "+notify");
        doReturn(caps).when(entityCapabilitiesManager).getEntityCapabilities(owner);

        // Execute system under test.
        pepService.sendNotification(mockLeafNode(), createNotification(), owner);

        // Verify result: the notification was not sent, as the presence-based subscriber's CAPS do not include '+notify'.
        verify(packetRouter, never()).route(any(Message.class));
    }

    @Test
    public void testPresenceBasedSubscriberWithNotifyCapsIsNotFiltered() {
        // Setup fixture.
        pepService.markPresenceBasedSubscriber(owner);

        final EntityCapabilities caps = mock(EntityCapabilities.class, withSettings().lenient());
        doReturn(true).when(caps).containsFeature(NODE_ID + "+notify");
        doReturn(caps).when(entityCapabilitiesManager).getEntityCapabilities(owner);

        // Execute system under test.
        pepService.sendNotification(mockLeafNode(), createNotification(), owner);

        // Verify result: the notification was sent, as the presence-based subscriber's CAPS include '+notify'.
        verify(packetRouter, atLeastOnce()).route(any(Message.class));
    }

    @Test
    public void testExplicitSubscriberWithoutNotifyCapsIsNotFiltered() {
        // Setup fixture: this subscriber was never marked as a presence-based subscriber, simulating an explicit
        // PubSub 'subscribe' request.
        assertFalse(pepService.isPresenceBasedSubscriber(owner));

        final EntityCapabilities caps = mock(EntityCapabilities.class, withSettings().lenient());
        doReturn(false).when(caps).containsFeature(NODE_ID + "+notify");
        doReturn(caps).when(entityCapabilitiesManager).getEntityCapabilities(owner);

        // Execute system under test.
        pepService.sendNotification(mockLeafNode(), createNotification(), owner);

        // Verify result: the notification was sent, even though CAPS do not include '+notify', because this
        // subscriber's subscription is explicit (not presence-based), so XEP-0163 '+notify' filtering does not apply.
        verify(packetRouter, atLeastOnce()).route(any(Message.class));
    }

    @Test
    public void testMarkAndUnmarkPresenceBasedSubscriber() {
        // Setup fixture.
        assertFalse(pepService.isPresenceBasedSubscriber(owner));

        // Execute system under test.
        pepService.markPresenceBasedSubscriber(owner);

        // Verify result.
        assertTrue(pepService.isPresenceBasedSubscriber(owner));
        assertTrue(pepService.isPresenceBasedSubscriber(owner.asBareJID()), "Marking should apply to the bare JID, regardless of the resource used to mark it.");

        // Execute system under test.
        pepService.unmarkPresenceBasedSubscriber(owner);

        // Verify result.
        assertFalse(pepService.isPresenceBasedSubscriber(owner));
    }
}
