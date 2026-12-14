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
import java.time.Instant;

/**
 * Tells the FMUC rooms of one group chat service that a server-to-server session closed, so that a Federated room with
 * a peer on a domain that the session served probes the link at once (R58), and reports the state of the outgoing
 * session that carries the service's stanzas to a peer server, so that the rooms hold their deadlines while Stream
 * Management can still resume that session (R90), and closes that session when a probe sent over it went unanswered,
 * so that the room starts again on a new connection (R91).
 *
 * The FMUC coordinator of the service creates one, starts it when the service is initialised and stops it when the
 * service shuts down. Today it is {@link FederationServerSessionListener}.
 *
 * @author Matthew Vivian
 */
interface FMUCLinkCloseSource
{
    /**
     * Closes the outgoing session to a peer server's domain over which a probe went unanswered (R91), as
     * {@link FMUCLinkCloseSource#closeStalledOutgoingSession(String, Instant, Instant)} does: what a room's FMUC handler
     * needs of the source, so that it can be given another in tests.
     */
    @FunctionalInterface
    interface StalledSessionCloser
    {
        /**
         * See {@link FMUCLinkCloseSource#closeStalledOutgoingSession(String, Instant, Instant)}.
         *
         * @param peerDomain the domain of the peer room's address.
         * @param probeSentAt when the probe that went unanswered was handed over for sending.
         * @param now the current time, as the room's handler reads it.
         * @return true when a session is closed.
         */
        boolean closeStalledOutgoingSession(@Nonnull String peerDomain, @Nonnull Instant probeSentAt, @Nonnull Instant now);
    }

    /**
     * Closes the outgoing session from the service to a peer server's domain, because a probe that a room sent over it
     * went unanswered for the probe timeout (R91). A connection that TCP has stopped moving (after an outage, its
     * retransmission timer can back off to a minute or more) then no longer delays the join that re-establishes the
     * federation: Openfire opens a new session on demand, when the room or anything else on the server next sends to
     * that domain. Only a session that has a connection is closed: a session that Stream Management detached has none
     * to stall, and what it holds for its resumption is kept.
     *
     * A session that was closed this way after the probe was sent is not closed again, nor is the session that replaced
     * it: the probe went over the session that was closed. So when the probes of several rooms went unanswered over one
     * session, it is closed once. Takes no lock of Openfire's session handling, and does no I/O on the calling thread,
     * so that it can be invoked while holding the lock of a room.
     *
     * @param peerDomain the domain of the peer room's address.
     * @param probeSentAt when the probe that went unanswered was handed over for sending.
     * @param now the current time, as the room's handler reads it.
     * @return true when a session is closed.
     */
    boolean closeStalledOutgoingSession(@Nonnull String peerDomain, @Nonnull Instant probeSentAt, @Nonnull Instant now);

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
