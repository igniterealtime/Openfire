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
package org.jivesoftware.openfire.handler;

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.user.UserManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.PacketError;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

/**
 * Verifies the implementation of {@link IQPrivateHandler}
 */
public class IQPrivateHandlerTest
{
    /**
     * Prepares the Openfire home directory that system properties are read from.
     */
    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
    }

    /**
     * Verifies that a request with a query that has no child element is answered with a 'not-acceptable' error, as
     * XEP-0049 section 2.3 requires.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3412">OF-3412</a>
     */
    @Test
    public void emptyQueryIsNotAcceptable() throws Exception
    {
        // Setup test fixture.
        final UserManager userManager = mock(UserManager.class);
        when(userManager.isRegisteredUser(any(JID.class), anyBoolean())).thenReturn(true);
        final IQ request = new IQ(IQ.Type.get);
        request.setFrom(new JID("john", Fixtures.XMPP_DOMAIN, "desktop"));
        request.setChildElement("query", IQPrivateHandler.NAMESPACE);
        final IQPrivateHandler handler = new IQPrivateHandler();

        // Execute system under test.
        final IQ result;
        try (final MockedStatic<UserManager> mocked = mockStatic(UserManager.class)) {
            mocked.when(UserManager::getInstance).thenReturn(userManager);
            result = handler.handleIQ(request);
        }

        // Verify result.
        assertEquals(IQ.Type.error, result.getType(), "A query without a child element should be answered with an error.");
        assertEquals(PacketError.Condition.not_acceptable, result.getError().getCondition(), "A query without a child element should be answered with a 'not-acceptable' error.");
    }
}
