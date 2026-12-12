/*
 * Copyright (C) 2018-2026 Ignite Realtime Foundation. All rights reserved.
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

import org.junit.jupiter.api.Test;
import org.xmpp.packet.Message;
import org.xmpp.packet.PacketExtension;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * This tests the business rules for storing messages as described in <a href="http://xmpp.org/extensions/xep-0160.html#types">3. Handling of Message Types</a>.
 *
 * @author csh
 */
public class OfflineMessageStoreTest {

    @Test
    public void shouldNotStoreGroupChatMessages() {
        // XEP-0160: "groupchat" message types SHOULD NOT be stored offline
        Message message = new Message();
        message.setType(Message.Type.groupchat);
        assertFalse(OfflineMessageStore.shouldStoreMessage(message));
    }

    @Test
    public void shouldNotStoreHeadlineMessages() {
        // XEP-0160: "headline" message types SHOULD NOT be stored offline
        Message message = new Message();
        message.setType(Message.Type.headline);
        assertFalse(OfflineMessageStore.shouldStoreMessage(message));
    }

    @Test
    public void shouldNotStoreErrorMessages() {
        // XEP-0160: "error" message types SHOULD NOT be stored offline,
        Message message = new Message();
        message.setType(Message.Type.error);
        assertFalse(OfflineMessageStore.shouldStoreMessage(message));
    }

    @Test
    public void shouldStoreNormalMessages() {
        // XEP-0160: Messages with a 'type' attribute whose value is "normal" (or messages with no 'type' attribute) SHOULD be stored offline.
        Message message = new Message();
        message.setType(Message.Type.normal);
        assertTrue(OfflineMessageStore.shouldStoreMessage(message));

        Message message2 = new Message();
        assertTrue(OfflineMessageStore.shouldStoreMessage(message2));
    }

    @Test
    public void shouldNotStoreEmptyChatMessages() {
        // XEP-0160: "chat" message types SHOULD be stored offline unless they only contain chat state notifications
        Message message = new Message();
        message.setType(Message.Type.chat);
        assertFalse(OfflineMessageStore.shouldStoreMessage(message));
    }

    @Test
    public void shouldStoreNonEmptyChatMessages() {
        // XEP-0160: "chat" message types SHOULD be stored offline unless they only contain chat state notifications
        Message message = new Message();
        message.setType(Message.Type.chat);
        message.setBody(" ");
        assertTrue(OfflineMessageStore.shouldStoreMessage(message));
    }

    @Test
    public void shouldNotStoreEmptyChatMessagesWithOnlyChatStates() {
        Message message = new Message();
        message.setType(Message.Type.chat);
        PacketExtension chatState = new PacketExtension("composing", "http://jabber.org/protocol/chatstates");
        message.addExtension(chatState);
        assertFalse(OfflineMessageStore.shouldStoreMessage(message));
    }

    @Test
    public void shouldNotStoreEmptyChatMessagesWithOnlyChatStatesAndThread() {
        Message message = new Message();
        message.setType(Message.Type.chat);
        message.setThread("1234");
        PacketExtension chatState = new PacketExtension("composing", "http://jabber.org/protocol/chatstates");
        message.addExtension(chatState);
        assertFalse(OfflineMessageStore.shouldStoreMessage(message));
    }

    /**
     * Verifies that a chat message that holds only a chat state notification and a 'delay' element is not stored.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-2081">OF-2081</a>
     */
    @Test
    public void shouldNotStoreEmptyChatMessagesWithOnlyChatStatesAndDelay() {
        // Setup test fixture.
        final Message message = new Message();
        message.setType(Message.Type.chat);
        message.addExtension(new PacketExtension("composing", "http://jabber.org/protocol/chatstates"));
        message.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "2026-12-13T10:00:00Z");

        // Execute system under test.
        final boolean result = OfflineMessageStore.shouldStoreMessage(message);

        // Verify result.
        assertFalse(result, "A message that holds only a chat state notification and a 'delay' element has no content worth storing.");
    }

    /**
     * Verifies that a chat message that has a body is stored, also when it has a 'delay' element.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-2081">OF-2081</a>
     */
    @Test
    public void shouldStoreChatMessagesWithBodyAndDelay() {
        // Setup test fixture.
        final Message message = new Message();
        message.setType(Message.Type.chat);
        message.setBody("hello");
        message.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", "2026-12-13T10:00:00Z");

        // Execute system under test.
        final boolean result = OfflineMessageStore.shouldStoreMessage(message);

        // Verify result.
        assertTrue(result, "A message with a body should be stored, whether or not it has a 'delay' element.");
    }

    @Test
    public void shouldStoreEmptyChatMessagesWithOtherExtensions() {
        Message message = new Message();
        message.setType(Message.Type.chat);
        PacketExtension chatState = new PacketExtension("composing", "http://jabber.org/protocol/chatstates");
        message.addExtension(chatState);
        PacketExtension packetExtension2 = new PacketExtension("received", "urn:xmpp:receipts");
        message.addExtension(packetExtension2);
        assertTrue(OfflineMessageStore.shouldStoreMessage(message));
    }
}
