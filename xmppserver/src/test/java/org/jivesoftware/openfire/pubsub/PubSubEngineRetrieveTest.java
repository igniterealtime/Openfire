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
import org.jivesoftware.openfire.pubsub.models.PublisherModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.xmpp.forms.DataForm;
import org.xmpp.forms.FormField;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.PacketError;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies behavior of {@link PubSubEngine} for the entity use cases "Retrieve Subscriptions" (XEP-0060 §5.6 /
 * feature 'retrieve-subscriptions'), "Retrieve Affiliations" (XEP-0060 §5.7 / feature 'retrieve-affiliations') and
 * for publish-options preconditions (XEP-0060 §7.1.5 / feature 'publish-options').
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class PubSubEngineRetrieveTest
{
    private static final String NS = "http://jabber.org/protocol/pubsub";
    private static final String NS_ERRORS = "http://jabber.org/protocol/pubsub#errors";

    private final JID user = new JID("user", "example.org", "res");

    private final PacketRouter mockRouter = Mockito.mock(PacketRouter.class);
    private final PubSubEngine engine = new PubSubEngine(mockRouter);
    private final PubSubService mockService = Mockito.mock(PubSubService.class);

    private IQ build(final String action, final String nodeId)
    {
        final IQ iq = new IQ(IQ.Type.get);
        iq.setFrom(user);
        final Element pubsub = iq.setChildElement("pubsub", NS);
        final Element actionElement = pubsub.addElement(action);
        if (nodeId != null) {
            actionElement.addAttribute("node", nodeId);
        }
        return iq;
    }

    private IQ capture()
    {
        final ArgumentCaptor<IQ> captor = ArgumentCaptor.forClass(IQ.class);
        Mockito.verify(mockRouter).route(captor.capture());
        return captor.getValue();
    }

    private Node mockNode(final String id)
    {
        final Node node = Mockito.mock(Node.class);
        Mockito.when(node.getUniqueIdentifier()).thenReturn(new Node.UniqueIdentifier("service", id));
        Mockito.when(node.isRootCollectionNode()).thenReturn(false);
        Mockito.when(node.isCollectionNode()).thenReturn(false);
        Mockito.when(node.isMultipleSubscriptionsEnabled()).thenReturn(false);
        return node;
    }

    private NodeSubscription mockSubscription(final Node node, final NodeSubscription.State state)
    {
        final NodeSubscription subscription = Mockito.mock(NodeSubscription.class);
        Mockito.when(subscription.getNode()).thenReturn(node);
        Mockito.when(subscription.getJID()).thenReturn(user.asBareJID());
        Mockito.when(subscription.getState()).thenReturn(state);
        Mockito.when(subscription.getID()).thenReturn("sub1");
        return subscription;
    }

    /**
     * XEP-0060 §5.6.2: A service that supports 'retrieve-subscriptions' returns all of the requester's subscriptions
     * at the service, including the node and state of each.
     */
    @Test
    public void testRetrieveSubscriptionsReturnsAllSubscriptions() throws Exception
    {
        final Node n1 = mockNode("n1");
        final Node n2 = mockNode("n2");
        final NodeSubscription s1 = mockSubscription(n1, NodeSubscription.State.subscribed);
        final NodeSubscription s2 = mockSubscription(n2, NodeSubscription.State.pending);
        Mockito.when(n1.getSubscriptions(user.asBareJID())).thenReturn(List.of(s1));
        Mockito.when(n2.getSubscriptions(user.asBareJID())).thenReturn(List.of(s2));
        Mockito.when(mockService.getNodes()).thenReturn(List.of(n1, n2));

        engine.process(mockService, build("subscriptions", null));

        final IQ response = capture();
        assertEquals(IQ.Type.result, response.getType());
        final List<Element> subs = response.getChildElement().element("subscriptions").elements("subscription");
        assertEquals(2, subs.size());
        assertEquals("n1", subs.get(0).attributeValue("node"));
        assertEquals("subscribed", subs.get(0).attributeValue("subscription"));
        assertEquals("n2", subs.get(1).attributeValue("node"));
        assertEquals("pending", subs.get(1).attributeValue("subscription"));
    }

    /**
     * XEP-0060 §5.6.2: When the requester has no subscriptions, the service returns an empty &lt;subscriptions/&gt;
     * element in a result IQ.
     */
    @Test
    public void testRetrieveSubscriptionsWithNoSubscriptionsReturnsEmptyResult() throws Exception
    {
        final Node n1 = mockNode("n1");
        Mockito.when(n1.getSubscriptions(user.asBareJID())).thenReturn(List.of());
        Mockito.when(mockService.getNodes()).thenReturn(List.of(n1));

        engine.process(mockService, build("subscriptions", null));

        final IQ response = capture();
        assertEquals(IQ.Type.result, response.getType());
        assertEquals(0, response.getChildElement().element("subscriptions").elements("subscription").size());
    }

    /**
     * XEP-0060 §5.6.2 (with node attribute): Retrieving subscriptions for a specific node returns only that node's
     * subscriptions.
     */
    @Test
    public void testRetrieveSubscriptionsForSpecificNode() throws Exception
    {
        final Node n1 = mockNode("n1");
        final NodeSubscription s1 = mockSubscription(n1, NodeSubscription.State.subscribed);
        Mockito.when(n1.getSubscriptions(user.asBareJID())).thenReturn(List.of(s1));
        Mockito.when(mockService.getNode("n1")).thenReturn(n1);

        engine.process(mockService, build("subscriptions", "n1"));

        final IQ response = capture();
        assertEquals(IQ.Type.result, response.getType());
        assertEquals(1, response.getChildElement().element("subscriptions").elements("subscription").size());
    }

    /**
     * XEP-0060 §5.6.3.2 (error cases): Retrieving subscriptions for a node that does not exist is expected to
     * result in an &lt;item-not-found/&gt; error.
     */
    @Test
    public void testRetrieveSubscriptionsForNonExistentNodeReturnsItemNotFound() throws Exception
    {
        Mockito.when(mockService.getNode("missing")).thenReturn(null);

        engine.process(mockService, build("subscriptions", "missing"));

        final IQ response = capture();
        assertEquals(IQ.Type.error, response.getType());
        assertEquals(PacketError.Condition.item_not_found, response.getError().getCondition());
    }

    /**
     * XEP-0060 §5.7.2: A service that supports 'retrieve-affiliations' returns the requester's affiliations at the
     * service.
     */
    @Test
    public void testRetrieveAffiliationsReturnsAffiliations() throws Exception
    {
        final Node n1 = mockNode("n1");
        final NodeAffiliate affiliate = Mockito.mock(NodeAffiliate.class);
        Mockito.when(affiliate.getNode()).thenReturn(n1);
        Mockito.when(affiliate.getJID()).thenReturn(user.asBareJID());
        Mockito.when(affiliate.getAffiliation()).thenReturn(NodeAffiliate.Affiliation.publisher);
        Mockito.when(n1.getAffiliate(user.asBareJID())).thenReturn(affiliate);
        Mockito.when(mockService.getNodes()).thenReturn(List.of(n1));

        engine.process(mockService, build("affiliations", null));

        final IQ response = capture();
        assertEquals(IQ.Type.result, response.getType());
        final List<Element> affs = response.getChildElement().element("affiliations").elements("affiliation");
        assertEquals(1, affs.size());
        assertEquals("n1", affs.get(0).attributeValue("node"));
        assertEquals("publisher", affs.get(0).attributeValue("affiliation"));
    }

    /**
     * XEP-0060 §5.7.2: When the requester has no affiliations, the service returns a result IQ containing an empty
     * &lt;affiliations/&gt; element (and not an error).
     */
    @Test
    public void testRetrieveAffiliationsWithNoAffiliationsReturnsEmptyResult() throws Exception
    {
        final Node n1 = mockNode("n1");
        Mockito.when(n1.getAffiliate(user.asBareJID())).thenReturn(null);
        Mockito.when(mockService.getNodes()).thenReturn(List.of(n1));

        engine.process(mockService, build("affiliations", null));

        final IQ response = capture();
        assertEquals(IQ.Type.result, response.getType(), "Expected an empty result, not an error.");
        assertNotNull(response.getChildElement().element("affiliations"));
    }

    /**
     * XEP-0060 §7.1.5 / §7.1.3.5: When a publish request includes publish-options that do not match the node's
     * configuration, the service MUST return a &lt;conflict/&gt; error with a 'precondition-not-met' pubsub condition.
     */
    @Test
    public void testPublishWithMismatchingPublishOptionsReturnsPreconditionNotMet() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        final DataForm config = new DataForm(DataForm.Type.form);
        final FormField persist = config.addField();
        persist.setVariable("pubsub#persist_items");
        persist.addValue("1");
        Mockito.when(node.getConfigurationForm(Mockito.any())).thenReturn(config);
        Mockito.when(node.getPublisherModel()).thenReturn(PublisherModel.open);
        Mockito.when(mockService.getNode("n")).thenReturn(node);

        final IQ iq = new IQ(IQ.Type.set);
        iq.setFrom(user);
        final Element pubsub = iq.setChildElement("pubsub", NS);
        final Element publish = pubsub.addElement("publish");
        publish.addAttribute("node", "n");
        publish.addElement("item").addAttribute("id", "i1").addElement("entry", "urn:example:payload");
        final DataForm options = new DataForm(DataForm.Type.submit);
        final FormField formType = options.addField();
        formType.setVariable("FORM_TYPE");
        formType.setType(FormField.Type.hidden);
        formType.addValue("http://jabber.org/protocol/pubsub#publish-options");
        final FormField required = options.addField();
        required.setVariable("pubsub#persist_items");
        required.addValue("0");
        pubsub.addElement("publish-options").add(options.getElement());

        // Publishing is processed asynchronously: wait for completion before verifying.
        engine.process(mockService, iq).get();

        final IQ response = capture();
        assertEquals(IQ.Type.error, response.getType());
        assertEquals(PacketError.Condition.conflict, response.getError().getCondition());
        final Element detail = response.getError().getElement().element("precondition-not-met");
        assertNotNull(detail, "Expected pubsub error condition 'precondition-not-met'");
        assertEquals(NS_ERRORS, detail.getNamespaceURI());
    }
}
