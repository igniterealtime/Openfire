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
import org.jivesoftware.openfire.nio.NegotiationProgress;
import org.jivesoftware.openfire.nio.NettyConnection;
import org.jivesoftware.openfire.session.DomainPair;
import org.jivesoftware.openfire.spi.ConnectionConfiguration;
import org.jivesoftware.util.JiveGlobals;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmlpull.v1.XmlPullParserFactory;
import org.xmpp.packet.StreamError;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.*;

/**
 * Verifies which elements {@link RespondingServerStanzaHandler} reports as progress of the negotiation of an outbound
 * server-to-server connection (OF-3515): only the expected negotiation elements, by name and namespace.
 *
 * @author Matthew Vivian
 */
public class RespondingServerStanzaHandlerProgressTest
{
    private static final String REMOTE_DOMAIN = "remote.example.org";

    private NegotiationProgress progress;

    private RespondingServerStanzaHandler handler;

    private XMPPPacketReader reader;

    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @AfterAll
    public static void tearDownClass()
    {
        Fixtures.clearExistingProperties();
    }

    @BeforeEach
    public void setUp() throws Exception
    {
        Fixtures.clearExistingProperties();
        JiveGlobals.setProperty("xmpp.domain", Fixtures.XMPP_DOMAIN);
        XMPPServer.setInstance(Fixtures.mockXMPPServer());

        progress = mock(NegotiationProgress.class);
        reader = newPacketReader();
        handler = new RespondingServerStanzaHandler(mock(PacketRouter.class), connectionStub(progress), new DomainPair(Fixtures.XMPP_DOMAIN, REMOTE_DOMAIN));

        // The stream is open, so that negotiation elements are processed.
        handler.process("<stream:stream xmlns:stream='http://etherx.jabber.org/streams' xmlns='jabber:server' xmlns:db='jabber:server:dialback'"
            + " from='" + REMOTE_DOMAIN + "' to='" + Fixtures.XMPP_DOMAIN + "' id='stream-1' version='1.0'>", reader);
        clearInvocations(progress);
    }

    @AfterEach
    public void tearDown()
    {
        XMPPServer.setInstance(null);
    }

    @Test
    public void testElementWithNegotiationNameInAnotherNamespaceIsNotProgress() throws Exception
    {
        // Execute system under test: an element named as a STARTTLS answer, in a namespace that is not that of STARTTLS.
        handler.process("<proceed xmlns='urn:example:not-tls'/>", reader);

        // Verify results.
        verify(progress, never().description("an element that only shares its name with a negotiation step must not extend the set-up")).stepCompleted();
    }

    @Test
    public void testStreamFeaturesAreProgress() throws Exception
    {
        // Execute system under test.
        handler.process("<stream:features xmlns:stream='http://etherx.jabber.org/streams'/>", reader);

        // Verify results.
        verify(progress, times(1).description("stream features complete a negotiation step")).stepCompleted();
    }

    @Test
    public void testStartTlsAnswerIsProgress() throws Exception
    {
        // Execute system under test.
        handler.process("<proceed xmlns='urn:ietf:params:xml:ns:xmpp-tls'/>", reader);

        // Verify results.
        verify(progress, times(1).description("an answer to STARTTLS completes a negotiation step")).stepCompleted();
    }

    @Test
    public void testSaslAnswerIsProgress() throws Exception
    {
        // Execute system under test.
        handler.process("<failure xmlns='urn:ietf:params:xml:ns:xmpp-sasl'><not-authorized/></failure>", reader);

        // Verify results.
        verify(progress, times(1).description("an answer to a SASL request completes a negotiation step")).stepCompleted();
    }

    @Test
    public void testDialbackResultIsProgress() throws Exception
    {
        // Execute system under test.
        handler.process("<db:result xmlns:db='jabber:server:dialback' from='" + REMOTE_DOMAIN + "' to='" + Fixtures.XMPP_DOMAIN + "' type='invalid'/>", reader);

        // Verify results.
        verify(progress, times(1).description("a dialback result completes a negotiation step")).stepCompleted();
    }

    /**
     * Returns a connection of an outbound attempt that reports progress to the given tracker.
     */
    private static NettyConnection connectionStub(final NegotiationProgress progress)
    {
        final ConnectionConfiguration configuration = mock(ConnectionConfiguration.class, withSettings().lenient());
        doReturn(Connection.TLSPolicy.optional).when(configuration).getTlsPolicy();

        final NettyConnection result = mock(NettyConnection.class, withSettings().lenient());
        doReturn(configuration).when(result).getConfiguration();
        doReturn(Optional.empty()).when(result).getAttemptRecorder();
        doReturn(Optional.of(progress)).when(result).getNegotiationProgress();
        doReturn(Set.of()).when(result).getAdditionalNamespaces();

        final CompletableFuture<Void> closeFuture = new CompletableFuture<>();
        doReturn(closeFuture).when(result).getCloseFuture();
        doAnswer(invocation -> closeFuture.complete(null)).when(result).close(nullable(StreamError.class));
        doAnswer(invocation -> closeFuture.complete(null)).when(result).close();
        return result;
    }

    private static XMPPPacketReader newPacketReader() throws Exception
    {
        final XmlPullParserFactory factory = XmlPullParserFactory.newInstance(MXParser.class.getName(), null);
        factory.setNamespaceAware(true);
        final XMPPPacketReader reader = new XMPPPacketReader();
        reader.setXPPFactory(factory);
        return reader;
    }
}
