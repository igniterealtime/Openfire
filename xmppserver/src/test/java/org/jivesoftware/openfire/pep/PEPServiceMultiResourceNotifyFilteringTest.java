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
import org.mockito.ArgumentCaptor;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * Verifies that {@link PEPService#sendNotification(Node, Message, JID)}, when a presence-based subscriber's bare
 * JID is resolved to multiple online full-JID resources, delivers the notification only to those resources whose
 * entity capabilities advertise XEP-0163 '+notify' interest in the published node, while resources that do not
 * advertise that feature are skipped.
 *
 * XEP-0163 section 4.3: Implementations SHOULD use the 'Entity Capabilities' protocol to determine if the contact
 * supports the payload type associated with a given PEP node, and SHOULD NOT send notifications to resources that
 * do not advertise the relevant '+notify' feature.
 *
 * @see PEPService#sendNotification(Node, Message, JID)
 */
public class PEPServiceMultiResourceNotifyFilteringTest
{
    private static final String NODE_ID = "testNode";

    private JID owner;
    private JID resourceWithNotify;
    private JID resourceWithoutNotify;
    private PacketRouter packetRouter;
    private EntityCapabilitiesManager entityCapabilitiesManager;
    private PEPService pepService;

    @BeforeEach
    public void setUp() throws Exception {
        owner = new JID("owner", Fixtures.XMPP_DOMAIN, null);
        resourceWithNotify = new JID("owner", Fixtures.XMPP_DOMAIN, "resourceA");
        resourceWithoutNotify = new JID("owner", Fixtures.XMPP_DOMAIN, "resourceB");

        packetRouter = mock(PacketRouter.class, withSettings().lenient());
        entityCapabilitiesManager = mock(EntityCapabilitiesManager.class, withSettings().lenient());

        final PubSubPersistenceProvider persistenceProvider = mock(PubSubPersistenceProvider.class, withSettings().lenient());
        final PubSubModule pubSubModule = mock(PubSubModule.class, withSettings().lenient());
        doReturn(persistenceProvider).when(pubSubModule).getPersistenceProvider();

        final ClientSession sessionWithNotify = mock(ClientSession.class, withSettings().lenient());
        doReturn(resourceWithNotify).when(sessionWithNotify).getAddress();
        doReturn(false).when(sessionWithNotify).isClosed();

        final ClientSession sessionWithoutNotify = mock(ClientSession.class, withSettings().lenient());
        doReturn(resourceWithoutNotify).when(sessionWithoutNotify).getAddress();
        doReturn(false).when(sessionWithoutNotify).isClosed();

        final SessionManager sessionManager = mock(SessionManager.class, withSettings().lenient());
        doReturn(List.of(sessionWithNotify, sessionWithoutNotify)).when(sessionManager).getSessions("owner");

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
     * caught, and the notification is still routed as-is. This allows these tests to focus exclusively on the
     * '+notify' CAPS filtering, which occurs earlier.
     */
    private static Node mockLeafNode() {
        final Node node = mock(Node.class, withSettings().lenient());
        doReturn(false).when(node).isCollectionNode();
        doReturn(null).when(node).getPublishedItem(org.mockito.ArgumentMatchers.anyString());
        doReturn(new Node.UniqueIdentifier("test-service-id", NODE_ID)).when(node).getUniqueIdentifier();
        return node;
    }

    /**
     * Verifies that when a presence-based subscriber's bare JID resolves to multiple online full-JID resources,
     * and only one of them advertises '+notify' CAPS for the node, only that resource receives the notification.
     */
    @Test
    public void testOnlyResourceWithNotifyCapsReceivesNotification() {
        // Setup fixture.
        pepService.markPresenceBasedSubscriber(owner);

        final EntityCapabilities capsWithNotify = mock(EntityCapabilities.class, withSettings().lenient());
        doReturn(true).when(capsWithNotify).containsFeature(NODE_ID + "+notify");
        doReturn(capsWithNotify).when(entityCapabilitiesManager).getEntityCapabilities(resourceWithNotify);

        final EntityCapabilities capsWithoutNotify = mock(EntityCapabilities.class, withSettings().lenient());
        doReturn(false).when(capsWithoutNotify).containsFeature(NODE_ID + "+notify");
        doReturn(capsWithoutNotify).when(entityCapabilitiesManager).getEntityCapabilities(resourceWithoutNotify);

        // Execute system under test: notify the bare JID, which should fan out to both resources.
        pepService.sendNotification(mockLeafNode(), createNotification(), owner);

        // Verify result: only the resource advertising '+notify' CAPS received the notification.
        final ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);
        verify(packetRouter, atLeastOnce()).route(captor.capture());
        final List<Message> routed = captor.getAllValues();
        assertTrue(routed.stream().anyMatch(m -> resourceWithNotify.equals(m.getTo())), "Expected a notification to be routed to the resource with '+notify' CAPS");
        assertTrue(routed.stream().noneMatch(m -> resourceWithoutNotify.equals(m.getTo())), "Did not expect a notification to be routed to the resource without '+notify' CAPS");
    }

    /**
     * Verifies that when none of the multiple online resources advertise '+notify' CAPS, no notification is sent
     * to any of them.
     */
    @Test
    public void testNoResourceReceivesNotificationWhenNoneHaveNotifyCaps() {
        // Setup fixture.
        pepService.markPresenceBasedSubscriber(owner);

        final EntityCapabilities capsWithoutNotifyA = mock(EntityCapabilities.class, withSettings().lenient());
        doReturn(false).when(capsWithoutNotifyA).containsFeature(NODE_ID + "+notify");
        doReturn(capsWithoutNotifyA).when(entityCapabilitiesManager).getEntityCapabilities(resourceWithNotify);

        final EntityCapabilities capsWithoutNotifyB = mock(EntityCapabilities.class, withSettings().lenient());
        doReturn(false).when(capsWithoutNotifyB).containsFeature(NODE_ID + "+notify");
        doReturn(capsWithoutNotifyB).when(entityCapabilitiesManager).getEntityCapabilities(resourceWithoutNotify);

        // Execute system under test.
        pepService.sendNotification(mockLeafNode(), createNotification(), owner);

        // Verify result: neither resource received a notification.
        verify(packetRouter, never()).route(any(Message.class));
    }
}
