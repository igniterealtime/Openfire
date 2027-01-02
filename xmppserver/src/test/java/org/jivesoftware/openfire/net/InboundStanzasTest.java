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

package org.jivesoftware.openfire.net;

import org.dom4j.io.XMPPPacketReader;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.Connection;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.session.LocalClientSession;
import org.jivesoftware.openfire.session.LocalConnectionMultiplexerSession;
import org.jivesoftware.openfire.spi.ConnectionConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies that no stanza is processed, or counted as handled, once the server starts to stop, and that the ones that are
 * being processed at that time are waited for.
 */
public class InboundStanzasTest
{
    private static final String MESSAGE = "<message to='jane@" + Fixtures.XMPP_DOMAIN + "' type='chat'><body>hello</body></message>";

    private PacketRouter router;
    private Connection connection;
    private LocalClientSession session;
    private StanzaHandler handler;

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
        router = mock(PacketRouter.class);
        final ConnectionConfiguration configuration = mock(ConnectionConfiguration.class);
        when(configuration.getTlsPolicy()).thenReturn(Connection.TLSPolicy.optional);
        connection = mock(Connection.class);
        when(connection.getConfiguration()).thenReturn(configuration);
        session = mock(LocalClientSession.class);
        when(session.getAddress()).thenReturn(new JID("john", Fixtures.XMPP_DOMAIN, "test", true));
        handler = new ClientStanzaHandler(router, connection);
        handler.setSession(session);
        handler.sessionCreated = true;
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
    public void stanzaIsNeitherProcessedNorCountedWhenTheServerStops() throws Exception
    {
        handler.process(MESSAGE, new XMPPPacketReader());
        assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(5)));
        handler.process(MESSAGE, new XMPPPacketReader());

        verify(router, times(1)).route(any(Message.class));
        verify(session, times(1)).incrementClientPacketCount();
    }

    /**
     * A connection manager wraps the stanzas of its clients. As this one is not authenticated, processing results in an error.
     */
    @Test
    public void stanzaFromConnectionManagerIsNotProcessedWhenTheServerStops() throws Exception
    {
        final String route = "<route from='cm.example.org' to='" + Fixtures.XMPP_DOMAIN + "' streamid='abc'>" + MESSAGE + "</route>";
        final LocalConnectionMultiplexerSession multiplexerSession = mock(LocalConnectionMultiplexerSession.class);
        final StanzaHandler multiplexerHandler = new MultiplexerStanzaHandler(router, connection);
        multiplexerHandler.setSession(multiplexerSession);
        multiplexerHandler.sessionCreated = true;

        multiplexerHandler.process(route, new XMPPPacketReader());
        verify(multiplexerSession, times(1)).process(any(Packet.class));
        assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(5)));
        multiplexerHandler.process(route, new XMPPPacketReader());

        verify(multiplexerSession, times(1)).process(any(Packet.class));
    }

    @Test
    public void stanzaThatIsBeingProcessedIsWaitedFor() throws Exception
    {
        final CountDownLatch begun = new CountDownLatch(1);
        final CountDownLatch end = new CountDownLatch(1);
        doAnswer(invocation -> {
            begun.countDown();
            assertTrue(end.await(10, TimeUnit.SECONDS));
            return null;
        }).when(router).route(any(Message.class));
        final CompletableFuture<Void> processing = CompletableFuture.runAsync(() -> {
            try {
                handler.process(MESSAGE, new XMPPPacketReader());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertTrue(begun.await(10, TimeUnit.SECONDS));

        assertFalse(InboundStanzas.getInstance().refuse(Duration.ofMillis(100)), "a stanza is still being processed");
        verify(session, never()).incrementClientPacketCount();
        end.countDown();
        assertTrue(InboundStanzas.getInstance().refuse(Duration.ofSeconds(10)));
        processing.get(10, TimeUnit.SECONDS);
        verify(session, times(1)).incrementClientPacketCount();
    }
}
