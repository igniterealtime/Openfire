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
package org.jivesoftware.openfire.muc.spi;

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.PacketError;

import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests that verify the implementation of {@link IQMUCvCardHandler}.
 *
 * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3456">OF-3456</a>
 */
@ExtendWith(MockitoExtension.class)
public class IQMUCvCardHandlerTest
{
    @Mock
    private MultiUserChatService mucService;

    private IQMUCvCardHandler handler;

    /**
     * Sets up an Openfire home directory and disables database persistence, so that system properties can be changed.
     */
    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    /**
     * Creates the handler under test, with room vCards disabled by configuration.
     */
    @BeforeEach
    public void setUp() {
        IQMUCvCardHandler.PROPERTY_ENABLED.setValue(false);
        handler = new IQMUCvCardHandler(mucService);
    }

    /**
     * Restores the default configuration.
     */
    @AfterEach
    public void tearDown() {
        IQMUCvCardHandler.PROPERTY_ENABLED.setValue(true);
        Fixtures.clearExistingProperties();
    }

    /**
     * Verifies that a request to store a room vCard is refused, without the room being looked up, when room vCards
     * are disabled.
     */
    @Test
    public void testSetRefusedWhenDisabled() {
        // Setup test fixture.
        final IQ request = createRequest(IQ.Type.set);

        // Execute system under test.
        final IQ result = handler.handleIQ(request);

        // Verify result.
        assertNotNull(result, "A vCard update request should be answered, also when room vCards are disabled.");
        assertEquals(IQ.Type.error, result.getType(), "A vCard update request should be answered with an error when room vCards are disabled.");
        assertEquals(PacketError.Condition.service_unavailable, result.getError().getCondition(), "A vCard update request should be refused with 'service-unavailable' when room vCards are disabled.");
        verifyNoInteractions(mucService);
    }

    /**
     * Verifies that a request to retrieve a room vCard is refused, without the room being looked up, when room vCards
     * are disabled.
     */
    @Test
    public void testGetRefusedWhenDisabled() {
        // Setup test fixture.
        final IQ request = createRequest(IQ.Type.get);

        // Execute system under test.
        final IQ result = handler.handleIQ(request);

        // Verify result.
        assertNotNull(result, "A vCard retrieve request should be answered, also when room vCards are disabled.");
        assertEquals(IQ.Type.error, result.getType(), "A vCard retrieve request should be answered with an error when room vCards are disabled.");
        assertEquals(PacketError.Condition.service_unavailable, result.getError().getCondition(), "A vCard retrieve request should be refused with 'service-unavailable' when room vCards are disabled.");
        verifyNoInteractions(mucService);
    }

    /**
     * Verifies that a request to retrieve a room vCard is processed, rather than refused, when room vCards are enabled.
     */
    @Test
    public void testGetProcessedWhenEnabled() {
        // Setup test fixture.
        IQMUCvCardHandler.PROPERTY_ENABLED.setValue(true);
        when(mucService.getChatRoomLock("room")).thenReturn(new ReentrantLock());
        final IQ request = createRequest(IQ.Type.get);

        // Execute system under test.
        final IQ result = handler.handleIQ(request);

        // Verify result.
        assertNotNull(result, "A vCard retrieve request should be answered when room vCards are enabled.");
        assertEquals(IQ.Type.error, result.getType(), "A vCard retrieve request for a room that does not exist should be answered with an error.");
        assertEquals(PacketError.Condition.item_not_found, result.getError().getCondition(), "A vCard retrieve request should be processed when room vCards are enabled, and be answered with 'item-not-found' for a room that does not exist.");
        verify(mucService).getChatRoom("room");
    }

    /**
     * Creates a vCard IQ of the provided type, from a user to a room.
     */
    private static IQ createRequest(final IQ.Type type) {
        final IQ iq = new IQ(type);
        iq.setFrom(new JID("owner", "example.org", "desktop"));
        iq.setTo(new JID("room", "conference.example.org", null));
        iq.setChildElement(IQMUCvCardHandler.REQUEST_ELEMENT_NAME, IQMUCvCardHandler.NAMESPACE);
        return iq;
    }
}
