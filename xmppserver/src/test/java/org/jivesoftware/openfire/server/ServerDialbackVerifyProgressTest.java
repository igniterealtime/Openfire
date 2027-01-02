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
package org.jivesoftware.openfire.server;

import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.dom4j.QName;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.Connection;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.nio.NegotiationProgress;
import org.jivesoftware.openfire.session.DomainPair;
import org.jivesoftware.util.JiveGlobals;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * Verifies that a request to verify a Server Dialback key, which this server answers as Authoritative Server, is
 * progress of the outgoing negotiation that sent that key and waits for its answer (OF-3515), and of no other.
 *
 * @author Matthew Vivian
 */
public class ServerDialbackVerifyProgressTest
{
    private static final String REMOTE_DOMAIN = "remote.example.org";

    private static final String STREAM_ID = "stream-of-the-negotiation";

    private NegotiationProgress progress;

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
    public void setUp()
    {
        Fixtures.clearExistingProperties();
        JiveGlobals.setProperty("xmpp.domain", Fixtures.XMPP_DOMAIN);
        XMPPServer.setInstance(Fixtures.mockXMPPServer());

        // An outgoing negotiation sent a Server Dialback key on the stream with STREAM_ID, and waits for its answer.
        progress = spy(new NegotiationProgress());
        progress.awaitDialbackAnswer(Fixtures.XMPP_DOMAIN, REMOTE_DOMAIN, STREAM_ID);
    }

    @AfterEach
    public void tearDown()
    {
        progress.stopAwaitingDialbackAnswer();
        XMPPServer.setInstance(null);
    }

    @Test
    public void testVerifyRequestForTheKeyOfAWaitingNegotiationIsProgress()
    {
        // Setup test fixture: the remote server asks to verify the key that it received on the stream.
        final Element request = verifyRequest(STREAM_ID, keyFor(STREAM_ID));

        // Execute system under test.
        final boolean verified = ServerDialback.verifyReceivedKey(request, mock(Connection.class));

        // Verify results.
        assertTrue(verified, "the key that this server sent must verify");
        verify(progress, times(1).description("a request to verify the key of a waiting negotiation must extend that negotiation")).stepCompleted();
    }

    @Test
    public void testRepeatedVerifyRequestIsProgressOnlyOnce()
    {
        // Setup test fixture: the remote server asks to verify the key that it received on the stream.
        final Element request = verifyRequest(STREAM_ID, keyFor(STREAM_ID));
        ServerDialback.verifyReceivedKey(request, mock(Connection.class));

        // Execute system under test: it asks again, instead of answering on the stream of the negotiation.
        final boolean verified = ServerDialback.verifyReceivedKey(request, mock(Connection.class));

        // Verify results.
        assertTrue(verified, "the key still verifies when asked again");
        verify(progress, times(1).description("only the first request to verify an awaited key is progress, so that repeating it cannot extend the negotiation")).stepCompleted();
    }

    @Test
    public void testKeySentAgainOnTheSameStreamIsNotProgressAgain()
    {
        // Setup test fixture: the first request to verify the key was counted, after which the negotiation sends the same
        // key again (as it does when the remote reports an unexpected SASL failure).
        final Element request = verifyRequest(STREAM_ID, keyFor(STREAM_ID));
        ServerDialback.verifyReceivedKey(request, mock(Connection.class));
        progress.awaitDialbackAnswer(Fixtures.XMPP_DOMAIN, REMOTE_DOMAIN, STREAM_ID);

        // Execute system under test.
        ServerDialback.verifyReceivedKey(request, mock(Connection.class));

        // Verify results.
        verify(progress, times(1).description("a key that was already counted must not count again when it is sent again, so that the remote cannot repeat the exchange to extend the negotiation")).stepCompleted();
    }

    @Test
    public void testKeySentOnAnotherStreamIsProgress()
    {
        // Setup test fixture: the first key was counted, after which the negotiation sends a key on another stream.
        ServerDialback.verifyReceivedKey(verifyRequest(STREAM_ID, keyFor(STREAM_ID)), mock(Connection.class));
        progress.awaitDialbackAnswer(Fixtures.XMPP_DOMAIN, REMOTE_DOMAIN, "another-stream-of-the-negotiation");

        // Execute system under test.
        ServerDialback.verifyReceivedKey(verifyRequest("another-stream-of-the-negotiation", keyFor("another-stream-of-the-negotiation")), mock(Connection.class));

        // Verify results.
        verify(progress, times(2).description("a key sent on another stream is a new step, so a request to verify it must count")).stepCompleted();
    }

    @Test
    public void testVerifyRequestForAnotherStreamIsNotProgress()
    {
        // Setup test fixture: a valid request to verify a key that was sent on another stream.
        final Element request = verifyRequest("another-stream", keyFor("another-stream"));

        // Execute system under test.
        final boolean verified = ServerDialback.verifyReceivedKey(request, mock(Connection.class));

        // Verify results.
        assertTrue(verified, "the key for the other stream is valid, so that only its stream ID differs");
        verify(progress, never().description("a request to verify a key of another stream must not extend the negotiation")).stepCompleted();
    }

    @Test
    public void testVerifyRequestWithAWrongKeyIsNotProgress()
    {
        // Setup test fixture: a request to verify a key for the stream of the negotiation, that is not the key sent.
        final Element request = verifyRequest(STREAM_ID, "not-the-key");

        // Execute system under test.
        ServerDialback.verifyReceivedKey(request, mock(Connection.class));

        // Verify results.
        verify(progress, never().description("a key that does not verify must not extend the negotiation, as anyone can ask")).stepCompleted();
    }

    @Test
    public void testVerifyRequestAfterTheWaitEndedIsNotProgress()
    {
        // Setup test fixture: the negotiation no longer waits.
        progress.stopAwaitingDialbackAnswer();
        final Element request = verifyRequest(STREAM_ID, keyFor(STREAM_ID));

        // Execute system under test.
        ServerDialback.verifyReceivedKey(request, mock(Connection.class));

        // Verify results.
        verify(progress, never().description("a request that arrives once the negotiation no longer waits must not be counted for it")).stepCompleted();
    }

    /**
     * Returns the Server Dialback key that this server sends on the stream with the given ID.
     */
    private static String keyFor(final String streamId)
    {
        final Connection connection = mock(Connection.class);
        new ServerDialback(connection, new DomainPair(Fixtures.XMPP_DOMAIN, REMOTE_DOMAIN)).createAndSendDialbackKey(streamId);
        final ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(connection).deliverRawText(sent.capture());
        try {
            return DocumentHelper.parseText(sent.getValue().replaceFirst("<db:result", "<db:result xmlns:db='jabber:server:dialback'")).getRootElement().getTextTrim();
        } catch (Exception e) {
            throw new IllegalStateException("Unable to read the key that was sent: " + sent.getValue(), e);
        }
    }

    /**
     * Returns a request from the remote server to verify the given key, sent on the stream with the given ID.
     */
    private static Element verifyRequest(final String streamId, final String key)
    {
        final Element request = DocumentHelper.createElement(QName.get("verify", "db", "jabber:server:dialback"));
        request.addAttribute("from", REMOTE_DOMAIN);
        request.addAttribute("to", Fixtures.XMPP_DOMAIN);
        request.addAttribute("id", streamId);
        request.setText(key);
        return request;
    }
}
