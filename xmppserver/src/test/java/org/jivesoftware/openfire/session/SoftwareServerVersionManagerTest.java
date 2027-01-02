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
package org.jivesoftware.openfire.session;

import org.junit.jupiter.api.Test;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Verifies which server sessions {@link SoftwareServerVersionManager} queries for their software version.
 *
 * @author Matthew Vivian
 */
public class SoftwareServerVersionManagerTest
{
    @Test
    public void incomingSessionIsNotQueried() throws Exception
    {
        // Arrange
        final IncomingServerSession session = mock(IncomingServerSession.class);
        final SoftwareServerVersionManager manager = new SoftwareServerVersionManager();

        // Act
        manager.sessionCreated(session);

        // Assert
        verify(session, never().description("An incoming server session can only receive, so it must not be sent a version query.")).process(any(Packet.class));
    }

    @Test
    public void outgoingSessionIsQueried() throws Exception
    {
        // Arrange
        final OutgoingServerSession session = mock(OutgoingServerSession.class);
        when(session.getAddress()).thenReturn(new JID("remote.example.org"));
        when(session.getServerName()).thenReturn("local.example.org");
        final SoftwareServerVersionManager manager = new SoftwareServerVersionManager();

        // Act
        manager.sessionCreated(session);

        // Assert
        final ArgumentCaptor<Packet> sent = ArgumentCaptor.forClass(Packet.class);
        verify(session, times(1).description("An outgoing server session must be sent one version query when it is created.")).process(sent.capture());
        assertEquals("jabber:iq:version", ((IQ) sent.getValue()).getChildElement().getNamespaceURI(), "The query sent to an outgoing server session must ask for its software version.");
    }
}
