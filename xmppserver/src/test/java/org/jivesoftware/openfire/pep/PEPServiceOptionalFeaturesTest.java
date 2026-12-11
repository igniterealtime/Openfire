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
import org.jivesoftware.openfire.entitycaps.EntityCapabilitiesManager;
import org.jivesoftware.openfire.pubsub.DefaultNodeConfiguration;
import org.jivesoftware.openfire.pubsub.Node;
import org.jivesoftware.openfire.pubsub.PubSubModule;
import org.jivesoftware.openfire.pubsub.PubSubPersistenceProvider;
import org.jivesoftware.openfire.pubsub.models.AccessModel;
import org.jivesoftware.openfire.session.ClientSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Verifies optional / spec-relevant behavior of {@link PEPService} as defined in XEP-0163 (Personal Eventing Protocol).
 */
public class PEPServiceOptionalFeaturesTest
{
    private static final String NODE_ID = "testNode";
    private static final String ITEM_ID = "item1";

    private JID owner;
    private JID unrelated;
    private PacketRouter packetRouter;
    private PEPService pepService;

    @BeforeEach
    public void setUp() throws Exception {
        owner = new JID("owner", Fixtures.XMPP_DOMAIN, "resourceA");
        unrelated = new JID("stranger", Fixtures.XMPP_DOMAIN, "resourceB");

        packetRouter = mock(PacketRouter.class, withSettings().lenient());
        final EntityCapabilitiesManager entityCapabilitiesManager = mock(EntityCapabilitiesManager.class, withSettings().lenient());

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

    private static Message createNotification() {
        final Message message = new Message();
        final org.dom4j.Element event = message.getElement().addElement("event", "http://jabber.org/protocol/pubsub#event");
        final org.dom4j.Element items = event.addElement("items");
        items.addAttribute("node", NODE_ID);
        items.addElement("item").addAttribute("id", ITEM_ID);
        return message;
    }

    private static Node mockLeafNode() {
        final Node node = mock(Node.class, withSettings().lenient());
        doReturn(false).when(node).isCollectionNode();
        doReturn(null).when(node).getPublishedItem(anyString());
        doReturn(new Node.UniqueIdentifier("test-service-id", NODE_ID)).when(node).getUniqueIdentifier();
        return node;
    }

    /**
     * XEP-0163 §4.2 (Notification Recipients): Notifications are only sent to entities that have a presence
     * subscription (or explicit subscription) and are available. A local JID with no active session must not
     * receive a notification at all.
     */
    @Test
    public void testNotificationNotSentToLocalRecipientWithoutSession() {
        pepService.sendNotification(mockLeafNode(), createNotification(), unrelated);

        verify(packetRouter, never()).route(any(Message.class));
    }

    /**
     * XEP-0163 §4.2 (Notification Recipients): A bare JID of a local user without any active session must not
     * receive a notification.
     */
    @Test
    public void testNotificationNotSentToLocalBareJidWithoutSessions() {
        pepService.sendNotification(mockLeafNode(), createNotification(), unrelated.asBareJID());

        verify(packetRouter, never()).route(any(Message.class));
    }

    /**
     * XEP-0163 §4.2: The service owner (who is trivially 'subscribed' to their own data) receives notifications
     * for their own online resources.
     */
    @Test
    public void testNotificationSentToOwnerOnlineResource() {
        pepService.sendNotification(mockLeafNode(), createNotification(), owner);

        verify(packetRouter, atLeastOnce()).route(any(Message.class));
    }

    /**
     * XEP-0163 §4.3.2 / §6 (Default node configuration): By default, PEP leaf nodes use the 'presence' access model,
     * so that only contacts with a presence subscription can access them.
     */
    @Test
    public void testDefaultLeafAccessModelIsPresence() {
        final DefaultNodeConfiguration config = pepService.getDefaultNodeConfiguration(true);

        assertEquals(AccessModel.presence, config.getAccessModel());
    }

    /**
     * XEP-0163 §4.3.2 (Default node configuration) and XEP-0060 §12.7: PEP leaf nodes persist items by default
     * (pubsub#persist_items=true) and keep only the last item (pubsub#max_items=1).
     */
    @Test
    public void testDefaultLeafPersistsItemsWithMaxOne() {
        final DefaultNodeConfiguration config = pepService.getDefaultNodeConfiguration(true);

        assertTrue(config.isPersistPublishedItems(), "persist_items should default to true");
        assertEquals(1, config.getMaxPublishedItems());
    }

    /**
     * XEP-0163 §4.3.2 (Default node configuration): PEP leaf nodes deliver payloads by default
     * (pubsub#deliver_payloads=true) and notify on retract and delete.
     */
    @Test
    public void testDefaultLeafDeliversPayloadsAndNotifies() {
        final DefaultNodeConfiguration config = pepService.getDefaultNodeConfiguration(true);

        assertTrue(config.isDeliverPayloads());
        assertTrue(config.isNotifyRetract());
        assertTrue(config.isNotifyDelete());
    }
}
