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
package org.jivesoftware.openfire.nio;

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.session.ConnectionSettings;
import org.jivesoftware.openfire.spi.ConnectionConfiguration;
import org.jivesoftware.openfire.spi.ConnectionType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/**
 * Unit tests for the TLS handshake limit that {@link NettyConnection#startTLS(boolean, boolean)} applies (OF-3515).
 *
 * @author Matthew Vivian
 */
public class NettyConnectionHandshakeTimeoutTest
{
    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @BeforeEach
    public void setUp()
    {
        Fixtures.clearExistingProperties();
    }

    @AfterEach
    public void tearDown()
    {
        Fixtures.clearExistingProperties();
    }

    private static SslHandler newHandler() throws Exception
    {
        return SslContextBuilder.forClient().build().newHandler(ByteBufAllocator.DEFAULT);
    }

    private static ConnectionConfiguration configurationOfType(final ConnectionType type)
    {
        final ConnectionConfiguration configuration = mock(ConnectionConfiguration.class);
        doReturn(type).when(configuration).getType();
        return configuration;
    }

    @Test
    public void testServerHandshakeTimeoutDefaultsToTenSeconds() throws Exception
    {
        // Setup test fixture.
        final SslHandler handler = newHandler();

        // Execute system under test.
        NettyConnection.applyHandshakeTimeout(handler, configurationOfType(ConnectionType.SOCKET_S2S));

        // Verify results.
        assertEquals(10_000L, handler.getHandshakeTimeoutMillis(), "by default, a server-to-server handshake must keep the limit of 10 seconds that applied before it was configurable");
    }

    @Test
    public void testServerHandshakeTimeoutPropertyIsApplied() throws Exception
    {
        // Setup test fixture.
        ConnectionSettings.Server.TLS_HANDSHAKE_TIMEOUT.setValue(Duration.ofSeconds(150));
        final SslHandler handler = newHandler();

        // Execute system under test.
        NettyConnection.applyHandshakeTimeout(handler, configurationOfType(ConnectionType.SOCKET_S2S));

        // Verify results.
        assertEquals(150_000L, handler.getHandshakeTimeoutMillis(), "a server-to-server handshake must be allowed the configured time");
    }

    @Test
    public void testClientHandshakeTimeoutIsNotChangedByTheServerProperty() throws Exception
    {
        // Setup test fixture.
        ConnectionSettings.Server.TLS_HANDSHAKE_TIMEOUT.setValue(Duration.ofSeconds(150));
        final SslHandler handler = newHandler();
        final long defaultLimit = handler.getHandshakeTimeoutMillis();

        // Execute system under test.
        NettyConnection.applyHandshakeTimeout(handler, configurationOfType(ConnectionType.SOCKET_C2S));

        // Verify results.
        assertEquals(defaultLimit, handler.getHandshakeTimeoutMillis(), "a client handshake must keep the default limit, as the property is for server-to-server connections");
    }
}
