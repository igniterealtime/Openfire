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

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    private static final String FEATURES_WITH_STARTTLS = "<stream:features xmlns:stream='http://etherx.jabber.org/streams'><starttls xmlns='urn:ietf:params:xml:ns:xmpp-tls'/></stream:features>";

    private static final String FEATURES_WITH_SASL_EXTERNAL = "<stream:features xmlns:stream='http://etherx.jabber.org/streams'><mechanisms xmlns='urn:ietf:params:xml:ns:xmpp-sasl'><mechanism>EXTERNAL</mechanism></mechanisms></stream:features>";

    private static final String SASL_SUCCESS = "<success xmlns='urn:ietf:params:xml:ns:xmpp-sasl'/>";

    private static final String FEATURES_WITH_DIALBACK = "<stream:features xmlns:stream='http://etherx.jabber.org/streams'><dialback xmlns='urn:xmpp:features:dialback'/></stream:features>";

    private NegotiationProgress progress;

    private RespondingServerStanzaHandler handler;

    private XMPPPacketReader reader;

    /**
     * The number of steps reported for the first stream header, which setUp processes.
     */
    private long initialHeaderProgress;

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
        handler.process(streamHeader("stream-1"), reader);
        initialHeaderProgress = mockingDetails(progress).getInvocations().stream().filter(i -> i.getMethod().getName().equals("stepCompleted")).count();
        clearInvocations(progress);
    }

    private static String streamHeader(final String id)
    {
        return "<stream:stream xmlns:stream='http://etherx.jabber.org/streams' xmlns='jabber:server' xmlns:db='jabber:server:dialback'"
            + " from='" + REMOTE_DOMAIN + "' to='" + Fixtures.XMPP_DOMAIN + "' id='" + id + "' version='1.0'>";
    }

    @Test
    public void testInitialStreamHeaderIsProgress()
    {
        // Verify results: the stream header that setUp processed.
        assertEquals(1, initialHeaderProgress, "the first stream header of the remote server completes a negotiation step");
    }

    @Test
    public void testUnsolicitedStreamHeaderIsNotProgress() throws Exception
    {
        // Execute system under test: the remote sends a new stream header, although this server did not restart the stream.
        handler.process(streamHeader("stream-2"), reader);

        // Verify results.
        verify(progress, never().description("a stream header that this server did not ask for must not extend the set-up")).stepCompleted();
    }

    @Test
    public void testStreamHeaderAfterStartTlsIsProgress() throws Exception
    {
        // Setup test fixture: this server asked to start TLS, and the remote agreed.
        handler.process(FEATURES_WITH_STARTTLS, reader);
        handler.process("<proceed xmlns='urn:ietf:params:xml:ns:xmpp-tls'/>", reader);
        clearInvocations(progress);

        // Execute system under test: the remote restarts the stream over TLS.
        handler.process(streamHeader("stream-2"), reader);

        // Verify results.
        verify(progress, times(1).description("the stream header that restarts the stream after STARTTLS completes a negotiation step")).stepCompleted();
    }

    @Test
    public void testStreamHeaderAfterSaslSuccessIsProgress() throws Exception
    {
        // Setup test fixture: SASL EXTERNAL succeeded, so this server restarted the stream.
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        handler.process(SASL_SUCCESS, reader);
        clearInvocations(progress);

        // Execute system under test: the remote restarts the stream.
        handler.process(streamHeader("stream-2"), reader);

        // Verify results.
        verify(progress, times(1).description("the stream header that restarts the stream after SASL completes a negotiation step")).stepCompleted();
    }

    @Test
    public void testSecondStreamHeaderAfterOneRestartIsNotProgress() throws Exception
    {
        // Setup test fixture: SASL EXTERNAL succeeded, and the remote restarted the stream.
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        handler.process(SASL_SUCCESS, reader);
        handler.process(streamHeader("stream-2"), reader);
        clearInvocations(progress);

        // Execute system under test: the remote sends yet another stream header.
        handler.process(streamHeader("stream-3"), reader);

        // Verify results.
        verify(progress, never().description("a restart is expected once, so a further stream header must not extend the set-up")).stepCompleted();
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
    public void testRepeatedStreamFeaturesAreNotProgress() throws Exception
    {
        // Setup test fixture: the features of the stream arrived, and this server asked to start TLS.
        handler.process(FEATURES_WITH_STARTTLS, reader);
        clearInvocations(progress);

        // Execute system under test: the remote sends its features again, instead of answering.
        handler.process(FEATURES_WITH_STARTTLS, reader);

        // Verify results.
        verify(progress, never().description("features that the stream already sent must not extend the set-up")).stepCompleted();
    }

    @Test
    public void testStartTlsAnswerIsProgress() throws Exception
    {
        // Setup test fixture: this server asked to start TLS.
        handler.process(FEATURES_WITH_STARTTLS, reader);
        clearInvocations(progress);

        // Execute system under test.
        handler.process("<proceed xmlns='urn:ietf:params:xml:ns:xmpp-tls'/>", reader);

        // Verify results.
        verify(progress, times(1).description("an answer to STARTTLS completes a negotiation step")).stepCompleted();
    }

    @Test
    public void testStartTlsAnswerThatWasNotAskedForIsNotProgress() throws Exception
    {
        // Execute system under test: an answer to STARTTLS, which this server did not ask for.
        handler.process("<proceed xmlns='urn:ietf:params:xml:ns:xmpp-tls'/>", reader);

        // Verify results.
        verify(progress, never().description("an answer to a request that this server did not send must not extend the set-up")).stepCompleted();
    }

    @Test
    public void testSaslAnswerIsProgress() throws Exception
    {
        // Setup test fixture: this server asked to authenticate with SASL EXTERNAL.
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        clearInvocations(progress);

        // Execute system under test.
        handler.process(SASL_SUCCESS, reader);

        // Verify results.
        verify(progress, times(1).description("an answer to a SASL request completes a negotiation step")).stepCompleted();
    }

    @Test
    public void testRepeatedSaslSuccessIsNotProgress() throws Exception
    {
        // Setup test fixture: SASL EXTERNAL succeeded, and the remote has not restarted the stream yet.
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        handler.process(SASL_SUCCESS, reader);
        clearInvocations(progress);

        // Execute system under test: the remote sends another success, which this server ignores.
        handler.process(SASL_SUCCESS, reader);

        // Verify results.
        verify(progress, never().description("a repeated SASL success, ignored as already processed, must not extend the set-up")).stepCompleted();
    }

    @Test
    public void testDialbackResultIsProgress() throws Exception
    {
        // Setup test fixture: no TLS or SASL offered, so this server sent a dialback key.
        handler.process(FEATURES_WITH_DIALBACK, reader);
        clearInvocations(progress);

        // Execute system under test.
        handler.process("<db:result xmlns:db='jabber:server:dialback' from='" + REMOTE_DOMAIN + "' to='" + Fixtures.XMPP_DOMAIN + "' type='invalid'/>", reader);

        // Verify results.
        verify(progress, times(1).description("a dialback result completes a negotiation step")).stepCompleted();
    }

    @Test
    public void testDialbackKeyIsNoLongerAwaitedOnceTheConnectionCloses() throws Exception
    {
        // Setup test fixture: an attempt with a real tracker, that sends a dialback key.
        final NegotiationProgress realProgress = new NegotiationProgress();
        final NettyConnection connection = connectionStub(realProgress);
        final RespondingServerStanzaHandler dialbackHandler = new RespondingServerStanzaHandler(mock(PacketRouter.class), connection, new DomainPair(Fixtures.XMPP_DOMAIN, REMOTE_DOMAIN));
        dialbackHandler.process(streamHeader("stream-1"), reader);
        dialbackHandler.process(FEATURES_WITH_DIALBACK, reader);
        assertEquals(1, NegotiationProgress.dialbackAnswersAwaited(), "the dialback key that was sent must be awaited");

        // Execute system under test.
        connection.close();

        // Verify results.
        assertEquals(0, NegotiationProgress.dialbackAnswersAwaited(), "once the connection closes, the key must no longer be held, even when no one waits for the attempt");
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
