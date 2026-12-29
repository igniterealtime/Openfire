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
package org.jivesoftware.openfire.pep;

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.user.UserManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.PacketError;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link IQPEPHandler}.
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
public class IQPEPHandlerTest
{
    private MockedStatic<XMPPServer> xmppServerStatic;
    private MockedStatic<UserManager> userManagerStatic;
    private XMPPServer xmppServer;
    private UserManager userManager;

    /**
     * Prepares an Openfire home and disables database persistence, so that system properties can be read.
     */
    @BeforeAll
    public static void configureOpenfire() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    /**
     * Installs a mocked server, and a user manager that recognises no user as a local, registered user unless a test
     * says otherwise.
     */
    @BeforeEach
    public void setUp()
    {
        xmppServer = Fixtures.mockXMPPServer();
        xmppServerStatic = mockStatic(XMPPServer.class);
        xmppServerStatic.when(XMPPServer::getInstance).thenReturn(xmppServer);

        userManager = mock(UserManager.class);
        when(userManager.isRegisteredUser(any(JID.class), eq(false))).thenReturn(false);
        userManagerStatic = mockStatic(UserManager.class);
        userManagerStatic.when(UserManager::getInstance).thenReturn(userManager);
    }

    /**
     * Removes the static mocks installed by {@link #setUp()}.
     */
    @AfterEach
    public void tearDown()
    {
        userManagerStatic.close();
        xmppServerStatic.close();
    }

    /**
     * Verifies that a pubsub 'get' request addressed to the server, from a user that is not a local, registered user,
     * is answered with a 'not-allowed' error, sent from the address that the request was sent to, instead of an attempt
     * to create a PEP service for that user.
     */
    @Test
    public void getToServiceFromRemoteUserIsNotAllowed()
    {
        // Setup test fixture.
        final IQPEPHandler handler = new IQPEPHandler();
        final IQ request = new IQ(IQ.Type.get, "remote-get-1");
        request.setFrom(new JID("user", "remote.example.org", "resource"));
        request.setTo(new JID(Fixtures.XMPP_DOMAIN));
        request.setChildElement("pubsub", "http://jabber.org/protocol/pubsub").addElement("items").addAttribute("node", "urn:xmpp:avatar:metadata");

        // Execute system under test.
        final IQ result = handler.handleIQ(request);

        // Verify result.
        assertNotNull(result, "A request from a user that is not a local, registered user should be answered directly.");
        assertEquals(IQ.Type.error, result.getType(), "A request from a user that is not a local, registered user should be answered with an error.");
        assertEquals(PacketError.Condition.not_allowed, result.getError().getCondition(), "A request from a user that is not a local, registered user should be refused with a 'not-allowed' error.");
        assertEquals(request.getTo(), result.getFrom(), "The error should be sent from the address that the request was sent to.");
        assertEquals(request.getFrom(), result.getTo(), "The error should be sent to the sender of the request.");
        assertEquals(request.getID(), result.getID(), "The error should carry the ID of the request.");
    }

    /**
     * Verifies that a pubsub 'set' request addressed to the server, from a user that is not a local, registered user,
     * is answered with a 'not-allowed' error that is sent from the address that the request was sent to.
     */
    @Test
    public void setToServiceFromRemoteUserIsNotAllowed()
    {
        // Setup test fixture.
        final IQPEPHandler handler = new IQPEPHandler();
        final IQ request = new IQ(IQ.Type.set, "remote-set-1");
        request.setFrom(new JID("user", "remote.example.org", "resource"));
        request.setTo(new JID(Fixtures.XMPP_DOMAIN));
        request.setChildElement("pubsub", "http://jabber.org/protocol/pubsub").addElement("publish").addAttribute("node", "urn:xmpp:avatar:metadata");

        // Execute system under test.
        final IQ result = handler.handleIQ(request);

        // Verify result.
        assertNotNull(result, "A request from a user that is not a local, registered user should be answered directly.");
        assertEquals(IQ.Type.error, result.getType(), "A request from a user that is not a local, registered user should be answered with an error.");
        assertEquals(PacketError.Condition.not_allowed, result.getError().getCondition(), "A request from a user that is not a local, registered user should be refused with a 'not-allowed' error.");
        assertEquals(request.getTo(), result.getFrom(), "The error should be sent from the address that the request was sent to.");
        assertEquals(request.getFrom(), result.getTo(), "The error should be sent to the sender of the request.");
        assertEquals(request.getID(), result.getID(), "The error should carry the ID of the request.");
    }

    /**
     * Verifies that a pubsub 'get' request addressed to the server, from a local, registered user, is passed on to
     * that user's PEP service.
     */
    @Test
    public void getToServiceFromRegisteredUserIsProcessed()
    {
        // Setup test fixture.
        final JID sender = new JID("john", Fixtures.XMPP_DOMAIN, "resource");
        when(userManager.isRegisteredUser(sender, false)).thenReturn(true);
        final IQ request = new IQ(IQ.Type.get, "local-get-1");
        request.setFrom(sender);
        request.setTo(new JID(Fixtures.XMPP_DOMAIN));
        request.setChildElement("pubsub", "http://jabber.org/protocol/pubsub").addElement("items").addAttribute("node", "urn:xmpp:avatar:metadata");

        try (final MockedConstruction<PEPServiceManager> managers = mockConstruction(PEPServiceManager.class)) {
            final IQPEPHandler handler = new IQPEPHandler();
            handler.initialize(xmppServer);
            final PEPServiceManager manager = managers.constructed().get(0);
            final PEPService service = mock(PEPService.class);
            when(manager.getPEPService(sender.asBareJID())).thenReturn(service);

            // Execute system under test.
            final IQ result = handler.handleIQ(request);

            // Verify result.
            assertNull(result, "A request from a local, registered user should be answered by the PEP service, not by the handler directly.");
            final ArgumentCaptor<IQ> processed = ArgumentCaptor.forClass(IQ.class);
            verify(manager, times(1).description("A request from a local, registered user should be processed by that user's PEP service.")).process(eq(service), processed.capture());
            assertEquals(sender.asBareJID(), processed.getValue().getTo(), "The request passed to the PEP service should be addressed to the bare JID of the user that owns it.");
        }
    }
}
