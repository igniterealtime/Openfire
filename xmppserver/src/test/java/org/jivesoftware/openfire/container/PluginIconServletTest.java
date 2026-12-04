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
import org.jivesoftware.openfire.XMPPServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link PluginIconServlet}.
 *
 * @author Matthew Vivian
 */
public class PluginIconServletTest
{
    private static final String CANONICAL_NAME = "testplugin";
    private static final byte[] ICON_BYTES = { 1, 2, 3, 4 };

    @TempDir
    Path pluginDir;

    private PluginManager pluginManager;
    private HttpServletRequest request;
    private HttpServletResponse response;
    private ByteArrayOutputStream written;

    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @BeforeEach
    public void setUp() throws Exception
    {
        pluginManager = mock(PluginManager.class);
        final XMPPServer server = Fixtures.mockXMPPServer();
        doReturn(pluginManager).when(server).getPluginManager();
        //noinspection deprecation
        XMPPServer.setInstance(server);

        request = mock(HttpServletRequest.class);
        when(request.getParameter("plugin")).thenReturn(CANONICAL_NAME);

        written = new ByteArrayOutputStream();
        response = mock(HttpServletResponse.class);
        when(response.getOutputStream()).thenReturn(new ServletOutputStream() {
            @Override public boolean isReady() { return true; }
            @Override public void setWriteListener(final WriteListener writeListener) {}
            @Override public void write(final int b) { written.write(b); }
        });
    }

    @AfterEach
    public void tearDown()
    {
        Fixtures.clearExistingProperties();
    }

    /**
     * Verifies that a PNG icon is served with its content type, and without resetting the response: a reset would
     * remove the headers that the admin console's filters set before the servlet runs, such as X-Content-Type-Options
     * and the Content Security Policy.
     */
    @Test
    public void testServesPngIconWithoutDiscardingFilterHeaders() throws Exception
    {
        // Setup test fixture.
        givenIcon("logo_small.png");

        // Execute system under test.
        new PluginIconServlet().doGet(request, response);

        // Verify results.
        verify(response, never().description("the response must not be reset, as that discards the headers set by the filters")).reset();
        verify(response, description("a PNG icon must be declared as image/png")).setContentType("image/png");
        assertArrayEquals(ICON_BYTES, written.toByteArray(), "the icon must be written to the response");
    }

    /**
     * Verifies that a GIF icon is served with its content type.
     */
    @Test
    public void testServesGifIconWithContentType() throws Exception
    {
        // Setup test fixture.
        givenIcon("logo_small.gif");

        // Execute system under test.
        new PluginIconServlet().doGet(request, response);

        // Verify results.
        verify(response, description("a GIF icon must be declared as image/gif")).setContentType("image/gif");
        assertArrayEquals(ICON_BYTES, written.toByteArray(), "the icon must be written to the response");
    }

    /**
     * Verifies that an icon whose type cannot be declared is refused rather than served without a content type, which
     * would leave the browser to guess what the content is.
     */
    @Test
    public void testRefusesIconOfUnknownType() throws Exception
    {
        // Setup test fixture.
        givenIcon("logo_small.svg");

        // Execute system under test.
        new PluginIconServlet().doGet(request, response);

        // Verify results.
        verify(response, description("an icon of unknown type must be answered with 404")).sendError(HttpServletResponse.SC_NOT_FOUND);
        verify(response, never().description("no content type must be declared for an icon that is refused")).setContentType(anyString());
        assertArrayEquals(new byte[0], written.toByteArray(), "nothing of the icon must be written to the response");
    }

    private void givenIcon(final String fileName) throws Exception
    {
        final Path icon = Files.write(pluginDir.resolve(fileName), ICON_BYTES);
        final PluginMetadata metadata = mock(PluginMetadata.class);
        when(metadata.getIcon()).thenReturn(icon.toUri().toURL());
        when(pluginManager.getMetadata(CANONICAL_NAME)).thenReturn(metadata);
    }
}
