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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

/**
 * Tests cleanup paging against an HSQLDB database.
 *
 * @author Daryl Herzmann
 */
class PubSubSubscriptionMaintenanceTest
{
    /**
     * Verifies that cleanup on HSQLDB pages past the first page, keeps one subscription per node, and leaves excluded
     * services alone.
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void cleansMultiplePagesOnHsqldbWithoutDeletingSurvivorsOrExcludedServices(final boolean excludeService) throws Exception
    {
        // Setup test fixture.
        final String url = "jdbc:hsqldb:mem:" + UUID.randomUUID();
        final String service = "s".repeat(100);
        final String firstNode = "n".repeat(99) + "a";
        final String secondNode = "n".repeat(99) + "b";

        try (Connection setup = DriverManager.getConnection(url, "SA", "")) {
            try (Statement statement = setup.createStatement()) {
                statement.execute("CREATE TABLE ofPubsubSubscription (serviceID VARCHAR(100) NOT NULL, nodeID VARCHAR(100) NOT NULL, id VARCHAR(100) NOT NULL, jid VARCHAR(1024) NOT NULL, owner VARCHAR(1024) NOT NULL, subscriptionType VARCHAR(10) NOT NULL, PRIMARY KEY (serviceID, nodeID, id))");
            }
            try (PreparedStatement insert = setup.prepareStatement("INSERT INTO ofPubsubSubscription VALUES (?, ?, ?, ?, ?, ?)")) {
                for (String node : List.of(firstNode, secondNode)) {
                    for (int id = 0; id < 1004; id++) {
                        insert.setString(1, service);
                        insert.setString(2, node);
                        insert.setString(3, String.format("%0100d", id));
                        insert.setString(4, "jid");
                        insert.setString(5, "owner");
                        insert.setString(6, "items");
                        insert.addBatch();
                    }
                }
                for (int id = 1; id <= 2; id++) {
                    insert.setString(1, "multi");
                    insert.setString(2, "node");
                    insert.setString(3, Integer.toString(id));
                    insert.setString(4, "jid");
                    insert.setString(5, "owner");
                    insert.setString(6, "items");
                    insert.addBatch();
                }
                insert.executeBatch();
            }

            final PubSubSubscriptionMaintenance maintenance = new PubSubSubscriptionMaintenance(
                excludeService ? List.of("multi") : List.of());
            try (MockedStatic<DbConnectionManager> db = mockStatic(DbConnectionManager.class, invocation -> {
                switch (invocation.getMethod().getName()) {
                    case "getConnection":
                        return DriverManager.getConnection(url, "SA", "");
                    case "getTransactionConnection":
                        final Connection connection = DriverManager.getConnection(url, "SA", "");
                        connection.setAutoCommit(false);
                        return connection;
                    case "isTransactionsSupported":
                    case "isRowValueComparisonSupported":
                        return true;
                    case "getDatabaseType":
                        return DbConnectionManager.DatabaseType.hsqldb;
                    case "getResultSetLimitKeyword":
                        return DbConnectionManager.ResultSetLimitKeyword.LIMIT;
                    default:
                        return invocation.callRealMethod();
                }
            })) {
                // Execute system under test.
                maintenance.runCleanup();
            }

            // Verify result.
            final PubSubSubscriptionMaintenance.Progress progress = maintenance.getProgress();
            assertEquals(PubSubSubscriptionMaintenance.Phase.COMPLETED, progress.getPhase(),
                "Cleanup must complete on HSQLDB: " + progress.getError());
            assertEquals(excludeService ? 2006 : 2007, progress.getRemoved(),
                "Cleanup must remove all redundant eligible rows across page boundaries");
            try (PreparedStatement query = setup.prepareStatement("SELECT nodeID, id FROM ofPubsubSubscription WHERE serviceID = ? ORDER BY nodeID")) {
                query.setString(1, service);
                try (ResultSet rows = query.executeQuery()) {
                    for (String node : List.of(firstNode, secondNode)) {
                        assertTrue(rows.next(), "Each eligible node must retain its subscription");
                        assertEquals(node, rows.getString(1), "The survivor must belong to the expected node");
                        assertEquals(String.format("%0100d", 1003), rows.getString(2), "The greatest subscription ID must survive");
                    }
                    assertFalse(rows.next(), "No other subscriptions must remain for the eligible service");
                }
            }
            try (Statement statement = setup.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM ofPubsubSubscription WHERE serviceID = 'multi'")) {
                assertTrue(rows.next(), "The count query must return a result");
                assertEquals(excludeService ? 2 : 1, rows.getInt(1),
                    "The excluded service must retain both subscriptions; otherwise only its survivor remains");
            }
            try (Statement statement = setup.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }

    /**
     * Verifies that databases other than HSQLDB keep the paging predicates without casts.
     */
    @Test
    void preservesPagingPredicatesForOtherDatabases()
    {
        // Setup test fixture.
        final PubSubSubscriptionMaintenance maintenance = new PubSubSubscriptionMaintenance(List.of());
        try (MockedStatic<DbConnectionManager> db = mockStatic(DbConnectionManager.class)) {
            db.when(DbConnectionManager::getDatabaseType).thenReturn(DbConnectionManager.DatabaseType.postgresql);
            db.when(DbConnectionManager::getResultSetLimitKeyword).thenReturn(DbConnectionManager.ResultSetLimitKeyword.LIMIT);

            // Execute system under test.
            final String tupleSql = maintenance.buildPageSql(false, true);
            final String portableSql = maintenance.buildPageSql(false, false);

            // Verify result.
            assertTrue(tupleSql.contains("(serviceID, nodeID, id) > (?, ?, ?)"),
                "Other tuple-capable databases must retain the uncast predicate");
            assertTrue(portableSql.contains("serviceID > ? OR (serviceID = ? AND nodeID > ?)"),
                "Databases without tuple comparisons must retain the expanded predicate");
        }
    }
}
