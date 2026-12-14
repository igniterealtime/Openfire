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

import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests the state that the Federation page shows for a federation (R71).
 *
 * @author Matthew Vivian
 */
public class FederationStatusStateTest
{
    private static final JID PEER = new JID("orchard@rooms.north.example");
    private static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");
    private static final FMUCSettings SETTINGS = FMUCSettings.defaults();

    private static FMUCFederation federatedAfterAFailure(final FMUCFederation.Role role, final FMUCSettings settings) {
        final FMUCFederation federation = new FMUCFederation(PEER, role);
        if (role == FMUCFederation.Role.JOINING) {
            federation.joinRequested(NOW, settings);
        }
        federation.joinCompleted(NOW);
        final Message message = new Message();
        message.setType(Message.Type.groupchat);
        message.setTo(PEER);
        message.setBody("one");
        federation.stanzaToSend(message, NOW, settings);
        federation.failure("a message came back with the error 'remote-server-timeout'", NOW.plusSeconds(1), settings);
        return federation;
    }

    @Test
    public void testFederationOnAWorkingLinkIsShownAsFederated() {
        final FMUCFederation federation = new FMUCFederation(PEER, FMUCFederation.Role.JOINED);
        federation.joinCompleted(NOW);

        final FMUCHandler.FederationStatus status = FMUCHandler.FederationStatus.of(federation, 1, NOW);

        assertEquals("federated", status.getState(), "a federation whose link works is shown as federated");
    }

    @Test
    public void testAFailureIsShownByThePhase() {
        final FMUCFederation joining = federatedAfterAFailure(FMUCFederation.Role.JOINING, SETTINGS);
        final FMUCFederation joined = federatedAfterAFailure(FMUCFederation.Role.JOINED, SETTINGS);

        assertEquals("waiting", FMUCHandler.FederationStatus.of(joining, 1, NOW.plusSeconds(2)).getState(), "the joining side is shown as waiting after a failure");
        assertEquals("interrupted", FMUCHandler.FederationStatus.of(joined, 1, NOW.plusSeconds(2)).getState(), "the joined side is shown as interrupted after a failure");
    }
}
