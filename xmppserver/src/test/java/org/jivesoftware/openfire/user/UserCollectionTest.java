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
package org.jivesoftware.openfire.user;

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.util.JiveGlobals;
import org.jivesoftware.util.cache.CacheFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Unit tests that verify how {@link UserCollection} iterates over usernames.
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class UserCollectionTest
{
    /**
     * Prepares the Openfire home directory, without database persistence.
     */
    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    /**
     * Uses a mocked server and the stub user provider, which holds two users.
     */
    @BeforeEach
    public void setUp() throws Exception
    {
        CacheFactory.createCache("User").clear();
        JiveGlobals.setProperty(UserManager.USER_PROVIDER.getKey(), Fixtures.StubUserProvider.class.getName());
        XMPPServer.setInstance(Fixtures.mockXMPPServer());

        final UserProvider provider = UserManager.getUserProvider();
        provider.createUser("alice", "secret", "Alice", "alice@example.org");
        provider.createUser("carol", "secret", "Carol", "carol@example.org");
    }

    /**
     * Restores the global state that was changed by the test.
     */
    @AfterEach
    public void tearDown()
    {
        CacheFactory.createCache("User").clear();
        XMPPServer.setInstance(null);
        Fixtures.clearExistingProperties();
    }

    /**
     * Asserts that a username that cannot be used in an XMPP address is skipped, and does not prevent the users that
     * follow it from being iterated over.
     */
    @Test
    public void iterationSkipsUsernameThatCannotBeUsedInAddress()
    {
        // Setup test fixture.
        final UserCollection collection = new UserCollection(new String[] { "alice", "a\tb", "carol" });

        // Execute system under test.
        final List<String> result = new ArrayList<>();
        for (final User user : collection) {
            result.add(user.getUsername());
        }

        // Verify result.
        assertEquals(List.of("alice", "carol"), result, "Expected the users with a valid username to be iterated over, and the other one to be skipped.");
    }
}
