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
import org.jivesoftware.openfire.spi.ConnectionType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.servlet.AsyncContext;
import javax.servlet.AsyncEvent;
import javax.servlet.AsyncListener;
import javax.servlet.ServletOutputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.net.InetAddress;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * Verifies that a BOSH request is not answered as if it was received, when its data is not processed because the server stops.
 */
public class HttpSessionStopTest
{
    private HttpSession.HttpVirtualConnection connection;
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
        session = createSession(Duration.ofSeconds(60), 1);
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
        assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(5)));

        final AsyncContext request = request(2);

        verifyRefused(request);
    }

    /**
     * The data of a request that arrived before the one with the preceding request ID is not processed either.
     */
    @Test
    public void requestThatWaitsForTheRefusedOneIsRefused() throws Exception
    {
        final AsyncContext third = request(3);
        assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(5)));

        final AsyncContext second = request(2);

        verifyRefused(second);
        verifyRefused(third);
    }

    @Test
    public void requestThatFollowsTheRefusedOneIsRefused() throws Exception
    {
        assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(5)));

        final AsyncContext second = request(2);
        final AsyncContext third = request(3);

        verifyRefused(second);
        verifyRefused(third);
    }

    /**
     * The request with the preceding request ID never arrives.
     */
    @Test
    public void requestThatStillWaitsIsRefusedWhenTheSessionIsClosed() throws Exception
    {
        final AsyncContext third = request(3);
        assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(5)));

        connection.closeVirtualConnection(null);

        verifyRefused(third);
    }

    @Test
    public void requestThatStillWaitsIsRefusedWhenItTimesOut() throws Exception
    {
        final AsyncContext third = request(3);
        final ArgumentCaptor<AsyncListener> listener = ArgumentCaptor.forClass(AsyncListener.class);
        verify(third).addListener(listener.capture());
        assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(5)));

        listener.getValue().onTimeout(new AsyncEvent(third));

        verifyRefused(third);
    }

    /**
     * A client sends a request again when it takes its earlier connection for lost.
     */
    @Test
    public void requestThatStillWaitsIsRefusedWhenItIsSentAgain() throws Exception
    {
        final AsyncContext third = request(3);
        assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(5)));

        final AsyncContext repeated = request(3);
        final AsyncContext repeatedOnceMore = request(3);

        verifyRefused(third);
        verifyRefused(repeated);
        verifyRefused(repeatedOnceMore);
    }

    @Test
    public void requestThatTimedOutUnprocessedIsRefusedWhenItIsSentAgain() throws Exception
    {
        final AsyncContext third = request(3);
        final ArgumentCaptor<AsyncListener> listener = ArgumentCaptor.forClass(AsyncListener.class);
        verify(third).addListener(listener.capture());
        listener.getValue().onTimeout(new AsyncEvent(third));
        assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(5)));

        final AsyncContext repeated = request(3);

        verifyRefused(repeated);
    }

    /**
     * A request to pause has all connections answered.
     */
    @Test
    public void requestThatStillWaitsIsRefusedWhenTheSessionIsPaused() throws Exception
    {
        final AsyncContext third = request(3);
        assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(5)));

        try {
            request("<body xmlns='http://jabber.org/protocol/httpbind' rid='2' sid='stopping' pause='10'/>");
        } catch (HttpConnectionClosedException e) {
            // The connection of the request to pause itself can have been closed too.
        }

        verifyRefused(third);
    }

    @Test
    public void requestOfPollingSessionIsRefusedWhenTheServerStops() throws Exception
    {
        session = createSession(Duration.ZERO, 0);
        assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(5)));

        final AsyncContext request = request(2);

        verifyRefused(request);
    }

    /**
     * When a task of a session fails, the ones that were scheduled after it are not executed. These are not to be waited for.
     */
    @Test
    public void dataThatIsNotProcessedAfterAFailureIsNotWaitedFor() throws Exception
    {
        final HttpSessionManager manager = HttpBindManager.getInstance().getSessionManager();
        manager.start();
        try {
            final CountDownLatch scheduled = new CountDownLatch(1);
            manager.execute(session, () -> {
                try {
                    scheduled.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("Thrown by a test, on purpose.");
            });
            request(2);
            scheduled.countDown();

            assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(5)));
        } finally {
            manager.stop();
        }
    }

    private HttpSession createSession(final Duration wait, final int hold) throws Exception
    {
        connection = new HttpSession.HttpVirtualConnection(InetAddress.getLoopbackAddress(), null, ConnectionType.BOSH_C2S);
        final HttpSession result = new HttpSession(connection, Fixtures.XMPP_DOMAIN, BasicStreamIDFactory.createStreamID("stopping"), 1,
            null, Locale.ENGLISH, wait, hold, false, Duration.ofSeconds(5), 2, Duration.ofSeconds(60), Duration.ofSeconds(30), 1, 6);
        connection.init(result);
        return result;
    }

    private AsyncContext request(final long rid) throws Exception
    {
        return request("<body xmlns='http://jabber.org/protocol/httpbind' rid='" + rid + "' sid='stopping'>"
            + "<message xmlns='jabber:client' to='jane@" + Fixtures.XMPP_DOMAIN + "'><body>hello</body></message></body>");
    }

    private AsyncContext request(final String body) throws Exception
    {
        final HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.getOutputStream()).thenReturn(mock(ServletOutputStream.class));
        final AsyncContext context = mock(AsyncContext.class);
        when(context.getRequest()).thenReturn(mock(HttpServletRequest.class));
        when(context.getResponse()).thenReturn(response);

        session.forwardRequest(HttpBindBody.from(body), context);
        return context;
    }

    private static void verifyRefused(final AsyncContext context) throws Exception
    {
        final HttpServletResponse response = (HttpServletResponse) context.getResponse();
        verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        verify(response, never()).getOutputStream();
        verify(context).complete();
    }
}
