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
package org.jivesoftware.openfire.privacy;

import org.jivesoftware.database.DbConnectionManager;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.lang.reflect.Constructor;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class PrivacyListProviderTest {

    @Test
    void failedStartupCountStillLoadsPrivacyLists() throws Exception {
        assertPrivacyListsLoadedAfterStartup(null, true, Map.of("list", true));
    }

    @Test
    void zeroStartupCountSkipsPrivacyListLookup() throws Exception {
        assertPrivacyListsLoadedAfterStartup(0, true, Collections.emptyMap());
    }

    @Test
    void nonzeroStartupCountLoadsPrivacyLists() throws Exception {
        assertPrivacyListsLoadedAfterStartup(1, true, Map.of("list", true));
    }

    @Test
    void missingStartupCountStillLoadsPrivacyLists() throws Exception {
        assertPrivacyListsLoadedAfterStartup(0, false, Map.of("list", true));
    }

    private void assertPrivacyListsLoadedAfterStartup(Integer count, boolean hasCount, Map<String, Boolean> expected) throws Exception {
        final Connection connection = mock(Connection.class);
        final PreparedStatement countStatement = mock(PreparedStatement.class);
        final PreparedStatement listStatement = mock(PreparedStatement.class);
        final ResultSet countResult = mock(ResultSet.class);
        final ResultSet listResult = mock(ResultSet.class);
        when(connection.prepareStatement("SELECT count(*) from ofPrivacyList")).thenReturn(countStatement);
        when(connection.prepareStatement("SELECT name, isDefault FROM ofPrivacyList WHERE username=?")).thenReturn(listStatement);
        if (count == null) {
            when(countStatement.executeQuery()).thenThrow(new SQLException("Count query failed"));
        } else {
            when(countStatement.executeQuery()).thenReturn(countResult);
            when(countResult.next()).thenReturn(hasCount);
            when(countResult.getInt(1)).thenReturn(count);
        }
        when(listStatement.executeQuery()).thenReturn(listResult);
        when(listResult.next()).thenReturn(true, false);
        when(listResult.getString(1)).thenReturn("list");
        when(listResult.getInt(2)).thenReturn(1);

        try (MockedStatic<DbConnectionManager> db = mockStatic(DbConnectionManager.class)) {
            db.when(DbConnectionManager::getConnection).thenReturn(connection);
            final Constructor<PrivacyListProvider> constructor = PrivacyListProvider.class.getDeclaredConstructor();
            constructor.setAccessible(true);
            final PrivacyListProvider provider = constructor.newInstance();

            assertEquals(expected, provider.getPrivacyLists("user"),
                "Privacy list lookup should be skipped only after a successful zero count");
        }
    }
}
