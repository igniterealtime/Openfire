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
package org.jivesoftware.openfire.http;

import org.jivesoftware.Fixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Set;

import static org.mockito.Mockito.*;

/**
 * Verifies the implementation of {@link HttpBindServlet}
 */
public class HttpBindServletTest
{
    /**
     * Prepares the Openfire home directory and lets system properties be set without a database.
     */
    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    /**
     * Starts each test with the default value of the CORS properties.
     */
    @BeforeEach
    @AfterEach
    public void resetProperties() {
        Fixtures.clearExistingProperties();
    }

    /**
     * Verifies that the CORS response headers use the values configured by the administrator, rather than the defaults.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3224">OF-3224</a>
     */
    @Test
    public void corsHeadersUseConfiguredValues() throws Exception
    {
        // Setup test fixture.
        HttpBindManager.HTTP_BIND_CORS_ENABLED.setValue(true);
        HttpBindManager.HTTP_BIND_CORS_ALLOW_METHODS.setValue(Set.of("POST"));
        HttpBindManager.HTTP_BIND_CORS_ALLOW_HEADERS.setValue(Set.of("Content-Type"));
        HttpBindManager.HTTP_BIND_CORS_MAX_AGE.setValue(Duration.ofMinutes(5));

        final HttpBindManager boshManager = mock(HttpBindManager.class);
        when(boshManager.isAllOriginsAllowed()).thenReturn(true);
        final HttpBindServlet servlet = new HttpBindServlet();
        final Field field = HttpBindServlet.class.getDeclaredField("boshManager");
        field.setAccessible(true);
        field.set(servlet, boshManager);

        final HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn("OPTIONS");
        final HttpServletResponse response = mock(HttpServletResponse.class);

        // Execute system under test.
        servlet.service(request, response);

        // Verify result.
        verify(response, description("The configured CORS methods should have been used.")).setHeader("Access-Control-Allow-Methods", "POST");
        verify(response, description("The configured CORS headers should have been used.")).setHeader("Access-Control-Allow-Headers", "Content-Type");
        verify(response, description("The configured CORS max age should have been used.")).setHeader("Access-Control-Max-Age", "300");
    }
}
