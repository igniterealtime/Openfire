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

import org.dom4j.QName;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.user.UserManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests that verify how {@link OfflineMessageStrategy} handles the Message Carbons (XEP-0280) private element of a
 * message for a local user that is not online.
 *
 * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3468">OF-3468</a>
 */
public class OfflineMessageStrategyCarbonsTest
{
    private static final String CARBONS_NAMESPACE = "urn:xmpp:carbons:2";
    private static final JID SENDER = new JID("jane", Fixtures.XMPP_DOMAIN, "phone");
    private static final JID RECIPIENT = new JID("john", Fixtures.XMPP_DOMAIN, "desktop");

    private OfflineMessageStrategy offlineMessageStrategy;
    private OfflineMessageStore offlineMessageStore;
    private PacketRouter packetRouter;
    private OfflineMessageStrategy.Type originalType;

    /**
     * Sets up an Openfire home directory and disables database persistence, so that configuration can be read.
     */
    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    /**
     * Creates an offline message strategy for which the recipient is a (future) local user, which stores messages
     * in, and routes errors to, mocks.
     */
    @BeforeEach
    public void setUp() {
        Fixtures.clearExistingProperties();
        UserManager.ALLOW_FUTURE_USERS.setValue(true);

        offlineMessageStore = mock(OfflineMessageStore.class);
        packetRouter = mock(PacketRouter.class);

        final XMPPServer xmppServer = Fixtures.mockXMPPServer();
        doReturn(offlineMessageStore).when(xmppServer).getOfflineMessageStore();
        doReturn(packetRouter).when(xmppServer).getPacketRouter();
        XMPPServer.setInstance(xmppServer);

        offlineMessageStrategy = new OfflineMessageStrategy();
        offlineMessageStrategy.initialize(xmppServer);
        originalType = offlineMessageStrategy.getType();
    }

    /**
     * Restores the (static) strategy type and the server instance, and removes any configuration that a test changed.
     */
    @AfterEach
    public void tearDown() {
        offlineMessageStrategy.setType(originalType);
        XMPPServer.setInstance(null);
        Fixtures.clearExistingProperties();
    }

    /**
     * Verifies that a private message is stored offline without its private element, as the element is removed when
     * a message is delivered.
     */
    @Test
    public void testPrivateElementRemovedWhenStored() {
        // Setup test fixture.
        offlineMessageStrategy.setType(OfflineMessageStrategy.Type.store);
        final Message message = createPrivateMessage();
        final List<String> storedXml = new ArrayList<>(); // Records the message as it is when it is stored, as the store serialises it then.
        doAnswer(invocation -> {
            storedXml.add(invocation.getArgument(0, Message.class).toXML());
            return null;
        }).when(offlineMessageStore).addMessage(any(Message.class));

        // Execute system under test.
        offlineMessageStrategy.storeOffline(message);

        // Verify result.
        assertEquals(1, storedXml.size(), "The message should be stored offline exactly once.");
        assertFalse(storedXml.get(0).contains(CARBONS_NAMESPACE), "The private element should be removed before the message is stored offline.");
    }

    /**
     * Verifies that the error that bounces a private message keeps the private element, so that the error is not
     * carbon-copied to the other sessions of the sender.
     */
    @Test
    public void testPrivateElementKeptWhenBounced() {
        // Setup test fixture.
        offlineMessageStrategy.setType(OfflineMessageStrategy.Type.bounce);
        final Message message = createPrivateMessage();

        // Execute system under test.
        offlineMessageStrategy.storeOffline(message);

        // Verify result.
        final ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);
        verify(packetRouter, description("The message should be bounced to the sender.")).route(captor.capture());
        assertEquals(SENDER, captor.getValue().getTo(), "The error should be addressed to the sender of the message.");
        assertNotNull(captor.getValue().getError(), "The bounced message should be an error.");
        assertNotNull(captor.getValue().getElement().element(QName.get("private", CARBONS_NAMESPACE)), "The error should keep the private element, so that it is not carbon-copied.");
    }

    /**
     * Creates a private chat message from the sender to the recipient, with a chat state that would make it eligible
     * for carbons delivery if it were not private.
     */
    private static Message createPrivateMessage() {
        final Message message = new Message();
        message.setType(Message.Type.chat);
        message.setFrom(SENDER);
        message.setTo(RECIPIENT);
        message.setBody("Hello");
        message.getElement().addElement("active", "http://jabber.org/protocol/chatstates");
        message.getElement().addElement("private", CARBONS_NAMESPACE);
        return message;
    }
}
