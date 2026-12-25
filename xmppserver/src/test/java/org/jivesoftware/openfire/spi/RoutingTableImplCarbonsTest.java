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
package org.jivesoftware.openfire.spi;

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.MessageRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.cluster.ClusterManager;
import org.jivesoftware.openfire.cluster.NodeID;
import org.jivesoftware.openfire.forward.Forwarded;
import org.jivesoftware.openfire.session.LocalClientSession;
import org.jivesoftware.util.cache.CacheFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests that verify how {@link RoutingTableImpl} applies Message Carbons (XEP-0280) to messages that are sent to
 * users of the local domain, in particular when the message is marked as private.
 *
 * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3468">OF-3468</a>
 */
public class RoutingTableImplCarbonsTest
{
    private static final String CARBONS_NAMESPACE = "urn:xmpp:carbons:2";
    private static final JID SENDER = new JID("jane", Fixtures.XMPP_DOMAIN, "phone");
    private static final JID RECIPIENT_DESKTOP = new JID("john", Fixtures.XMPP_DOMAIN, "desktop");
    private static final JID RECIPIENT_LAPTOP = new JID("john", Fixtures.XMPP_DOMAIN, "laptop");

    private RoutingTableImpl routingTable;
    private MessageRouter messageRouter;
    private LocalClientSession desktop;
    private LocalClientSession laptop;

    /**
     * Sets up an Openfire home directory and disables database persistence, so that configuration can be read.
     */
    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    /**
     * Creates a routing table in which the recipient has two carbons-enabled sessions, of which the desktop session
     * has the highest priority.
     */
    @BeforeEach
    public void setUp() throws Exception {
        Fixtures.clearExistingProperties();
        CacheFactory.initialize();
        Arrays.stream(CacheFactory.getAllCaches()).forEach(Map::clear);

        final XMPPServer xmppServer = Fixtures.mockXMPPServer();
        doReturn(NodeID.getInstance(UUID.randomUUID().toString().getBytes())).when(xmppServer).getNodeID();
        messageRouter = mock(MessageRouter.class);
        doReturn(messageRouter).when(xmppServer).getMessageRouter();
        XMPPServer.setInstance(xmppServer);

        routingTable = new RoutingTableImpl();
        routingTable.initialize(xmppServer);

        desktop = mockSession(RECIPIENT_DESKTOP, 1);
        laptop = mockSession(RECIPIENT_LAPTOP, 0);
        routingTable.addClientRoute(RECIPIENT_DESKTOP, desktop);
        routingTable.addClientRoute(RECIPIENT_LAPTOP, laptop);
    }

    /**
     * Removes the routing table from the cluster listeners, and removes any configuration that a test changed.
     */
    @AfterEach
    public void tearDown() {
        ClusterManager.removeListener(routingTable);
        Fixtures.clearExistingProperties();
    }

    /**
     * Verifies that a private message that is sent to the full JID of a local user is not carbon-copied to the other
     * carbons-enabled session of that user.
     */
    @Test
    public void testPrivateMessageToFullJIDIsNotCarbonCopied() {
        // Setup test fixture.
        final Message message = createMessage(RECIPIENT_DESKTOP, true);

        // Execute system under test.
        routingTable.routePacket(RECIPIENT_DESKTOP, message);

        // Verify result.
        verify(desktop, description("The addressed session should receive the message.")).process(any(Packet.class));
        verify(laptop, never().description("A private message should not be carbon-copied to another session of the recipient.")).process(any(Packet.class));
    }

    /**
     * Verifies that a message that is not private, sent to the full JID of a local user, is carbon-copied to the other
     * carbons-enabled session of that user.
     */
    @Test
    public void testMessageToFullJIDIsCarbonCopied() {
        // Setup test fixture.
        final Message message = createMessage(RECIPIENT_DESKTOP, false);

        // Execute system under test.
        routingTable.routePacket(RECIPIENT_DESKTOP, message);

        // Verify result.
        verify(desktop, description("The addressed session should receive the message.")).process(any(Packet.class));
        verify(laptop, description("A message that is not private should be carbon-copied to another session of the recipient.")).process(any(Packet.class));
    }

    /**
     * Verifies that the private element is removed from a message that is delivered to the full JID of a local user.
     */
    @Test
    public void testPrivateElementRemovedOnDeliveryToFullJID() {
        // Setup test fixture.
        final Message message = createMessage(RECIPIENT_DESKTOP, true);
        final List<String> delivered = recordProcessedXml(desktop);

        // Execute system under test.
        routingTable.routePacket(RECIPIENT_DESKTOP, message);

        // Verify result.
        assertEquals(1, delivered.size(), "The addressed session should receive the message exactly once.");
        assertFalse(delivered.get(0).contains(CARBONS_NAMESPACE), "The private element should be removed before the message is delivered.");
    }

    /**
     * Verifies that a private message that could not be delivered to the full JID of a local user is handed to the
     * failure handling (which may retry delivery to the bare JID) with its private element intact.
     */
    @Test
    public void testPrivateElementKeptWhenDeliveryToFullJIDFails() {
        // Setup test fixture.
        final Message message = createMessage(RECIPIENT_DESKTOP, true);
        doThrow(new IllegalStateException("Session closed (test fixture)")).when(desktop).process(any(Packet.class));
        final List<String> failed = new ArrayList<>(); // Records the message as it is when the failure handling receives it.
        doAnswer(invocation -> {
            failed.add(invocation.getArgument(1, Packet.class).toXML());
            return null;
        }).when(messageRouter).routingFailed(eq(RECIPIENT_DESKTOP), any(Packet.class));

        // Execute system under test.
        routingTable.routePacket(RECIPIENT_DESKTOP, message);

        // Verify result.
        assertEquals(1, failed.size(), "A message that could not be delivered should be handed to the failure handling exactly once.");
        assertTrue(failed.get(0).contains(CARBONS_NAMESPACE), "The private element should still be present when delivery failed, so that a retry honours it.");
    }

    /**
     * Verifies that a private message that is sent to the bare JID of a local user is delivered only to the session
     * with the highest priority, rather than to all carbons-enabled sessions.
     */
    @Test
    public void testPrivateMessageToBareJIDIsDeliveredOnce() {
        // Setup test fixture.
        final Message message = createMessage(RECIPIENT_DESKTOP.asBareJID(), true);
        final List<String> delivered = recordProcessedXml(desktop);

        // Execute system under test.
        routingTable.routePacket(RECIPIENT_DESKTOP.asBareJID(), message);

        // Verify result.
        verify(laptop, never().description("A private message should not be delivered to every carbons-enabled session of the recipient.")).process(any(Packet.class));
        assertEquals(1, delivered.size(), "The session with the highest priority should receive the message exactly once.");
        assertFalse(delivered.get(0).contains(CARBONS_NAMESPACE), "The private element should be removed before the message is delivered.");
    }

    /**
     * Verifies that a message that is not private, sent to the bare JID of a local user, is delivered to all
     * carbons-enabled sessions of that user.
     */
    @Test
    public void testMessageToBareJIDIsDeliveredToAllCarbonsEnabledSessions() {
        // Setup test fixture.
        final Message message = createMessage(RECIPIENT_DESKTOP.asBareJID(), false);

        // Execute system under test.
        routingTable.routePacket(RECIPIENT_DESKTOP.asBareJID(), message);

        // Verify result.
        verify(desktop, description("A carbons-enabled session should receive the message.")).process(any(Packet.class));
        verify(laptop, description("A carbons-enabled session should receive the message.")).process(any(Packet.class));
    }

    /**
     * Creates a chat message from the sender to the provided recipient, that is optionally marked as private.
     */
    private static Message createMessage(final JID to, final boolean isPrivate) {
        final Message message = new Message();
        message.setType(Message.Type.chat);
        message.setFrom(SENDER);
        message.setTo(to);
        message.setBody("Hello");
        if (isPrivate) {
            message.getElement().addElement("private", CARBONS_NAMESPACE);
        }
        assertEquals(!isPrivate, Forwarded.isEligibleForCarbonsDelivery(message), "The message should be eligible for carbons delivery only when it is not private (test fixture setup).");
        return message;
    }

    /**
     * Records the XML of each stanza that the session is asked to process, at the moment that it is asked, so that
     * changes made to the stanza afterwards do not affect what a test checks.
     */
    private static List<String> recordProcessedXml(final LocalClientSession session) {
        final List<String> processed = new ArrayList<>();
        doAnswer(invocation -> {
            processed.add(invocation.getArgument(0, Packet.class).toXML());
            return null;
        }).when(session).process(any(Packet.class));
        return processed;
    }

    /**
     * Creates a mock of an available, carbons-enabled session of a local user.
     */
    private static LocalClientSession mockSession(final JID address, final int priority) {
        final Presence presence = new Presence();
        presence.setFrom(address);
        presence.setPriority(priority);

        final LocalClientSession session = mock(LocalClientSession.class, withSettings().lenient());
        doReturn(address).when(session).getAddress();
        doReturn(presence).when(session).getPresence();
        doReturn(true).when(session).isInitialized();
        doReturn(true).when(session).isMessageCarbonsEnabled();
        return session;
    }
}
