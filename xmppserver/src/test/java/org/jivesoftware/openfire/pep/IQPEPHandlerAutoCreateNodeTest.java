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
import org.jivesoftware.openfire.pubsub.LeafNode;
import org.jivesoftware.openfire.pubsub.Node;
import org.jivesoftware.openfire.pubsub.PubSubModule;
import org.jivesoftware.openfire.pubsub.PubSubPersistenceProvider;
import org.jivesoftware.openfire.pubsub.models.AccessModel;
import org.jivesoftware.openfire.roster.RosterManager;
import org.jivesoftware.openfire.user.UserManager;
import org.jivesoftware.util.CacheableOptional;
import org.jivesoftware.util.JiveGlobals;
import org.jivesoftware.util.cache.Cache;
import org.jivesoftware.util.cache.CacheFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;

import java.lang.reflect.Field;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.Mockito.*;

/**
 * Verifies that {@link IQPEPHandler} auto-creates a PEP node, with the correct default configuration, when an
 * entity publishes to a node that does not yet exist (ie: without a prior explicit 'create' request).
 *
 * XEP-0163 section 4.1 states: "If the requesting entity is not allowed to create nodes, the service MUST return a
 * service-unavailable error [...]. However, if the requesting entity is allowed to create nodes, and the item
 * publication includes a node that does not yet exist, the service creates the node with default configuration."
 *
 * @see IQPEPHandler
 */
public class IQPEPHandlerAutoCreateNodeTest
{
    private JID owner;
    private PEPService pepService;
    private IQPEPHandler handler;

    @BeforeEach
    public void setUp() throws Exception
    {
        CacheFactory.initialize();

        owner = new JID("owner", Fixtures.XMPP_DOMAIN, null);

        final PacketRouter packetRouter = mock(PacketRouter.class, withSettings().lenient());
        final EntityCapabilitiesManager entityCapabilitiesManager = mock(EntityCapabilitiesManager.class, withSettings().lenient());

        final PubSubPersistenceProvider persistenceProvider = mock(PubSubPersistenceProvider.class, withSettings().lenient());
        final PubSubModule pubSubModule = mock(PubSubModule.class, withSettings().lenient());
        doReturn(persistenceProvider).when(pubSubModule).getPersistenceProvider();

        final SessionManager sessionManager = mock(SessionManager.class, withSettings().lenient());
        doReturn(false).when(sessionManager).isAnonymousClientSession(org.mockito.ArgumentMatchers.any(JID.class));

        final RosterManager rosterManager = mock(RosterManager.class, withSettings().lenient());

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

        // Register 'owner' as a local, registered user, so that IQPEPHandler#handleIQSetToService will consider
        // the publish request below to originate from a valid, local user. Note: UserManager is a lazily
        // initialized singleton whose constructor itself calls initProvider(), which would otherwise overwrite a
        // provider installed via #setProvider() before the singleton's first use. So, force the singleton to be
        // created first (ignoring the provider it picks on construction), before overriding the provider.
        JiveGlobals.setProperty("provider.user.className", Fixtures.StubUserProvider.class.getName());
        UserManager.getInstance();
        UserManager.setProvider(new Fixtures.StubUserProvider());
        UserManager.getInstance().createUser("owner", "password", "Owner", "owner@example.org");

        pepService = new PEPService(xmppServer, owner);
        pepService.initialize();

        handler.initialize(xmppServer);
        handler.getServiceManager().start();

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
     * Verifies that publishing an item to a node that does not yet exist causes the node to be auto-created, with
     * the expected default configuration (persist_items enabled, max_items of 1, access_model of 'presence').
     */
    @Test
    public void testPublishToNonExistingNodeAutoCreatesNode() throws Exception
    {
        // Setup fixture.
        final String nodeID = "urn:xmpp:test:auto-create";
        assertThat("Precondition failed: the node should not exist yet.", pepService.getNode(nodeID), is(nullValue()));

        // Note: deliberately not setting a 'to' address: a client publishing to its own PEP service is expected
        // to omit the 'to' attribute (equivalent to addressing the stanza to itself), which is what causes
        // IQPEPHandler#handleIQ to route this through #handleIQSetToService (where auto-create logic lives),
        // rather than through #handleIQRequestToUser (used when addressing some other entity's PEP service).
        final IQ publish = new IQ(IQ.Type.set);
        publish.setFrom(owner);
        final org.dom4j.Element pubsub = publish.setChildElement("pubsub", "http://jabber.org/protocol/pubsub");
        final org.dom4j.Element publishElement = pubsub.addElement("publish");
        publishElement.addAttribute("node", nodeID);
        final org.dom4j.Element item = publishElement.addElement("item");
        item.addElement("test-payload");

        // Execute system under test.
        handler.handleIQ(publish);

        // Verify results.
        final Node node = pepService.getNode(nodeID);
        assertThat("Expected the node to have been auto-created as a result of the publish request.", node, is(notNullValue()));
        assertThat("Expected the auto-created node to be a leaf node.", node, instanceOf(LeafNode.class));
        assertThat("Expected the auto-created node to have the default access model (presence), per XEP-0163.", node.getAccessModel(), is(AccessModel.presence));
        assertThat("Expected the auto-created node to persist published items by default.", ((LeafNode) node).isPersistPublishedItems(), is(true));
        assertThat("Expected the auto-created node to have a max_items default of 1.", ((LeafNode) node).getMaxPublishedItems(), is(1));
    }
}
