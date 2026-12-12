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

import org.dom4j.Namespace;
import org.dom4j.io.XMPPPacketReader;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.Connection;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.nio.NettyConnection;
import org.jivesoftware.openfire.server.diagnostics.AttemptMilestones;
import org.jivesoftware.openfire.server.diagnostics.AttemptMilestones.Authentication;
import org.jivesoftware.openfire.server.diagnostics.AttemptRecorder;
import org.jivesoftware.openfire.session.ConnectionSettings;
import org.jivesoftware.openfire.session.DomainPair;
import org.jivesoftware.openfire.session.LocalSession;
import org.jivesoftware.openfire.session.Session;
import org.jivesoftware.openfire.spi.ConnectionConfiguration;
import org.jivesoftware.util.JiveGlobals;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmlpull.v1.XmlPullParserFactory;
import org.xmpp.packet.StreamError;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

/**
 * Verifies what {@link RespondingServerStanzaHandler} records about authentication for the S2S connection test, when
 * the remote server restarts the stream after SASL EXTERNAL succeeded, or fails to. Authentication succeeds only once
 * the remote server has restarted the stream (OF-3447), so certificate login must not be recorded before that.
 *
 * @author Matthew Vivian
 */
public class RespondingServerStanzaHandlerRecordingTest
{
    private static final String REMOTE_DOMAIN = "remote.example.org";

    private static final String FEATURES_WITH_SASL_EXTERNAL = "<stream:features><mechanisms xmlns='urn:ietf:params:xml:ns:xmpp-sasl'><mechanism>EXTERNAL</mechanism></mechanisms></stream:features>";

    private static final String SASL_SUCCESS = "<success xmlns='urn:ietf:params:xml:ns:xmpp-sasl'/>";

    private static final String FEATURES_WITH_STARTTLS = "<stream:features><starttls xmlns='urn:ietf:params:xml:ns:xmpp-tls'/></stream:features>";

    private static final String TLS_PROCEED = "<proceed xmlns='urn:ietf:params:xml:ns:xmpp-tls'/>";

    private NettyConnection connection;

    private AttemptRecorder recorder;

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

        recorder = new AttemptRecorder(Fixtures.XMPP_DOMAIN, REMOTE_DOMAIN);
        connection = connectionStub(recorder);
        reader = newPacketReader();
        handler = new RespondingServerStanzaHandler(mock(PacketRouter.class), connection, new DomainPair(Fixtures.XMPP_DOMAIN, REMOTE_DOMAIN));
    }

    @AfterEach
    public void tearDown()
    {
        JiveGlobals.deleteProperty(ConnectionSettings.Server.OUTGOING_ACCEPT_REUSED_STREAM_ID.getKey());
        XMPPServer.setInstance(null);
    }

    @Test
    public void testSaslSuccessIsNotYetRecordedAsCertificateLogin() throws Exception
    {
        // Setup test fixture.
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);

        // Execute system under test.
        handler.process(SASL_SUCCESS, reader);

        // Verify results.
        assertTrue(recorder.snapshot().getAuthentication().isEmpty(), "authentication must not be recorded as succeeded before the remote server has restarted the stream");
    }

    @Test
    public void testRestartedStreamAfterSaslSuccessIsRecordedAsCertificateLogin() throws Exception
    {
        // Setup test fixture.
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        handler.process(SASL_SUCCESS, reader);

        // Execute system under test.
        handler.process(streamHeader("stream-2"), reader);

        // Verify results.
        assertEquals(Authentication.saslExternal(), recorder.snapshot().getAuthentication().orElse(null), "certificate login must be recorded once the remote server has restarted the stream");
    }

    @Test
    public void testRestartedStreamReusingIdAfterSaslIsRecordedAsCertificateLoginByDefault() throws Exception
    {
        // Setup test fixture.
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        handler.process(SASL_SUCCESS, reader);

        // Execute system under test.
        handler.process(streamHeader("stream-1"), reader);

        // Verify results.
        assertEquals(Authentication.saslExternal(), recorder.snapshot().getAuthentication().orElse(null), "a reused stream ID is accepted by default, so certificate login must be recorded");
    }

    @Test
    public void testRefusedReusedStreamIdAfterSaslIsRecorded() throws Exception
    {
        // Setup test fixture.
        ConnectionSettings.Server.OUTGOING_ACCEPT_REUSED_STREAM_ID.setValue(false);
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        handler.process(SASL_SUCCESS, reader);

        // Execute system under test.
        handler.process(streamHeader("stream-1"), reader);

        // Verify results.
        assertEquals(Authentication.reusedStreamId(), recorder.snapshot().getAuthentication().orElse(null), "a restarted stream refused for reusing the stream ID must be recorded as such, not as certificate login");
    }

    @Test
    public void testRefusedReusedStreamIdAfterTlsIsRecorded() throws Exception
    {
        // Setup test fixture.
        ConnectionSettings.Server.OUTGOING_ACCEPT_REUSED_STREAM_ID.setValue(false);
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_STARTTLS, reader);
        handler.process(TLS_PROCEED, reader);

        // Execute system under test.
        handler.process(streamHeader("stream-1"), reader);

        // Verify results.
        assertEquals(Authentication.reusedStreamId(), recorder.snapshot().getAuthentication().orElse(null), "a stream restarted after TLS and refused for reusing the stream ID must be recorded as such");
    }

    @Test
    public void testFailureToStartTlsIsRecorded() throws Exception
    {
        // Setup test fixture: this server cannot start TLS on the connection, for example as it has no usable certificate.
        doThrow(new IllegalStateException("Simulated failure to start TLS")).when(connection).startTLS(anyBoolean(), anyBoolean());
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_STARTTLS, reader);

        // Execute system under test.
        handler.process(TLS_PROCEED, reader);

        // Verify results.
        assertEquals(AttemptMilestones.Tls.handshakeFailed("Simulated failure to start TLS"), recorder.snapshot().getTls().orElse(null), "a failure of this server to start TLS must be recorded against TLS, or the close that follows is all the test can report");
    }

    @Test
    public void testRestartedStreamWithoutIdIsRecorded() throws Exception
    {
        // Setup test fixture.
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        handler.process(SASL_SUCCESS, reader);

        // Execute system under test.
        handler.process(streamHeader(null), reader);

        // Verify results.
        assertEquals(Authentication.restartedStreamMissingId(), recorder.snapshot().getAuthentication().orElse(null), "a restarted stream refused for lacking a stream ID must be recorded as such");
        assertEquals(AttemptMilestones.Stream.opened(REMOTE_DOMAIN), recorder.snapshot().getStream().orElse(null), "the first stream opened, so the stream check must not fail");
    }

    @Test
    public void testConnectionClosedAfterSaslSuccessIsRecorded() throws Exception
    {
        // Setup test fixture.
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        handler.process(SASL_SUCCESS, reader);

        // Execute system under test.
        connection.close();

        // Verify results.
        assertEquals(Authentication.closedAfterExternalAccepted(), recorder.snapshot().getAuthentication().orElse(null), "a connection that closed after the remote accepted the certificate, before it restarted the stream, must be recorded as such");
    }

    @Test
    public void testStreamErrorAfterSaslSuccessIsRecordedOverTheClose() throws Exception
    {
        // Setup test fixture.
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        handler.process(SASL_SUCCESS, reader);

        // Execute system under test: the remote ends the stream with an error instead of restarting it, and the
        // connection closes.
        handler.process("<stream:error xmlns:stream='http://etherx.jabber.org/streams'><internal-server-error xmlns='urn:ietf:params:xml:ns:xmpp-streams'/></stream:error>", reader);
        connection.close();

        // Verify results.
        assertEquals(Authentication.streamError("internal-server-error"), recorder.snapshot().getAuthentication().orElse(null), "the error the remote sent after accepting the certificate must be recorded, and not be replaced by the close that follows");
    }

    @Test
    public void testSessionThatLostAuthenticationBeforeTheRestartIsRecorded() throws Exception
    {
        // Setup test fixture: the session is closed by another thread before the remote restarts the stream.
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        handler.process(SASL_SUCCESS, reader);
        handler.getSession().setStatus(Session.Status.CLOSED);

        // Execute system under test.
        handler.process(streamHeader("stream-2"), reader);

        // Verify results.
        assertEquals(Authentication.closedAfterExternalAccepted(), recorder.snapshot().getAuthentication().orElse(null), "authentication lost before the restart must not be recorded as certificate login");
    }

    @Test
    public void testRestartedStreamOnClosedConnectionBeforeCloseCallbacksIsRecorded() throws Exception
    {
        // Setup test fixture: the connection is closed by another thread, which marks it closed before its close
        // callbacks run, and the remote restarts the stream in between.
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        handler.process(SASL_SUCCESS, reader);
        doReturn(true).when(connection).isClosed();

        // Execute system under test.
        handler.process(streamHeader("stream-2"), reader);

        // Verify results.
        assertFalse(connection.getCloseFuture().toCompletableFuture().isDone(), "Test fixture: the close callbacks must not have run.");
        assertEquals(Authentication.closedAfterExternalAccepted(), recorder.snapshot().getAuthentication().orElse(null), "a stream restarted on a connection that closed after the remote accepted the certificate must be recorded as a close, as session initiation is abandoned before the close callbacks run");
    }

    @Test
    public void testConnectionClosedWhileStreamIsRestartedIsRecorded() throws Exception
    {
        // Setup test fixture: the connection is closed by another thread while the restarted stream is processed.
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        handler.process(SASL_SUCCESS, reader);
        final AtomicBoolean closed = new AtomicBoolean(false);
        doAnswer(invocation -> closed.get()).when(connection).isClosed();
        doAnswer(invocation -> { closed.set(true); return null; }).when(connection).reinit(any());

        // Execute system under test.
        handler.process(streamHeader("stream-2"), reader);

        // Verify results.
        assertTrue(closed.get(), "Test fixture: the connection must have been closed while the stream was restarted.");
        assertEquals(Authentication.closedAfterExternalAccepted(), recorder.snapshot().getAuthentication().orElse(null), "a connection that closed while the stream was restarted must be recorded as a close, not as certificate login");
    }

    @Test
    public void testFeaturesAfterReportedAuthenticationDoNotStartAuthenticationAgain() throws Exception
    {
        // Setup test fixture: authentication was reported when the remote restarted the stream, and the caller closed
        // the session before the stream features that follow the restarted stream header were processed.
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_SASL_EXTERNAL, reader);
        handler.process(SASL_SUCCESS, reader);
        handler.process(streamHeader("stream-2"), reader);
        final LocalSession reportedSession = handler.getSession();
        reportedSession.setStatus(Session.Status.CLOSED);
        clearInvocations(connection);

        // Execute system under test.
        handler.process("<stream:features/>", reader);

        // Verify results.
        assertEquals(Authentication.saslExternal(), recorder.snapshot().getAuthentication().orElse(null), "the features of the restarted stream must not replace the recorded certificate login");
        verify(connection, never().description("authentication must not start again once it was reported")).deliverRawText(any());
        verify(connection, never().description("the connection must not be closed for a lack of authentication methods once authentication was reported")).close(nullable(StreamError.class));
        assertSame(reportedSession, handler.getSession(), "the session that was reported must remain the session of the handler");
    }

    @Test
    public void testRestartedStreamAfterATls13HandshakeShowsTheRemoteAcceptedIt() throws Exception
    {
        // Setup test fixture: over TLS 1.3, the remote has not yet answered the handshake that this server completed.
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_STARTTLS, reader);
        handler.process(TLS_PROCEED, reader);
        recorder.negotiated(AttemptMilestones.Tls.negotiated("TLSv1.3", "TLS_AES_256_GCM_SHA384"), AttemptMilestones.Certificate.valid());

        // Execute system under test.
        handler.process(streamHeader("stream-2"), reader);
        recorder.connectionClosed();

        // Verify results.
        assertEquals(AttemptMilestones.Tls.negotiated("TLSv1.3", "TLS_AES_256_GCM_SHA384"), recorder.snapshot().getTls().orElse(null), "a remote that restarted the stream over TLS accepted the handshake");
        assertEquals(Authentication.closed(), recorder.snapshot().getAuthentication().orElse(null), "a close after the restarted stream must be held against authentication");
    }

    @Test
    public void testRestartedStreamIgnoredOnAClosedConnectionStillShowsTheRemoteAcceptedTheHandshake() throws Exception
    {
        // Setup test fixture: the close was recorded against the unanswered TLS 1.3 handshake before the restarted stream,
        // which the remote sent before closing, was handled; the connection is marked closed, so the header is ignored.
        handler.process(streamHeader("stream-1"), reader);
        handler.process(FEATURES_WITH_STARTTLS, reader);
        handler.process(TLS_PROCEED, reader);
        recorder.negotiated(AttemptMilestones.Tls.negotiated("TLSv1.3", "TLS_AES_256_GCM_SHA384"), AttemptMilestones.Certificate.valid());
        recorder.connectionClosed();
        doReturn(true).when(connection).isClosed();

        // Execute system under test.
        handler.process(streamHeader("stream-2"), reader);

        // Verify results.
        assertEquals(AttemptMilestones.Tls.negotiated("TLSv1.3", "TLS_AES_256_GCM_SHA384"), recorder.snapshot().getTls().orElse(null), "a restarted stream shows that the remote accepted the handshake, even when it is then ignored");
        assertEquals(Authentication.closed(), recorder.snapshot().getAuthentication().orElse(null), "the close then happened during authentication");
    }

    @Test
    public void testFirstStreamHeaderOverDirectTlsShowsTheRemoteAcceptedTheHandshake() throws Exception
    {
        // Setup test fixture: over direct TLS, the close was recorded against the unanswered TLS 1.3 handshake before the
        // first stream header, which follows the handshake, was handled.
        recorder.directTls(true);
        recorder.negotiated(AttemptMilestones.Tls.negotiated("TLSv1.3", "TLS_AES_256_GCM_SHA384"), AttemptMilestones.Certificate.valid());
        recorder.connectionClosed();

        // Execute system under test.
        handler.process(streamHeader("stream-1"), reader);

        // Verify results.
        assertEquals(AttemptMilestones.Tls.negotiated("TLSv1.3", "TLS_AES_256_GCM_SHA384"), recorder.snapshot().getTls().orElse(null), "a remote that opened a stream over TLS accepted the handshake");
        assertEquals(AttemptMilestones.Stream.opened(REMOTE_DOMAIN), recorder.snapshot().getStream().orElse(null), "the stream the remote opened must be recorded as opened");
        assertEquals(Authentication.closed(), recorder.snapshot().getAuthentication().orElse(null), "the close then happened during authentication");
    }

    @Test
    public void testFirstStreamHeaderWithoutIdOverDirectTlsShowsTheRemoteAcceptedTheHandshake() throws Exception
    {
        // Setup test fixture: over direct TLS, the close was recorded against the unanswered TLS 1.3 handshake before the
        // first stream header, which lacks a stream ID, was handled.
        recorder.directTls(true);
        recorder.negotiated(AttemptMilestones.Tls.negotiated("TLSv1.3", "TLS_AES_256_GCM_SHA384"), AttemptMilestones.Certificate.valid());
        recorder.connectionClosed();

        // Execute system under test.
        handler.process(streamHeader(null), reader);

        // Verify results.
        assertEquals(AttemptMilestones.Tls.negotiated("TLSv1.3", "TLS_AES_256_GCM_SHA384"), recorder.snapshot().getTls().orElse(null), "a remote that opened a stream over TLS accepted the handshake, even without a stream ID");
        assertEquals(AttemptMilestones.Stream.missingId(), recorder.snapshot().getStream().orElse(null), "the stream without an ID must be recorded as such");
        assertTrue(recorder.snapshot().getAuthentication().isEmpty(), "the failed stream explains the close, so nothing must be recorded against authentication");
    }

    private static String streamHeader(final String streamId)
    {
        return "<stream:stream xmlns:stream='http://etherx.jabber.org/streams' xmlns='jabber:server' xmlns:db='jabber:server:dialback'"
            + " from='" + REMOTE_DOMAIN + "' to='" + Fixtures.XMPP_DOMAIN + "'"
            + (streamId == null ? "" : " id='" + streamId + "'")
            + " version='1.0'>";
    }

    /**
     * Returns a connection of an outbound attempt, that keeps the namespaces that are set on it and completes its close
     * future when it is closed, as a real connection does.
     *
     * @param recorder the recorder of the attempt that the connection belongs to.
     * @return a connection.
     */
    private static NettyConnection connectionStub(final AttemptRecorder recorder)
    {
        final ConnectionConfiguration configuration = mock(ConnectionConfiguration.class, withSettings().lenient());
        doReturn(Connection.TLSPolicy.optional).when(configuration).getTlsPolicy();

        final NettyConnection result = mock(NettyConnection.class, withSettings().lenient());
        doReturn(configuration).when(result).getConfiguration();
        doReturn(Optional.of(recorder)).when(result).getAttemptRecorder();

        final AtomicReference<Set<Namespace>> namespaces = new AtomicReference<>(Set.of());
        doAnswer(invocation -> { namespaces.set(new HashSet<>(invocation.getArgument(0))); return null; }).when(result).setAdditionalNamespaces(any());
        doAnswer(invocation -> namespaces.get()).when(result).getAdditionalNamespaces();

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
