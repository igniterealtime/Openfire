/*
 * Copyright (C) 2017-2026 Ignite Realtime Foundation. All rights reserved.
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

package org.jivesoftware.openfire.event;

import org.jivesoftware.openfire.session.Session;

/**
 * Interface to listen for server session events (s2s), for the incoming and outgoing server sessions of this cluster
 * node. Use the {@link ServerSessionEventDispatcher#addListener(ServerSessionEventListener)} method to register for
 * events.
 *
 * Listeners receive both incoming and outgoing server sessions, and are told when each of them is destroyed, whichever
 * way it closes. An implementation that is concerned with only one kind must check the type of the session (for
 * example, {@code session instanceof OutgoingServerSession}) and ignore the others. An incoming server session only
 * receives stanzas: a stanza that is processed on it is not sent to the remote server.
 *
 * A session that is detached by Stream Management is not destroyed until it is closed or its resumption window ends:
 * detaching and resuming it are not reported. A server that resumes an incoming stream first authenticates a new
 * incoming session on its new connection: that session is reported as created, and then as destroyed when it hands its
 * connection to the resumed session. Methods are invoked on the thread that dispatches the event, which can
 * be a network thread, so an implementation should return quickly; events for one session can arrive on different
 * threads. The dispatching code can hold a lock while a method is invoked (an outgoing session is reported as created
 * while the cluster-wide lock for its domain pair is held), so an implementation must not wait for other server
 * sessions to be established or closed. When events for one session are dispatched at the same moment on different
 * threads, as when its connection closes while it is being authenticated, they can arrive in either order.
 *
 * @author Manasse Ngudia manasse@mnsuccess.com
 */
public interface ServerSessionEventListener {

    /**
     * A domain was authenticated on a server session: an outgoing session to a remote server, when a local domain is
     * authenticated to the remote domain, or an incoming session from a remote server, when that server authenticated
     * its domain with dialback, or once the stream that it restarts after SASL authentication is established.
     *
     * This is invoked again for a session when a domain is authenticated on it again, so an implementation must cope
     * with being invoked more than once for the same session.
     *
     * @param session the connected session of a server
     */
    void sessionCreated( Session session );

    /**
     * A session of a server, for which {@link #sessionCreated(Session)} was invoked, ended. This is invoked once per
     * session, however it ended: its connection closed, Openfire closed it, or Stream Management kept it after its
     * connection broke, and it was not resumed in time.
     *
     * @param session the session of a server that ended.
     */
    void sessionDestroyed( Session session );

}
