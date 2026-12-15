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
import org.jivesoftware.openfire.pubsub.models.AccessModel;
import org.jivesoftware.openfire.pubsub.models.PublisherModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.PacketError;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies behavior of {@link PubSubEngine} for XEP-0060 access-model enforcement of publish requests (§7.1.3.5)
 * and for item retrieval options of the "Retrieve Items from a Node" use case (§6.5), specifically the
 * 'pubsub#max_items' attribute (§6.5.7) and retrieval of a specific item by ID (§6.5.8).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class PubSubEngineAccessAndItemsTest
{
    private static final String NS = "http://jabber.org/protocol/pubsub";

    private final JID user = new JID("user", "example.org", "res");

    private final PacketRouter mockRouter = Mockito.mock(PacketRouter.class);
    private final PubSubEngine engine = new PubSubEngine(mockRouter);
    private final PubSubService mockService = Mockito.mock(PubSubService.class);

    private IQ capture()
    {
        final ArgumentCaptor<IQ> captor = ArgumentCaptor.forClass(IQ.class);
        Mockito.verify(mockRouter).route(captor.capture());
        return captor.getValue();
    }

    private IQ buildPublish(final String nodeId, final String itemId)
    {
        final IQ iq = new IQ(IQ.Type.set);
        iq.setFrom(user);
        final Element pubsub = iq.setChildElement("pubsub", NS);
        final Element publish = pubsub.addElement("publish");
        publish.addAttribute("node", nodeId);
        publish.addElement("item").addAttribute("id", itemId).addElement("entry", "urn:example:payload");
        return iq;
    }

    /**
     * XEP-0060 §7.1.3.5: A publisher that does not have the affiliation required by the node's publisher model
     * (here: 'publishers', requiring a 'publisher' or 'owner' affiliation) MUST be rejected with a &lt;forbidden/&gt;
     * error, and the item must not be published.
     */
    @Test
    public void testPublishWithoutRequiredAffiliationReturnsForbidden() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isCollectionNode()).thenReturn(false);
        Mockito.when(node.getPublisherModel()).thenReturn(PublisherModel.publishers);
        Mockito.when(node.getAffiliate(user.asBareJID())).thenReturn(null); // no affiliation ("none")
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        Mockito.when(mockService.isServiceAdmin(user)).thenReturn(false);

        engine.process(mockService, buildPublish("n", "i1")).get();

        final IQ response = capture();
        assertEquals(IQ.Type.error, response.getType());
        assertEquals(PacketError.Condition.forbidden, response.getError().getCondition());
    }

    /**
     * XEP-0060 §7.1.3.5: A 'none'-affiliated user publishing to a node whose publisher model is 'publishers'
     * (which requires 'publisher' or 'owner' affiliation) MUST also be rejected with &lt;forbidden/&gt;.
     */
    @Test
    public void testPublishWithNoneAffiliationOnPublishersOnlyNodeReturnsForbidden() throws Exception
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isCollectionNode()).thenReturn(false);
        Mockito.when(node.getPublisherModel()).thenReturn(PublisherModel.publishers);
        final NodeAffiliate affiliate = Mockito.mock(NodeAffiliate.class);
        Mockito.when(affiliate.getAffiliation()).thenReturn(NodeAffiliate.Affiliation.none);
        Mockito.when(node.getAffiliate(user.asBareJID())).thenReturn(affiliate);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        Mockito.when(mockService.isServiceAdmin(user)).thenReturn(false);

        engine.process(mockService, buildPublish("n", "i1")).get();

        final IQ response = capture();
        assertEquals(IQ.Type.error, response.getType());
        assertEquals(PacketError.Condition.forbidden, response.getError().getCondition());
    }

    private Node mockLeafNodeForRetrieval()
    {
        final LeafNode node = Mockito.mock(LeafNode.class);
        Mockito.when(node.isCollectionNode()).thenReturn(false);
        Mockito.when(node.getAccessModel()).thenReturn(AccessModel.open);
        Mockito.when(node.getUniqueIdentifier()).thenReturn(new Node.UniqueIdentifier("service", "n"));
        Mockito.when(node.isMultipleSubscriptionsEnabled()).thenReturn(false);
        Mockito.when(mockService.getNode("n")).thenReturn(node);
        return node;
    }

    private IQ buildItemsRequest(final String maxItems, final String... itemIds)
    {
        final IQ iq = new IQ(IQ.Type.get);
        iq.setFrom(user);
        final Element pubsub = iq.setChildElement("pubsub", NS);
        final Element items = pubsub.addElement("items");
        items.addAttribute("node", "n");
        if (maxItems != null) {
            items.addAttribute("max_items", maxItems);
        }
        for (final String id : itemIds) {
            items.addElement("item").addAttribute("id", id);
        }
        return iq;
    }

    /**
     * XEP-0060 §6.5.7: When a retrieval request includes a 'max_items' attribute, the service MUST return only
     * the N most recent items, as requested.
     */
    @Test
    public void testRetrieveItemsWithMaxItemsLimitsResultSet() throws Exception
    {
        final LeafNode node = (LeafNode) mockLeafNodeForRetrieval();
        final PublishedItem item1 = Mockito.mock(PublishedItem.class);
        Mockito.when(item1.getID()).thenReturn("i1");
        Mockito.when(node.getPublishedItems(2)).thenReturn(List.of(item1));

        final IQ request = buildItemsRequest("2");
        engine.process(mockService, request);

        Mockito.verify(node).getPublishedItems(2);
        Mockito.verify(node, Mockito.never()).getPublishedItems();
        Mockito.verify(node).sendPublishedItems(request, List.of(item1));
    }

    /**
     * XEP-0060 §6.5.8: When a retrieval request specifies one or more &lt;item id='...'/&gt; elements, the service
     * MUST return only the items with matching IDs, and MUST NOT include items that do not exist.
     */
    @Test
    public void testRetrieveSpecificItemByIdReturnsOnlyThatItem() throws Exception
    {
        final LeafNode node = (LeafNode) mockLeafNodeForRetrieval();
        final PublishedItem item1 = Mockito.mock(PublishedItem.class);
        Mockito.when(item1.getID()).thenReturn("i1");
        Mockito.when(node.getPublishedItem("i1")).thenReturn(item1);
        Mockito.when(node.getPublishedItem("missing")).thenReturn(null);

        final IQ request = buildItemsRequest(null, "i1", "missing");
        engine.process(mockService, request);

        Mockito.verify(node).sendPublishedItems(request, List.of(item1));
    }

    /**
     * XEP-0060 §5.7.2: when the requester has no stored affiliations, the response's &lt;affiliations/&gt; element
     * must be empty. This must hold even when the request itself included an (erroneous) &lt;affiliation/&gt; child
     * element, as the response is built from a copy of the request's child element, which must not leak unrelated
     * content into the (successful) response.
     */
    @Test
    public void testGetAffiliationsWithNoStoredAffiliationsReturnsEmptyAffiliationsElement() throws Exception
    {
        Mockito.when(mockService.getNodes()).thenReturn(List.of());

        final IQ iq = new IQ(IQ.Type.get);
        iq.setFrom(user);
        final Element pubsub = iq.setChildElement("pubsub", NS);
        final Element affiliations = pubsub.addElement("affiliations");
        // Simulate a client erroneously including an <affiliation/> child in the request.
        affiliations.addElement("affiliation").addAttribute("node", "some-node").addAttribute("affiliation", "owner");

        engine.process(mockService, iq).get();

        final IQ response = capture();
        assertEquals(IQ.Type.result, response.getType(), "A get-affiliations request must be answered with a result IQ when the requester has no stored affiliations.");
        final Element responseAffiliations = response.getChildElement().element("affiliations");
        assertNotNull(responseAffiliations, "The response must contain an <affiliations/> element.");
        assertTrue(responseAffiliations.elements().isEmpty(), "The response's <affiliations/> element must not contain any <affiliation/> child when the requester has no stored affiliations, even if the request erroneously included one.");
    }
}
