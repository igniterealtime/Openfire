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

import org.xmpp.packet.Packet;

/**
 * The way in which {@link FMUCHandler} sends a stanza to another FMUC node. The server sends through the packet
 * router; tests record what is sent.
 *
 * @author Matthew Vivian
 */
interface FMUCOutbox
{
    /**
     * Sends a stanza. The stanza is fully addressed.
     *
     * @param stanza the stanza to send.
     */
    void send(Packet stanza);
}
