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
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.net.InboundStanzas;
import org.jivesoftware.openfire.spi.BasicStreamIDFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.servlet.AsyncContext;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * Verifies that a BOSH request is not answered as if it was received, when its data is not processed because the server stops.
 */
public class HttpSessionStopTest
{
    private HttpSession session;

    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @BeforeEach
    public void setUp() throws Exception
    {
        //noinspection deprecation
        XMPPServer.setInstance(Fixtures.mockXMPPServer());
        session = new HttpSession(mock(HttpSession.HttpVirtualConnection.class), Fixtures.XMPP_DOMAIN, BasicStreamIDFactory.createStreamID("stopping"), 1,
            null, Locale.ENGLISH, Duration.ofSeconds(60), 1, false, Duration.ofSeconds(5), 2, Duration.ofSeconds(60), Duration.ofSeconds(30), 1, 6);
    }

    @AfterEach
    public void tearDown()
    {
        InboundStanzas.getInstance().accept();
        Fixtures.clearExistingProperties();
        //noinspection deprecation
        XMPPServer.setInstance(null);
    }

    @Test
    public void requestIsRefusedWhenTheServerStops() throws Exception
    {
        final HttpServletResponse response = mock(HttpServletResponse.class);
        final AsyncContext context = mock(AsyncContext.class);
        when(context.getRequest()).thenReturn(mock(HttpServletRequest.class));
        when(context.getResponse()).thenReturn(response);
        assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(5)));

        session.forwardRequest(HttpBindBody.from("<body xmlns='http://jabber.org/protocol/httpbind' rid='2' sid='stopping'>"
            + "<message xmlns='jabber:client' to='jane@" + Fixtures.XMPP_DOMAIN + "'><body>hello</body></message></body>"), context);

        verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        verify(response, never()).getOutputStream();
        verify(context).complete();
    }
}
