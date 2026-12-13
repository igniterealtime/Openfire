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
package org.jivesoftware.openfire.websocket;

import org.eclipse.jetty.ee8.websocket.api.RemoteEndpoint;
import org.eclipse.jetty.ee8.websocket.api.Session;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketDeliverer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.StreamError;

import java.net.InetSocketAddress;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Verifies the implementation of {@link WebSocketConnection}
 */
public class WebSocketConnectionTest
{
    /**
     * Prepares the Openfire home directory that system properties are read from.
     */
    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
    }

    /**
     * Verifies that closing a connection whose websocket session has already been cleared (as happens when a client
     * drops its connection without closing the stream) does not throw, and does not treat the missing session as a
     * delivery failure that closes the connection again.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3444">OF-3444</a>
     */
    @Test
    public void closeAfterWebSocketSessionIsGone()
    {
        // Setup test fixture.
        final WebSocketClientConnectionHandler handler = mock(WebSocketClientConnectionHandler.class);
        when(handler.getWsSession()).thenReturn(null);
        final WebSocketConnection connection = spy(new WebSocketConnection(handler, mock(PacketDeliverer.class), new InetSocketAddress("127.0.0.1", 5222)));

        // Execute system under test.
        RuntimeException thrown = null;
        try {
            connection.closeVirtualConnection(new StreamError(StreamError.Condition.internal_server_error));
        } catch (RuntimeException e) {
            thrown = e;
        }

        // Verify result.
        assertNull(thrown, "Closing a connection of which the websocket session has already been cleared should not throw.");
        verify(connection, never().description("A missing websocket session should not be treated as a delivery failure that closes the connection.")).close(any());
    }

    /**
     * Verifies that closing a connection that still has a websocket session sends the stream error and the closing
     * element, and then closes the websocket session.
     */
    @Test
    public void closeWithWebSocketSession() throws Exception
    {
        // Setup test fixture.
        final RemoteEndpoint remote = mock(RemoteEndpoint.class);
        final Session wsSession = mock(Session.class);
        when(wsSession.getRemote()).thenReturn(remote);
        final WebSocketClientConnectionHandler handler = mock(WebSocketClientConnectionHandler.class);
        when(handler.getWsSession()).thenReturn(wsSession);
        final WebSocketConnection connection = new WebSocketConnection(handler, mock(PacketDeliverer.class), new InetSocketAddress("127.0.0.1", 5222));

        // Execute system under test.
        connection.closeVirtualConnection(new StreamError(StreamError.Condition.internal_server_error));

        // Verify result.
        verify(remote, times(2).description("Both the stream error and the closing element should have been sent.")).sendString(anyString());
        verify(wsSession, description("The websocket session should have been closed.")).close();
    }
}
