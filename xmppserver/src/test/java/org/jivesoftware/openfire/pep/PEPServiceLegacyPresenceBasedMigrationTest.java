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

import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.dom4j.QName;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.SessionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.entitycaps.EntityCapabilitiesManager;
import org.jivesoftware.openfire.pubsub.CollectionNode;
import org.jivesoftware.openfire.pubsub.NodeSubscription;
import org.jivesoftware.openfire.pubsub.PubSubModule;
import org.jivesoftware.openfire.pubsub.PubSubPersistenceProvider;
import org.jivesoftware.openfire.roster.Roster;
import org.jivesoftware.openfire.roster.RosterItem;
import org.jivesoftware.openfire.roster.RosterManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.xmpp.forms.DataForm;
import org.xmpp.forms.FormField;
import org.xmpp.packet.JID;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * Verifies that {@link PEPService#initialize()} re-derives presence-based status for root collection node
 * subscriptions that were loaded from the database, but predate the introduction of the in-memory, non-persisted
 * {@link NodeSubscription#isPresenceBased()} flag: such a "legacy" subscription is indistinguishable, by itself,
 * from a genuine, explicit subscription, and would otherwise silently and permanently lose XEP-0163 '+notify' CAPS
 * filtering after a server restart.
 *
 * @see PEPService#initialize()
 */
public class PEPServiceLegacyPresenceBasedMigrationTest
{
    private JID owner;
    private JID subscriber;
    private PubSubPersistenceProvider persistenceProvider;
    private Roster roster;

    @AfterEach
    public void tearDown()
    {
        //noinspection deprecation
        XMPPServer.setInstance(null);
    }

    private PEPService createAndInitializePepServiceWithLegacySubscription() throws Exception
    {
        owner = new JID("owner", Fixtures.XMPP_DOMAIN, null);
        subscriber = new JID("subscriber", Fixtures.XMPP_DOMAIN, null);

        final PacketRouter packetRouter = mock(PacketRouter.class, withSettings().lenient());
        final EntityCapabilitiesManager entityCapabilitiesManager = mock(EntityCapabilitiesManager.class, withSettings().lenient());

        persistenceProvider = mock(PubSubPersistenceProvider.class, withSettings().lenient());
        final PubSubModule pubSubModule = mock(PubSubModule.class, withSettings().lenient());
        doReturn(persistenceProvider).when(pubSubModule).getPersistenceProvider();

        final SessionManager sessionManager = mock(SessionManager.class, withSettings().lenient());
        doReturn(false).when(sessionManager).isAnonymousClientSession(any(JID.class));

        final RosterItem rosterItem = mock(RosterItem.class, withSettings().lenient());
        doReturn(RosterItem.SUB_BOTH).when(rosterItem).getSubStatus();
        roster = mock(Roster.class, withSettings().lenient());
        doReturn(rosterItem).when(roster).getRosterItem(subscriber);
        final RosterManager rosterManager = mock(RosterManager.class, withSettings().lenient());
        doReturn(roster).when(rosterManager).getRoster(owner.getNode());

        final XMPPServer xmppServer = Fixtures.mockXMPPServer();
        doReturn(packetRouter).when(xmppServer).getPacketRouter();
        doReturn(pubSubModule).when(xmppServer).getPubSubModule();
        doReturn(entityCapabilitiesManager).when(xmppServer).getEntityCapabilitiesManager();
        doReturn(sessionManager).when(xmppServer).getSessionManager();
        doReturn(rosterManager).when(xmppServer).getRosterManager();

        //noinspection deprecation
        XMPPServer.setInstance(xmppServer);

        final PEPService pepService = new PEPService(xmppServer, owner);

        // Simulate that the persistence layer, when asked to load nodes, provides a pre-existing root collection
        // node with a subscription that was persisted before the presence-based flag was introduced: the
        // subscription is of type 'items' (as implicit subscriptions are), is not (and, at the time, could not
        // have been) tagged as presence-based, yet its JID does have a corresponding roster (presence)
        // subscription, matching the real-world scenario that this migration is meant to address.
        doAnswer(invocation -> {
            final CollectionNode rootNode = new CollectionNode(pepService.getUniqueIdentifier(), null, owner.toString(), owner, pepService.getDefaultNodeConfiguration(false));

            final Element xElement = DocumentHelper.createElement(QName.get("x", "jabber:x:data"));
            final DataForm typeForm = new DataForm(xElement);
            final FormField typeField = typeForm.addField();
            typeField.setVariable("pubsub#subscription_type");
            typeField.addValue("items");

            final NodeSubscription legacySubscription = new NodeSubscription(rootNode, subscriber.asBareJID(), subscriber, NodeSubscription.State.subscribed, "legacy-items-subscription");
            legacySubscription.configure(null, typeForm);
            rootNode.addSubscription(legacySubscription);

            pepService.addNode(rootNode);
            return null;
        }).when(persistenceProvider).loadNodes(pepService);

        pepService.initialize();
        return pepService;
    }

    /**
     * Verifies that a legacy, database-loaded root subscription of type 'items', for a JID that the owner's
     * roster confirms is presence-subscribed, is recognized as presence-based after {@link PEPService#initialize()}.
     */
    @Test
    public void testLegacyItemsSubscriptionWithRosterSubscriptionIsRecognizedAsPresenceBased() throws Exception
    {
        // Setup fixture & execute system under test.
        final PEPService pepService = createAndInitializePepServiceWithLegacySubscription();

        // Verify result: the legacy subscription itself, and the service's bare-JID fallback flag, are both now
        // recognized as presence-based, so that '+notify' CAPS filtering keeps being applied for this contact.
        final NodeSubscription migrated = pepService.getRootCollectionNode().getSubscriptionsByJID(subscriber).iterator().next();
        assertTrue(migrated.isPresenceBased(), "The legacy root subscription should have been recognized as presence-based, based on the owner's roster.");
        assertTrue(pepService.isPresenceBasedSubscriber(subscriber), "The subscriber should also be recorded as a presence-based subscriber on the service itself.");
        assertTrue(pepService.appliesNotifyFiltering(subscriber), "'+notify' CAPS filtering should apply to this subscriber after the migration.");
    }
}
