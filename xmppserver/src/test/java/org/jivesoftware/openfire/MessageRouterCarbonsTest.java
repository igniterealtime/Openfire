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
package org.jivesoftware.openfire;

import org.dom4j.Element;
import org.dom4j.QName;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.forward.Forwarded;
import org.jivesoftware.openfire.session.LocalClientSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/**
 * Unit tests that verify how {@link MessageRouter} applies Message Carbons (XEP-0280) to messages that are marked as
 * private.
 *
 * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3468">OF-3468</a>
 */
public class MessageRouterCarbonsTest
{
    private static final String CARBONS_NAMESPACE = "urn:xmpp:carbons:2";
    private static final JID SENDER_PHONE = new JID("jane", Fixtures.XMPP_DOMAIN, "phone");
    private static final JID SENDER_LAPTOP = new JID("jane", Fixtures.XMPP_DOMAIN, "laptop");
    private static final JID RECIPIENT = new JID("john", Fixtures.XMPP_DOMAIN, "desktop");

    private MessageRouter messageRouter;
    private RoutingTable routingTable;
    private OfflineMessageStrategy offlineMessageStrategy;
    private LocalClientSession senderLaptop;

    /**
     * Sets up an Openfire home directory and disables database persistence, so that configuration can be read.
     */
    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    /**
     * Creates a message router for a sender that has two carbons-enabled sessions. The routing table that it uses
     * removes the private element of a message that it routes, as delivery to a local recipient does. The recipient
     * has no other sessions, unless a test adds them.
     */
    @BeforeEach
    public void setUp() {
        Fixtures.clearExistingProperties();

        final LocalClientSession senderPhone = mockSession(SENDER_PHONE);
        senderLaptop = mockSession(SENDER_LAPTOP);

        final SessionManager sessionManager = mock(SessionManager.class, withSettings().lenient());
        doReturn(senderPhone).when(sessionManager).getSession(SENDER_PHONE);
        doReturn(senderLaptop).when(sessionManager).getSession(SENDER_LAPTOP);

        routingTable = mock(RoutingTable.class, withSettings().lenient());
        doReturn(List.of(SENDER_PHONE, SENDER_LAPTOP)).when(routingTable).getRoutes(eq(SENDER_PHONE.asBareJID()), isNull());
        doAnswer(invocation -> {
            final Element packetEl = invocation.getArgument(1, Packet.class).getElement();
            packetEl.elements(QName.get("private", CARBONS_NAMESPACE)).forEach(packetEl::remove);
            return null;
        }).when(routingTable).routePacket(eq(RECIPIENT), any(Packet.class));

        offlineMessageStrategy = mock(OfflineMessageStrategy.class);

        final XMPPServer xmppServer = Fixtures.mockXMPPServer();
        doReturn(offlineMessageStrategy).when(xmppServer).getOfflineMessageStrategy();
        doReturn(sessionManager).when(xmppServer).getSessionManager();
        doReturn(routingTable).when(xmppServer).getRoutingTable();
        XMPPServer.setInstance(xmppServer);

        messageRouter = new MessageRouter();
        messageRouter.initialize(xmppServer);
    }

    /**
     * Restores the server instance and removes any configuration that a test changed.
     */
    @AfterEach
    public void tearDown() {
        XMPPServer.setInstance(null);
        Fixtures.clearExistingProperties();
    }

    /**
     * Verifies that a private message is not carbon-copied to the other carbons-enabled session of the sender, also
     * when its private element was removed while it was delivered to the recipient.
     */
    @Test
    public void testPrivateMessageIsNotCarbonCopiedToSender() {
        // Setup test fixture.
        final Message message = createMessage(true);

        // Execute system under test.
        messageRouter.route(message);

        // Verify result.
        verify(routingTable, description("The message should be routed to the recipient.")).routePacket(eq(RECIPIENT), any(Packet.class));
        verify(senderLaptop, never().description("A private message should not be carbon-copied to the other sessions of the sender.")).process(any(Packet.class));
    }

    /**
     * Verifies that a message that is not private is carbon-copied to the other carbons-enabled session of the sender.
     */
    @Test
    public void testMessageIsCarbonCopiedToSender() {
        // Setup test fixture.
        final Message message = createMessage(false);

        // Execute system under test.
        messageRouter.route(message);

        // Verify result.
        final ArgumentCaptor<Packet> captor = ArgumentCaptor.forClass(Packet.class);
        verify(senderLaptop, description("A message should be carbon-copied to the other carbons-enabled sessions of the sender.")).process(captor.capture());
        assertNotNull(captor.getValue().getElement().element(QName.get("sent", CARBONS_NAMESPACE)), "The copy that the other session of the sender receives should be a 'sent' carbon.");
    }

    /**
     * Verifies that a private message that could not be delivered to a full JID, and that is retried to the bare JID,
     * keeps its private element for that retry.
     */
    @Test
    public void testPrivateElementKeptWhenRetriedToBareJID() {
        // Setup test fixture.
        final Message message = createMessage(true);
        final JID otherResource = new JID(RECIPIENT.getNode(), RECIPIENT.getDomain(), "laptop");
        final LocalClientSession otherSession = mockSession(otherResource);
        doReturn(new Presence()).when(otherSession).getPresence();
        doReturn(List.of(otherResource)).when(routingTable).getRoutes(eq(RECIPIENT.asBareJID()), any(JID.class));
        doReturn(otherSession).when(routingTable).getClientRoute(otherResource);
        final List<String> retried = new ArrayList<>(); // Records the message as it is when it is retried.
        doAnswer(invocation -> {
            retried.add(invocation.getArgument(1, Packet.class).toXML());
            return null;
        }).when(routingTable).routePacket(eq(RECIPIENT.asBareJID()), any(Packet.class));

        // Execute system under test.
        messageRouter.routingFailed(RECIPIENT, message);

        // Verify result.
        verify(offlineMessageStrategy, never().description("A message that is retried should not be stored offline.")).storeOffline(any(Message.class));
        assertEquals(1, retried.size(), "A chat message that could not be delivered to a full JID should be retried to the bare JID exactly once.");
        assertTrue(retried.get(0).contains(CARBONS_NAMESPACE), "The private element should be kept when delivery is retried, so that the retry honours it.");
    }

    /**
     * Creates a chat message from the sender to the recipient, that is optionally marked as private.
     */
    private static Message createMessage(final boolean isPrivate) {
        final Message message = new Message();
        message.setType(Message.Type.chat);
        message.setFrom(SENDER_PHONE);
        message.setTo(RECIPIENT);
        message.setBody("Hello");
        if (isPrivate) {
            message.getElement().addElement("private", CARBONS_NAMESPACE);
        }
        assertEquals(!isPrivate, Forwarded.isEligibleForCarbonsDelivery(message), "The message should be eligible for carbons delivery only when it is not private (test fixture setup).");
        return message;
    }

    /**
     * Creates a mock of an authenticated, carbons-enabled session of a local user, that accepts all stanzas.
     */
    private static LocalClientSession mockSession(final JID address) {
        final LocalClientSession session = mock(LocalClientSession.class, withSettings().lenient());
        doReturn(address).when(session).getAddress();
        doReturn(true).when(session).isAuthenticated();
        doReturn(true).when(session).isInitialized();
        doReturn(true).when(session).isMessageCarbonsEnabled();
        doReturn(true).when(session).canDeliver(any(Packet.class));
        return session;
    }
}
