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
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.SessionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.entitycaps.EntityCapabilitiesManager;
import org.jivesoftware.openfire.pep.IQPEPHandler;
import org.jivesoftware.openfire.pep.PEPService;
import org.jivesoftware.openfire.pep.PEPServiceManager;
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
import org.xmpp.forms.DataForm;
import org.xmpp.forms.FormField;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.PacketError;

import java.lang.reflect.Field;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.Mockito.*;

/**
 * Verifies behavior of {@link PubSubEngine} for the owner use cases "Create a Node" (XEP-0060 §8.1, including
 * instant node creation per §8.1.3) and "Configure a Node" (XEP-0060 §8.2).
 *
 * These tests drive the engine against a real {@link PEPService} instance (rather than a fully mocked
 * {@link PubSubService}), since node creation constructs actual {@link Node} instances whose back-references
 * require a working service/XMPPServer context.
 */
public class PubSubEngineCreateConfigureTest
{
    private static final String NS = "http://jabber.org/protocol/pubsub";
    private static final String NS_OWNER = "http://jabber.org/protocol/pubsub#owner";

    private JID owner;
    private PacketRouter packetRouter;
    private PEPService pepService;
    private PubSubEngine engine;

    @BeforeEach
    public void setUp() throws Exception
    {
        CacheFactory.initialize();

        owner = new JID("owner", Fixtures.XMPP_DOMAIN, "resourceA");

        packetRouter = mock(PacketRouter.class, withSettings().lenient());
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

        final IQPEPHandler handler = new IQPEPHandler();
        doReturn(handler).when(xmppServer).getIQPEPHandler();

        //noinspection deprecation
        XMPPServer.setInstance(xmppServer);

        // Register 'owner' as a local, registered user, mirroring IQPEPHandlerAutoCreateNodeTest's fixture, so that
        // PubSubEngine#createNodeHelper's registered-user check passes.
        JiveGlobals.setProperty("provider.user.className", Fixtures.StubUserProvider.class.getName());
        UserManager.getInstance();
        UserManager.setProvider(new Fixtures.StubUserProvider());
        UserManager.getInstance().createUser("owner", "password", "Owner", "owner@example.org");

        pepService = new PEPService(xmppServer, owner);
        pepService.initialize();

        handler.initialize(xmppServer);
        handler.getServiceManager().start();
        registerPepService(handler.getServiceManager(), pepService);

        engine = new PubSubEngine(packetRouter);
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

    private IQ capture() throws Exception
    {
        final org.mockito.ArgumentCaptor<IQ> captor = org.mockito.ArgumentCaptor.forClass(IQ.class);
        verify(packetRouter).route(captor.capture());
        return captor.getValue();
    }

    /**
     * XEP-0060 §8.1.3 (instant nodes): When a 'create' request omits the 'node' attribute, the service MUST create
     * an instant node (a node with a service-generated ID) and MUST return that generated ID in its response.
     */
    @Test
    public void testCreateInstantNodeGeneratesNodeId() throws Exception
    {
        // Setup fixture.
        final IQ iq = new IQ(IQ.Type.set);
        iq.setFrom(owner);
        final Element pubsub = iq.setChildElement("pubsub", NS);
        pubsub.addElement("create");

        // Execute system under test.
        engine.process(pepService, iq).get();

        // Verify result.
        final IQ response = capture();
        assertThat(response.getType(), is(IQ.Type.result));
        final Element create = response.getChildElement().element("create");
        assertThat("Expected the generated node ID to be returned to the requester.", create, is(notNullValue()));
        final String nodeID = create.attributeValue("node");
        assertThat(nodeID, is(notNullValue()));
        assertThat("Expected the instant node to have actually been created.", pepService.getNode(nodeID), is(notNullValue()));
    }

    /**
     * XEP-0060 §8.1.2: Creating a node with an explicit 'node' attribute creates a node with that identifier.
     */
    @Test
    public void testCreateNamedNodeSucceeds() throws Exception
    {
        // Setup fixture.
        final IQ iq = new IQ(IQ.Type.set);
        iq.setFrom(owner);
        final Element pubsub = iq.setChildElement("pubsub", NS);
        pubsub.addElement("create").addAttribute("node", "urn:xmpp:test:explicit-create");

        // Execute system under test.
        engine.process(pepService, iq).get();

        // Verify result.
        final IQ response = capture();
        assertThat(response.getType(), is(IQ.Type.result));
        final Node node = pepService.getNode("urn:xmpp:test:explicit-create");
        assertThat("Expected the named node to have been created.", node, is(notNullValue()));
    }

    /**
     * XEP-0060 §8.1.3.5 (conflict): Creating a node with an ID that is already in use MUST result in a
     * &lt;conflict/&gt; error.
     */
    @Test
    public void testCreateNodeWithExistingNodeIdReturnsConflict() throws Exception
    {
        // Setup fixture: create the node once.
        final IQ first = new IQ(IQ.Type.set);
        first.setFrom(owner);
        first.setChildElement("pubsub", NS).addElement("create").addAttribute("node", "urn:xmpp:test:duplicate");
        engine.process(pepService, first).get();
        reset(packetRouter);

        // Execute system under test: attempt to create the same node again.
        final IQ second = new IQ(IQ.Type.set);
        second.setFrom(owner);
        second.setChildElement("pubsub", NS).addElement("create").addAttribute("node", "urn:xmpp:test:duplicate");
        engine.process(pepService, second).get();

        // Verify result.
        final IQ response = capture();
        assertThat(response.getType(), is(IQ.Type.error));
        assertThat(response.getError().getCondition(), is(PacketError.Condition.conflict));
    }

    /**
     * XEP-0060 §8.2.4: An owner submitting a completed configuration form for an existing node successfully updates
     * that node's configuration.
     */
    @Test
    public void testConfigureExistingNodeUpdatesConfiguration() throws Exception
    {
        // Setup fixture: create a node to configure.
        final IQ create = new IQ(IQ.Type.set);
        create.setFrom(owner);
        create.setChildElement("pubsub", NS).addElement("create").addAttribute("node", "urn:xmpp:test:configure-me");
        engine.process(pepService, create).get();
        reset(packetRouter);

        final LeafNode node = (LeafNode) pepService.getNode("urn:xmpp:test:configure-me");
        assertThat("Precondition failed: node should exist.", node, is(notNullValue()));

        final IQ configureIq = new IQ(IQ.Type.set);
        configureIq.setFrom(owner);
        final Element pubsub = configureIq.setChildElement("pubsub", NS_OWNER);
        final Element configure = pubsub.addElement("configure");
        configure.addAttribute("node", "urn:xmpp:test:configure-me");

        final DataForm form = new DataForm(DataForm.Type.submit);
        final FormField formType = form.addField();
        formType.setVariable("FORM_TYPE");
        formType.setType(FormField.Type.hidden);
        formType.addValue("http://jabber.org/protocol/pubsub#node_config");
        final FormField accessModel = form.addField();
        accessModel.setVariable("pubsub#access_model");
        accessModel.addValue("whitelist");
        configure.add(form.getElement());

        // Execute system under test.
        engine.process(pepService, configureIq);

        // Verify result.
        final IQ response = capture();
        assertThat(response.getType(), is(IQ.Type.result));
        assertThat("Expected the node's access model to have been updated by the configuration request.", node.getAccessModel(), is(AccessModel.whitelist));
    }
}
