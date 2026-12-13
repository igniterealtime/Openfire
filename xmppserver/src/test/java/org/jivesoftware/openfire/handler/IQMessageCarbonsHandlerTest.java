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
package org.jivesoftware.openfire.handler;

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.SessionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.session.ClientSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.PacketError;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

/**
 * Verifies the implementation of {@link IQMessageCarbonsHandler}
 */
public class IQMessageCarbonsHandlerTest
{
    private static final JID SENDER = new JID("john", Fixtures.XMPP_DOMAIN, "desktop");

    private IQMessageCarbonsHandler handler;

    /**
     * Prepares the Openfire home directory that system properties are read from.
     */
    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
    }

    /**
     * Creates a handler that uses a mocked session manager and server.
     */
    @BeforeEach
    public void setUp() {
        //noinspection deprecation
        XMPPServer.setInstance(Fixtures.mockXMPPServer());
        handler = new IQMessageCarbonsHandler();
        handler.sessionManager = mock(SessionManager.class);
    }

    /**
     * Removes the mocked server.
     */
    @AfterEach
    public void tearDown() {
        //noinspection deprecation
        XMPPServer.setInstance(null);
    }

    /**
     * Verifies that a request to enable Message Carbons from a local address that has no client session is answered
     * with an error, instead of failing.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-2477">OF-2477</a>
     */
    @Test
    public void enableWithoutSessionIsRefused()
    {
        // Setup test fixture.
        when(handler.sessionManager.getSession(SENDER)).thenReturn(null);
        final IQ request = new IQ(IQ.Type.set);
        request.setFrom(SENDER);
        request.setChildElement("enable", "urn:xmpp:carbons:2");

        // Execute system under test.
        final IQ result = handler.handleIQ(request);

        // Verify result.
        assertEquals(IQ.Type.error, result.getType(), "A request from an address without a client session should be answered with an error.");
        assertEquals(PacketError.Condition.not_allowed, result.getError().getCondition(), "A request from an address without a client session should be answered with a 'not-allowed' error.");
    }

    /**
     * Verifies that a request to enable Message Carbons from a client session enables it for that session.
     */
    @Test
    public void enableWithSession()
    {
        // Setup test fixture.
        final ClientSession session = mock(ClientSession.class);
        when(handler.sessionManager.getSession(SENDER)).thenReturn(session);
        final IQ request = new IQ(IQ.Type.set);
        request.setFrom(SENDER);
        request.setChildElement("enable", "urn:xmpp:carbons:2");

        // Execute system under test.
        final IQ result = handler.handleIQ(request);

        // Verify result.
        assertEquals(IQ.Type.result, result.getType(), "A request from a client session should be answered with a result.");
        verify(session, description("Message Carbons should have been enabled for the session.")).setMessageCarbonsEnabled(true);
    }
}
