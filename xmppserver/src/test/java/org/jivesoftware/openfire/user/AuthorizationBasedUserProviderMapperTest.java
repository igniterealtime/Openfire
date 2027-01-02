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
import org.jivesoftware.openfire.admin.AdminManager;
import org.jivesoftware.openfire.admin.AdminProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * Unit tests that verify how {@link AuthorizationBasedUserProviderMapper} chooses a provider when the list of
 * administrators cannot be loaded.
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class AuthorizationBasedUserProviderMapperTest
{
    /**
     * The XMPPServer instance that was set before the test, restored afterwards.
     */
    private XMPPServer originalXMPPServer;

    /**
     * Configures the mapper's providers and replaces the XMPPServer instance with a mock.
     */
    @BeforeEach
    public void setUp() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
        AuthorizationBasedUserProviderMapper.PROPERTY_ADMINPROVIDER_CLASSNAME.setValue(AdminUserProvider.class);
        AuthorizationBasedUserProviderMapper.PROPERTY_USERPROVIDER_CLASSNAME.setValue(RegularUserProvider.class);
        originalXMPPServer = XMPPServer.getInstance();
        XMPPServer.setInstance(Fixtures.mockXMPPServer());
    }

    /**
     * Restores the XMPPServer instance and removes the properties that were set by the test.
     */
    @AfterEach
    public void tearDown()
    {
        XMPPServer.setInstance(originalXMPPServer);
        Fixtures.clearExistingProperties();
    }

    /**
     * Asserts that a user is served by the provider for non-administrators when the list of administrators cannot be
     * loaded, instead of the lookup failing.
     */
    @Test
    public void getUserProviderUsesRegularProviderWhenAdminsCannotBeLoaded()
    {
        // Setup test fixture.
        final AdminProvider adminProvider = mock(AdminProvider.class);
        when(adminProvider.getAdmins()).thenThrow(new IllegalArgumentException("No admin can be used."));
        final AuthorizationBasedUserProviderMapper mapper = new AuthorizationBasedUserProviderMapper();

        try (final MockedStatic<AdminManager> adminManager = mockStatic(AdminManager.class)) {
            adminManager.when(AdminManager::getAdminProvider).thenReturn(adminProvider);

            // Execute system under test.
            final UserProvider result = mapper.getUserProvider("jane");

            // Verify result.
            assertInstanceOf(RegularUserProvider.class, result, "Expected the provider for non-administrators to be used when the list of administrators cannot be loaded.");
        }
    }

    /**
     * A user provider that the mapper uses for administrators.
     */
    public static class AdminUserProvider extends DefaultUserProvider {}

    /**
     * A user provider that the mapper uses for non-administrators.
     */
    public static class RegularUserProvider extends DefaultUserProvider {}
}
