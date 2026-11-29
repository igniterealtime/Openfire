/*
 * Copyright (C) 2025-2026 Ignite Realtime Foundation. All rights reserved.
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

import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.dom4j.Namespace;
import org.dom4j.QName;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.disco.IQDiscoInfoHandler;
import org.jivesoftware.openfire.session.LocalClientSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
public class Bind2RequestTest {

    IQDiscoInfoHandler mockIQDiscoInfoHandler;

    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @BeforeEach
    public void setUp() {
        //noinspection deprecation
        final XMPPServer xmppServer = Fixtures.mockXMPPServer();
        mockIQDiscoInfoHandler = mock(IQDiscoInfoHandler.class, withSettings().lenient());
        doReturn(mockIQDiscoInfoHandler).when(xmppServer).getIQDiscoInfoHandler();
        when(mockIQDiscoInfoHandler.hasServerFeature("urn:xmpp:mam:2")).thenReturn(false);
        XMPPServer.setInstance(xmppServer);
    }

    private static final String NAMESPACE_A = "urn:example:unittest:bind2:a";
    private static final String NAMESPACE_B = "urn:example:unittest:bind2:b";

    private final List<Bind2InlineHandler> registeredHandlers = new ArrayList<>();

    @AfterEach
    public void tearDown() {
        // The registry of inline element handlers is static: remove what a test added.
        registeredHandlers.forEach(Bind2Request::unregisterElementHandler);
        registeredHandlers.clear();
        Fixtures.clearExistingProperties();
    }

    QName bindQName = new QName("bind", new Namespace("", "urn:xmpp:bind:0"));

    @Test
    public void testFromNullElement() {
        assertNull(Bind2Request.from(null));
    }

    @Test
    public void testFromElementWithoutBindElement() {
        Element authenticate = DocumentHelper.createElement("authenticate");
        assertNull(Bind2Request.from(authenticate));
    }

    @Test
    public void testFromElementWithWrongNamespace() {
        Element authenticate = DocumentHelper.createElement("authenticate");
        Element bind = authenticate.addElement("bind");
        bind.addNamespace("", "wrong:namespace");

        assertNull(Bind2Request.from(authenticate));
    }

    @Test
    public void testFromElementWithTagOnly() {
        Element authenticate = DocumentHelper.createElement("authenticate");
        Element bind = authenticate.addElement(bindQName);
        Element tag = bind.addElement("tag");
        tag.setText("MyXMPPClient");

        Bind2Request result = Bind2Request.from(authenticate);

        assertNotNull(result);
        assertEquals("MyXMPPClient", result.getClientTag());
        assertTrue(result.getFeatureRequests().isEmpty());
    }

    @Test
    public void testFromElementWithFeatureRequestsOnly() {
        Element authenticate = DocumentHelper.createElement("authenticate");
        Element bind = authenticate.addElement(bindQName);

        bind.addElement(new QName("feature1", new Namespace("", "urn:xmpp:feature1:0")));
        bind.addElement(new QName("feature2", new Namespace("", "urn:xmpp:feature2:0")));

        Bind2Request result = Bind2Request.from(authenticate);

        assertNotNull(result);
        assertNull(result.getClientTag());
        assertEquals(2, result.getFeatureRequests().size());
        assertEquals("feature1", result.getFeatureRequests().get(0).getName());
        assertEquals("feature2", result.getFeatureRequests().get(1).getName());
    }

    @Test
    public void testFromElementWithTagAndFeatures() {
        Element authenticate = DocumentHelper.createElement("authenticate");
        Element bind = authenticate.addElement(bindQName);

        Element tag = bind.addElement("tag");
        tag.setText("MyXMPPClient");

        bind.addElement(new QName("feature", new Namespace("", "urn:xmpp:feature:0")));

        Bind2Request result = Bind2Request.from(authenticate);

        assertNotNull(result);
        assertEquals("MyXMPPClient", result.getClientTag());
        assertEquals(1, result.getFeatureRequests().size());
    }

    @Test
    public void testGenerateResourceStringWithNoTagNoId() {
        Bind2Request request = new Bind2Request(null, List.of());
        UserAgentInfo userAgentInfo = new UserAgentInfo(null, null, null);

        String result = request.generateResourceString(userAgentInfo);

        assertTrue(result.matches("^[0-9a-f]{16}$")); // Should be a 16-character hex string
    }

    @Test
    public void testGenerateResourceStringWithTagNoId() {
        Bind2Request request = new Bind2Request("MyClient", List.of());
        UserAgentInfo userAgentInfo = new UserAgentInfo(null, null, null);

        String result = request.generateResourceString(userAgentInfo);

        assertTrue(result.startsWith("MyClient/"));
        assertTrue(result.substring(9).matches("^[0-9a-f]{16}$")); // HMAC part should be 16 hex chars
    }

    @Test
    public void testGenerateResourceStringWithTagAndId() {
        Bind2Request request = new Bind2Request("MyClient", List.of());
        UserAgentInfo userAgentInfo = new UserAgentInfo("550e8400-e29b-41d4-a716-446655440000", null, null);

        String result = request.generateResourceString(userAgentInfo);

        assertTrue(result.startsWith("MyClient/"));
        // Same UUID should generate same HMAC
        assertEquals(result, request.generateResourceString(userAgentInfo));
    }

    @Test
    public void testGenerateResourceStringDifferentTagsSameIdProduceDifferentResults() {
        UserAgentInfo userAgentInfo = new UserAgentInfo(UUID.randomUUID().toString(), null, null);

        Bind2Request request1 = new Bind2Request("Client1", List.of());
        Bind2Request request2 = new Bind2Request("Client2", List.of());

        String result1 = request1.generateResourceString(userAgentInfo);
        String result2 = request2.generateResourceString(userAgentInfo);

        assertNotEquals(result1, result2);
    }

    @Test
    public void testFeatureRequestsImmutability() {
        List<Element> features = new ArrayList<>();
        Element feature = DocumentHelper.createElement("feature");
        features.add(feature);

        Bind2Request request = new Bind2Request("MyClient", features);

        assertThrows(UnsupportedOperationException.class, () -> {
            request.getFeatureRequests().add(DocumentHelper.createElement("newfeature"));
        });
    }

    @Test
    public void testUnilaterallyAddedMamFeatureWithServerSupport()
    {
        // Setup test fixture.
        when(mockIQDiscoInfoHandler.hasServerFeature("urn:xmpp:mam:2")).thenReturn(true);

        final Element authenticate = DocumentHelper.createElement("authenticate");
        authenticate.addElement(bindQName);

        // Execute system under test.
        Bind2Request result = Bind2Request.from(authenticate);

        // Verify result.
        assertNotNull(result);
        assertTrue(result.getFeatureRequests().stream().anyMatch(e -> e.getNamespaceURI().equals("urn:xmpp:mam:2")));
    }

    @Test
    public void testUnilaterallyAddedMamFeatureWithoutServerSupport()
    {
        // Setup test fixture.
        when(mockIQDiscoInfoHandler.hasServerFeature("urn:xmpp:mam:2")).thenReturn(false);

        Element authenticate = DocumentHelper.createElement("authenticate");
        authenticate.addElement(bindQName);

        // Execute system under test.
        Bind2Request result = Bind2Request.from(authenticate);

        // Verify result.
        assertNotNull(result);
        assertFalse(result.getFeatureRequests().stream().anyMatch(e -> e.getNamespaceURI().equals("urn:xmpp:mam:2")));
    }

    /**
     * Verifies that when a request repeats an inline feature request in the same namespace, the handler for that
     * namespace is invoked only once.
     */
    @Test
    public void testRepeatedFeatureRequestIsProcessedOnce() {
        // Setup test fixture.
        final CountingHandler handler = register(new CountingHandler(NAMESPACE_A));
        final Bind2Request request = new Bind2Request(null, List.of(createElement("enable", NAMESPACE_A), createElement("enable", NAMESPACE_A), createElement("enable", NAMESPACE_A)));
        final Element success = DocumentHelper.createElement("success");

        // Execute system under test.
        final Element bound = request.processFeatureRequests(mock(LocalClientSession.class), success);

        // Verify result.
        assertEquals(1, handler.invocations, "The handler for a namespace should be invoked only once, also when the request repeats a feature request in that namespace.");
        assertEquals(1, bound.elements().size(), "The response should hold the outcome of only one feature request per namespace.");
        assertEquals(Set.of(NAMESPACE_A), request.getNegotiatedFeatureNamespaces(), "The namespace of the processed feature request should be recorded as negotiated.");
    }

    /**
     * Verifies that inline feature requests in different namespaces are each processed by their own handler.
     */
    @Test
    public void testFeatureRequestsInDifferentNamespacesAreEachProcessed() {
        // Setup test fixture.
        final CountingHandler handlerA = register(new CountingHandler(NAMESPACE_A));
        final CountingHandler handlerB = register(new CountingHandler(NAMESPACE_B));
        final Bind2Request request = new Bind2Request(null, List.of(createElement("enable", NAMESPACE_A), createElement("enable", NAMESPACE_B)));
        final Element success = DocumentHelper.createElement("success");

        // Execute system under test.
        request.processFeatureRequests(mock(LocalClientSession.class), success);

        // Verify result.
        assertEquals(1, handlerA.invocations, "The handler for the first namespace should have been invoked once.");
        assertEquals(1, handlerB.invocations, "The handler for the second namespace should have been invoked once.");
        assertEquals(Set.of(NAMESPACE_A, NAMESPACE_B), request.getNegotiatedFeatureNamespaces(), "The namespaces of both processed feature requests should be recorded as negotiated.");
    }

    /**
     * Registers an inline element handler, and remembers it so that it is unregistered after the test.
     */
    private <H extends Bind2InlineHandler> H register(final H handler) {
        Bind2Request.registerElementHandler(handler);
        registeredHandlers.add(handler);
        return handler;
    }

    /**
     * Creates an element with the provided name in the provided namespace.
     */
    private static Element createElement(final String name, final String namespace) {
        return DocumentHelper.createElement(QName.get(name, Namespace.get(namespace)));
    }

    /**
     * An inline element handler that counts how often it is invoked, and adds an element to the response each time.
     */
    private static class CountingHandler implements Bind2InlineHandler
    {
        private final String namespace;
        private int invocations = 0;

        /**
         * Creates a handler for the provided namespace.
         */
        CountingHandler(final String namespace) {
            this.namespace = namespace;
        }

        @Override
        public String getNamespace() {
            return namespace;
        }

        @Override
        public boolean handleElement(final LocalClientSession session, final Element bound, final Element element) {
            invocations++;
            bound.addElement(QName.get("enabled", Namespace.get(namespace)));
            return true;
        }
    }
}
