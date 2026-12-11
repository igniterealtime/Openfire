/*
 * Copyright (C) 2026 Ignite Realtime Foundation. All rights reserved.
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

import org.jivesoftware.database.DbConnectionManager;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.MockedStatic;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests that verify how {@link DefaultPubSubPersistenceProvider} loads stored rows that hold an address that is not
 * a valid XMPP address.
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class DefaultPubSubPersistenceProviderLoadTest
{
    /**
     * A value that cannot be used as an XMPP address, as its node part holds a space.
     */
    private static final String INVALID_ADDRESS = "a b@example.org";

    /**
     * A value that is a valid XMPP address.
     */
    private static final String VALID_ADDRESS = "creator@example.org";

    /**
     * The service that the nodes in these tests belong to.
     */
    private static final PubSubService.UniqueIdentifier SERVICE_ID = new PubSubService.UniqueIdentifier("pubsub.example.org");

    /**
     * Asserts that a node whose stored creator is not a valid XMPP address is skipped without an exception.
     */
    @Test
    public void loadNodeSkipsNodeWithInvalidCreator() throws Exception
    {
        // Setup test fixture.
        final DefaultPubSubPersistenceProvider provider = new DefaultPubSubPersistenceProvider();
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("test-node");
        when(rs.getString(5)).thenReturn("parent-node");
        when(rs.getString(22)).thenReturn(INVALID_ADDRESS);
        final Map<Node.UniqueIdentifier, Node> loadedNodes = new HashMap<>();
        final Map<Node.UniqueIdentifier, Node.UniqueIdentifier> parentMappings = new HashMap<>();
        final Set<Node.UniqueIdentifier> skippedNodes = new HashSet<>();

        // Execute system under test.
        assertDoesNotThrow(() -> provider.loadNode(SERVICE_ID, loadedNodes, parentMappings, skippedNodes, rs), "Expected a node with an invalid creator to be skipped without an exception.");

        // Verify result.
        assertTrue(loadedNodes.isEmpty(), "Expected the node with an invalid creator not to be loaded.");
        assertEquals(Set.of(new Node.UniqueIdentifier(SERVICE_ID, "test-node")), skippedNodes, "Expected the node with an invalid creator to be recorded as skipped, so that its descendants can be left out.");
    }

    /**
     * Asserts that the descendants of a skipped node are left out, at every depth, while nodes that do not descend from
     * it are kept, including a node whose parent is missing for another reason.
     */
    @Test
    public void excludeDescendantsOfSkippedNodesLeavesOutDescendantsOnly()
    {
        // Setup test fixture.
        final Node.UniqueIdentifier skipped = new Node.UniqueIdentifier(SERVICE_ID, "skipped");
        final Node.UniqueIdentifier child = new Node.UniqueIdentifier(SERVICE_ID, "child");
        final Node.UniqueIdentifier grandchild = new Node.UniqueIdentifier(SERVICE_ID, "grandchild");
        final Node.UniqueIdentifier kept = new Node.UniqueIdentifier(SERVICE_ID, "kept");
        final Node.UniqueIdentifier independent = new Node.UniqueIdentifier(SERVICE_ID, "independent");
        final Node.UniqueIdentifier unknown = new Node.UniqueIdentifier(SERVICE_ID, "unknown");
        final Node.UniqueIdentifier orphan = new Node.UniqueIdentifier(SERVICE_ID, "orphan");
        final Map<Node.UniqueIdentifier, Node> loadedNodes = new HashMap<>();
        loadedNodes.put(child, mock(Node.class));
        loadedNodes.put(grandchild, mock(Node.class));
        loadedNodes.put(kept, mock(Node.class));
        loadedNodes.put(independent, mock(Node.class));
        loadedNodes.put(orphan, mock(Node.class));
        final Map<Node.UniqueIdentifier, Node.UniqueIdentifier> parentMappings = new HashMap<>();
        parentMappings.put(grandchild, child);
        parentMappings.put(child, skipped);
        parentMappings.put(independent, kept);
        parentMappings.put(orphan, unknown);

        // Execute system under test.
        DefaultPubSubPersistenceProvider.excludeDescendantsOfSkippedNodes(loadedNodes, parentMappings, Set.of(skipped));

        // Verify result.
        assertEquals(Set.of(kept, independent, orphan), loadedNodes.keySet(), "Expected the child and grandchild of the skipped node to be left out, and the other nodes, including one whose parent is missing for another reason, to be kept.");
        assertEquals(Map.of(independent, kept, orphan, unknown), parentMappings, "Expected only the parent mappings of the left-out nodes to be removed.");
    }

    /**
     * Asserts that an affiliation whose stored address is not a valid XMPP address is skipped without an exception.
     */
    @Test
    public void loadAffiliationsSkipsInvalidAddress() throws Exception
    {
        // Setup test fixture.
        final DefaultPubSubPersistenceProvider provider = new DefaultPubSubPersistenceProvider();
        final Node node = mock(Node.class);
        final Map<Node.UniqueIdentifier, Node> nodes = Map.of(new Node.UniqueIdentifier(SERVICE_ID, "test-node"), node);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("test-node");
        when(rs.getString(2)).thenReturn(INVALID_ADDRESS);
        when(rs.getString(3)).thenReturn(NodeAffiliate.Affiliation.publisher.name());

        // Execute system under test.
        assertDoesNotThrow(() -> provider.loadAffiliations(SERVICE_ID, nodes, rs), "Expected an affiliation with an invalid address to be skipped without an exception.");

        // Verify result.
        verify(node, never().description("Expected the affiliation with an invalid address not to be added to the node.")).addAffiliate(any());
    }

    /**
     * Asserts that an affiliation whose stored address is a valid XMPP address is added to its node.
     */
    @Test
    public void loadAffiliationsAddsValidAddress() throws Exception
    {
        // Setup test fixture.
        final DefaultPubSubPersistenceProvider provider = new DefaultPubSubPersistenceProvider();
        final Node node = mock(Node.class);
        final Map<Node.UniqueIdentifier, Node> nodes = Map.of(new Node.UniqueIdentifier(SERVICE_ID, "test-node"), node);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("test-node");
        when(rs.getString(2)).thenReturn("publisher@example.org");
        when(rs.getString(3)).thenReturn(NodeAffiliate.Affiliation.publisher.name());

        // Execute system under test.
        provider.loadAffiliations(SERVICE_ID, nodes, rs);

        // Verify result.
        verify(node, times(1).description("Expected the affiliation with a valid address to be added to the node.")).addAffiliate(any());
    }

    /**
     * Asserts that a subscription whose stored subscriber is not a valid XMPP address is skipped without an exception.
     */
    @Test
    public void loadSubscriptionsSkipsInvalidAddress() throws Exception
    {
        // Setup test fixture.
        final DefaultPubSubPersistenceProvider provider = new DefaultPubSubPersistenceProvider();
        final PubSubService service = mock(PubSubService.class);
        when(service.getUniqueIdentifier()).thenReturn(SERVICE_ID);
        final Node node = mock(Node.class);
        when(node.getAffiliate(any())).thenReturn(mock(NodeAffiliate.class));
        final Map<Node.UniqueIdentifier, Node> nodes = Map.of(new Node.UniqueIdentifier(SERVICE_ID, "test-node"), node);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("test-node");
        when(rs.getString(2)).thenReturn("sub-1");
        when(rs.getString(3)).thenReturn(INVALID_ADDRESS);
        when(rs.getString(4)).thenReturn("owner@example.org");

        // Execute system under test.
        assertDoesNotThrow(() -> provider.loadSubscriptions(service, nodes, rs), "Expected a subscription with an invalid address to be skipped without an exception.");

        // Verify result.
        verify(node, never().description("Expected the subscription with an invalid address not to be added to the node.")).addSubscription(any());
    }

    /**
     * Asserts that a subscription whose stored owner is not a valid XMPP address is skipped without an exception.
     */
    @Test
    public void loadSubscriptionsSkipsInvalidOwner() throws Exception
    {
        // Setup test fixture.
        final DefaultPubSubPersistenceProvider provider = new DefaultPubSubPersistenceProvider();
        final PubSubService service = mock(PubSubService.class);
        when(service.getUniqueIdentifier()).thenReturn(SERVICE_ID);
        final Node node = mock(Node.class);
        when(node.getAffiliate(any())).thenReturn(mock(NodeAffiliate.class));
        final Map<Node.UniqueIdentifier, Node> nodes = Map.of(new Node.UniqueIdentifier(SERVICE_ID, "test-node"), node);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("test-node");
        when(rs.getString(2)).thenReturn("sub-1");
        when(rs.getString(3)).thenReturn("subscriber@example.org");
        when(rs.getString(4)).thenReturn(INVALID_ADDRESS);

        // Execute system under test.
        assertDoesNotThrow(() -> provider.loadSubscriptions(service, nodes, rs), "Expected a subscription with an invalid owner to be skipped without an exception.");

        // Verify result.
        verify(node, never().description("Expected the subscription with an invalid owner not to be added to the node.")).addSubscription(any());
    }

    /**
     * Asserts that a subscription whose stored subscriber and owner are valid XMPP addresses is added to its node.
     */
    @Test
    public void loadSubscriptionsAddsValidSubscription() throws Exception
    {
        // Setup test fixture.
        final DefaultPubSubPersistenceProvider provider = new DefaultPubSubPersistenceProvider();
        final PubSubService service = mock(PubSubService.class);
        when(service.getUniqueIdentifier()).thenReturn(SERVICE_ID);
        final Node node = mock(Node.class);
        when(node.getAffiliate(any())).thenReturn(mock(NodeAffiliate.class));
        final Map<Node.UniqueIdentifier, Node> nodes = Map.of(new Node.UniqueIdentifier(SERVICE_ID, "test-node"), node);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getString(1)).thenReturn("test-node");
        when(rs.getString(2)).thenReturn("sub-1");
        when(rs.getString(3)).thenReturn("subscriber@example.org");
        when(rs.getString(4)).thenReturn("owner@example.org");
        when(rs.getString(5)).thenReturn(NodeSubscription.State.subscribed.name());
        when(rs.getString(11)).thenReturn("");
        when(rs.getString(12)).thenReturn(NodeSubscription.Type.nodes.name());

        // Execute system under test.
        provider.loadSubscriptions(service, nodes, rs);

        // Verify result.
        verify(node, times(1).description("Expected the subscription with valid addresses to be added to the node.")).addSubscription(any());
    }

    /**
     * Asserts that a node without a parent (such as a root collection node) that is skipped because of its creator is
     * not recorded as skipped, so that its descendants are not left out.
     */
    @Test
    public void loadNodeDoesNotRecordSkippedNodeWithoutParent() throws Exception
    {
        // Setup test fixture.
        final DefaultPubSubPersistenceProvider provider = new DefaultPubSubPersistenceProvider();
        final ResultSet rs = resultSet(List.of(nodeRow("root", null, INVALID_ADDRESS, false)));
        rs.next();
        final Map<Node.UniqueIdentifier, Node> loadedNodes = new HashMap<>();
        final Set<Node.UniqueIdentifier> skippedNodes = new HashSet<>();

        // Execute system under test.
        provider.loadNode(SERVICE_ID, loadedNodes, new HashMap<>(), skippedNodes, rs);

        // Verify result.
        assertTrue(loadedNodes.isEmpty(), "Expected the node with an invalid creator not to be loaded.");
        assertTrue(skippedNodes.isEmpty(), "Expected a skipped node without a parent not to be recorded as skipped, so that its descendants are kept.");
    }

    /**
     * Asserts that loading all nodes of a service leaves out the descendants of a node that is skipped because of its
     * creator, and installs the other nodes.
     */
    @Test
    public void loadNodesLeavesOutDescendantsOfSkippedNode() throws Exception
    {
        // Setup test fixture.
        final DefaultPubSubPersistenceProvider provider = new DefaultPubSubPersistenceProvider();
        final PubSubService service = mockService();
        final ResultSet nodes = resultSet(List.of(
            nodeRow("root", null, VALID_ADDRESS, false),
            nodeRow("skipped", "root", INVALID_ADDRESS, false),
            nodeRow("child", "skipped", VALID_ADDRESS, true),
            nodeRow("other", "root", VALID_ADDRESS, true)));

        // Execute system under test.
        try (final MockedStatic<DbConnectionManager> db = mockDatabase(nodes)) {
            provider.loadNodes(service);
        }

        // Verify result.
        verify(service, never().description("Expected the child of the skipped node not to be installed.")).addNode(argThat(node -> "child".equals(node.getNodeID())));
        verify(service, times(1).description("Expected the root node to be installed.")).addNode(argThat(node -> "root".equals(node.getNodeID())));
        verify(service, times(1).description("Expected the node that does not descend from the skipped node to be installed.")).addNode(argThat(node -> "other".equals(node.getNodeID())));
    }

    /**
     * Asserts that loading all nodes of a service keeps the descendants of a skipped node that has no parent (such as a
     * root collection node), so that the service does not lose all of its nodes.
     */
    @Test
    public void loadNodesKeepsDescendantsOfSkippedNodeWithoutParent() throws Exception
    {
        // Setup test fixture.
        final DefaultPubSubPersistenceProvider provider = new DefaultPubSubPersistenceProvider();
        final PubSubService service = mockService();
        final ResultSet nodes = resultSet(List.of(
            nodeRow("root", null, INVALID_ADDRESS, false),
            nodeRow("child", "root", VALID_ADDRESS, true)));

        // Execute system under test.
        try (final MockedStatic<DbConnectionManager> db = mockDatabase(nodes)) {
            provider.loadNodes(service);
        }

        // Verify result.
        verify(service, times(1).description("Expected the child of a skipped node without a parent to be installed.")).addNode(argThat(node -> "child".equals(node.getNodeID())));
    }

    /**
     * Asserts that loading a single node leaves it out when its parent is skipped because of its creator.
     */
    @Test
    public void loadSingleNodeLeavesOutNodeWhoseParentIsSkipped() throws Exception
    {
        // Setup test fixture.
        final DefaultPubSubPersistenceProvider provider = new DefaultPubSubPersistenceProvider();
        final PubSubService service = mockService();
        final ResultSet node = resultSet(List.of(nodeRow("child", "parent", VALID_ADDRESS, true)));
        final ResultSet parent = resultSet(List.of(nodeRow("parent", "root", INVALID_ADDRESS, false)));

        // Execute system under test.
        try (final MockedStatic<DbConnectionManager> db = mockDatabase(node, parent)) {
            provider.loadNode(service, new Node.UniqueIdentifier(SERVICE_ID, "child"));
        }

        // Verify result.
        verify(service, never().description("Expected no node to be installed, as the parent of the node is skipped.")).addNode(any());
    }

    /**
     * Asserts that loading a single node installs it when its parent cannot be found, as it did before nodes were
     * skipped because of their creator.
     */
    @Test
    public void loadSingleNodeKeepsNodeWhoseParentIsNotFound() throws Exception
    {
        // Setup test fixture.
        final DefaultPubSubPersistenceProvider provider = new DefaultPubSubPersistenceProvider();
        final PubSubService service = mockService();
        final ResultSet node = resultSet(List.of(nodeRow("child", "parent", VALID_ADDRESS, true)));

        // Execute system under test.
        try (final MockedStatic<DbConnectionManager> db = mockDatabase(node)) {
            provider.loadNode(service, new Node.UniqueIdentifier(SERVICE_ID, "child"));
        }

        // Verify result.
        verify(service, times(1).description("Expected the node to be installed, as its parent is missing, not skipped.")).addNode(argThat(n -> "child".equals(n.getNodeID())));
    }

    /**
     * Asserts that loading a single node installs it when its parent is skipped but has no parent of its own (such as a
     * root collection node).
     */
    @Test
    public void loadSingleNodeKeepsNodeWhoseSkippedParentHasNoParent() throws Exception
    {
        // Setup test fixture.
        final DefaultPubSubPersistenceProvider provider = new DefaultPubSubPersistenceProvider();
        final PubSubService service = mockService();
        final ResultSet node = resultSet(List.of(nodeRow("child", "root", VALID_ADDRESS, true)));
        final ResultSet parent = resultSet(List.of(nodeRow("root", null, INVALID_ADDRESS, false)));

        // Execute system under test.
        try (final MockedStatic<DbConnectionManager> db = mockDatabase(node, parent)) {
            provider.loadNode(service, new Node.UniqueIdentifier(SERVICE_ID, "child"));
        }

        // Verify result.
        verify(service, times(1).description("Expected the node to be installed, as its skipped parent has no parent of its own.")).addNode(argThat(n -> "child".equals(n.getNodeID())));
    }

    /**
     * Creates a pubsub service that the nodes in these tests belong to.
     *
     * @return a mocked service
     */
    private static PubSubService mockService()
    {
        final PubSubService service = mock(PubSubService.class);
        when(service.getServiceID()).thenReturn(SERVICE_ID.getServiceId());
        when(service.getUniqueIdentifier()).thenReturn(SERVICE_ID);
        return service;
    }

    /**
     * Replaces the database with one whose queries return the provided result sets in order, followed by empty result
     * sets. The caller must close the returned mock.
     *
     * @param results the results of the first queries
     * @return the static mock of the database connection manager
     */
    private static MockedStatic<DbConnectionManager> mockDatabase(final ResultSet... results) throws Exception
    {
        final Connection con = mock(Connection.class);
        final PreparedStatement pstmt = mock(PreparedStatement.class);
        when(con.prepareStatement(anyString())).thenReturn(pstmt);
        final Deque<ResultSet> queue = new ArrayDeque<>(List.of(results));
        when(pstmt.executeQuery()).thenAnswer(invocation -> queue.isEmpty() ? resultSet(List.of()) : queue.poll());
        final MockedStatic<DbConnectionManager> db = mockStatic(DbConnectionManager.class);
        db.when(DbConnectionManager::getConnection).thenReturn(con);
        return db;
    }

    /**
     * Creates the columns of a stored node, as read by the provider, with defaults for the columns that these tests do
     * not care about.
     *
     * @param nodeId the ID of the node
     * @param parent the ID of the parent node, or null for a node without a parent
     * @param creator the stored creator of the node
     * @param leaf true for a leaf node, false for a collection node
     * @return the columns of the row, by index
     */
    private static Map<Integer, Object> nodeRow(final String nodeId, final String parent, final String creator, final boolean leaf)
    {
        final Map<Integer, Object> row = new HashMap<>();
        row.put(1, nodeId);
        row.put(2, leaf ? 1 : 0);
        row.put(3, "0");
        row.put(4, "0");
        row.put(5, parent);
        row.put(15, "publishers");
        row.put(18, "open");
        row.put(22, creator);
        row.put(27, CollectionNode.LeafNodeAssociationPolicy.all.name());
        return row;
    }

    /**
     * Creates a result set that returns the provided rows.
     *
     * @param rows the columns of each row, by index
     * @return a mocked result set
     */
    private static ResultSet resultSet(final List<Map<Integer, Object>> rows)
    {
        final int[] cursor = {-1};
        return mock(ResultSet.class, invocation -> {
            switch (invocation.getMethod().getName()) {
                case "next":
                    cursor[0]++;
                    return cursor[0] < rows.size();
                case "getString":
                    return (String) rows.get(cursor[0]).get(invocation.<Integer>getArgument(0));
                case "getInt":
                    final Object value = rows.get(cursor[0]).get(invocation.<Integer>getArgument(0));
                    return value == null ? 0 : (Integer) value;
                default:
                    return Answers.RETURNS_DEFAULTS.answer(invocation);
            }
        });
    }
}
