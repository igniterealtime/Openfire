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
package org.jivesoftware.openfire.muc;

import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.xmpp.packet.Message;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

/**
 * Unit tests that verify how {@link HistoryRequest} selects the history that it sends.
 *
 * @author Matthew Vivian
 */
public class HistoryRequestTest
{
    private static Message message(final String body, final String... stamps)
    {
        final Message message = new Message();
        message.setType(Message.Type.groupchat);
        message.setBody(body);
        for (final String stamp : stamps) {
            message.addChildElement("delay", "urn:xmpp:delay").addAttribute("stamp", stamp);
        }
        return message;
    }

    /**
     * A message with two delays is ordered by the last, which the room added. The 'since' cut-off must read the same
     * stamp, or the scan stops at the sender's earlier stamp before reaching a message that qualifies.
     */
    @Test
    public void testSinceCutOffReadsTheStampThatOrdersTheHistory() throws Exception
    {
        // Arrange
        final List<Message> history = new ArrayList<>();
        history.add(message("single", "2026-01-01T10:00:00Z"));
        history.add(message("two delays", "2026-01-01T08:00:00Z", "2026-01-01T10:05:00Z"));
        HistoryStrategy.sortByStamp(history);
        final LinkedList<Message> sorted = new LinkedList<>(history);
        final MUCRoomHistory roomHistory = mock(MUCRoomHistory.class);
        when(roomHistory.getReverseMessageHistory()).thenReturn(sorted.listIterator(sorted.size()));
        final MUCOccupant occupant = mock(MUCOccupant.class);
        final Element join = DocumentHelper.createElement("x");
        join.addElement("history").addAttribute("since", "2026-01-01T09:00:00Z");

        // Act
        new HistoryRequest(join).sendHistory(occupant, roomHistory);

        // Assert
        final ArgumentCaptor<Message> sent = ArgumentCaptor.forClass(Message.class);
        verify(occupant, times(2).description("both messages were accepted after the 'since' time")).send(sent.capture());
        assertEquals("single", sent.getAllValues().get(0).getBody(), "the history must be sent oldest first");
        assertEquals("two delays", sent.getAllValues().get(1).getBody(), "the two-delay message was accepted last");
    }
}
