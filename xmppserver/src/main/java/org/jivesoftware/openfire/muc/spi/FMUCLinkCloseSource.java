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

import javax.annotation.Nonnull;

/**
 * Tells the FMUC rooms of one group chat service that a server-to-server session closed, so that a Federated room with
 * a peer on a domain that the session served probes the link at once (R58), and reports the state of the outgoing
 * session that carries the service's stanzas to a peer server, so that the rooms hold their deadlines while Stream
 * Management can still resume that session (R90).
 *
 * The FMUC coordinator of the service creates one, starts it when the service is initialised and stops it when the
 * service shuts down. Today it is {@link FederationServerSessionListener}.
 *
 * @author Matthew Vivian
 */
interface FMUCLinkCloseSource
{
    /**
     * The state of the outgoing server-to-server session from a group chat service to a peer server's domain, as seen
     * on this server. Declared in the order in which one is preferred to the next, should more than one session carry
     * the same pair of domains.
     */
    enum SessionState
    {
        /**
         * The session has a connection.
         */
        ATTACHED,

        /**
         * The session is detached (XEP-0198), or is being resumed, and its detach timeout has not passed: Openfire
         * holds what is sent to it, and delivers it if the session is resumed.
         */
        RESUMABLE,

        /**
         * The session is detached, and its detach timeout has passed: it is about to be ended.
         */
        DETACHED,

        /**
         * No such session is known on this server.
         */
        NONE
    }

    /**
     * Starts telling the rooms of the service of closes.
     */
    void start();

    /**
     * Stops telling the rooms of the service of closes: the service shut down.
     */
    void stop();

    /**
     * Returns the state of the outgoing session from the service to a peer server's domain. Reads only sessions of
     * this server, and takes no lock of Openfire's session handling, so that it can be invoked while holding the lock
     * of a room.
     *
     * @param peerDomain the domain of the peer room's address (for example a conference service of the other server).
     * @return the state of that session, or {@link SessionState#NONE} when there is none.
     */
    @Nonnull
    SessionState outgoingSessionTo(@Nonnull String peerDomain);
}
