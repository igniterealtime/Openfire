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
package org.jivesoftware.openfire.container;

import org.jivesoftware.Fixtures;
import org.jivesoftware.util.JiveGlobals;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.jivesoftware.openfire.container.AdminConsolePlugin.ADMIN_CONSOLE_CONTENT_SECURITY_POLICY_RESPONSEVALUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Unit tests for how the Content Security Policy entered on the Admin Console Access page is stored.
 *
 * @author Matthew Vivian
 */
public class AdminConsoleContentSecurityPolicyValueTest
{
    private static final String KEY = ADMIN_CONSOLE_CONTENT_SECURITY_POLICY_RESPONSEVALUE.getKey();
    private static final String CUSTOMISED_POLICY = "default-src 'self'; frame-ancestors https://portal.example.org;";

    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @AfterEach
    public void tearDown()
    {
        Fixtures.clearExistingProperties();
    }

    /**
     * Verifies that saving the page with the current default in its field stores nothing, so that a later change of
     * the default reaches the installation.
     */
    @Test
    public void testSavingCurrentDefaultStoresNothing()
    {
        // Setup test fixture.
        JiveGlobals.setProperty(KEY, CUSTOMISED_POLICY);

        // Execute system under test.
        AdminConsolePlugin.saveContentSecurityPolicyResponseValue(" " + ADMIN_CONSOLE_CONTENT_SECURITY_POLICY_RESPONSEVALUE.getDefaultValue() + " ");

        // Verify results.
        assertNull(JiveGlobals.getProperty(KEY), "saving the current default must leave no stored value");
        assertEquals(ADMIN_CONSOLE_CONTENT_SECURITY_POLICY_RESPONSEVALUE.getDefaultValue(), ADMIN_CONSOLE_CONTENT_SECURITY_POLICY_RESPONSEVALUE.getValue(), "the default must apply when no value is stored");
    }

    /**
     * Verifies that saving the page with an empty field stores nothing, so that the default applies.
     */
    @Test
    public void testSavingEmptyFieldStoresNothing()
    {
        // Setup test fixture.
        JiveGlobals.setProperty(KEY, CUSTOMISED_POLICY);

        // Execute system under test.
        AdminConsolePlugin.saveContentSecurityPolicyResponseValue("  ");

        // Verify results.
        assertNull(JiveGlobals.getProperty(KEY), "saving an empty field must leave no stored value");
    }

    /**
     * Verifies that saving the page with a customised policy stores it, without surrounding whitespace.
     */
    @Test
    public void testSavingCustomisedPolicyStoresIt()
    {
        // Execute system under test.
        AdminConsolePlugin.saveContentSecurityPolicyResponseValue(" " + CUSTOMISED_POLICY + " ");

        // Verify results.
        assertEquals(CUSTOMISED_POLICY, JiveGlobals.getProperty(KEY), "a customised policy must be stored, trimmed");
    }
}
