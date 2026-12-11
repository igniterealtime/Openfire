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

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jivesoftware.openfire.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dispatches server session events (s2s) to the registered {@link ServerSessionEventListener listeners}. Each event has
 * a {@link EventType type}.
 *
 * Openfire dispatches {@link EventType#session_created} each time a domain is authenticated on a server session of this
 * cluster node: for an outgoing session, when a local domain is authenticated to the remote domain, which can repeat
 * for a session that is already established; for an incoming session, when the remote server authenticated a domain
 * with dialback, or once the stream that it restarts after SASL authentication is established.
 *
 * Openfire dispatches {@link EventType#session_destroyed} once for each session for which it dispatched
 * {@link EventType#session_created}, when that session ends, whichever way it ends: its connection closes, Openfire
 * closes it (for example because a changed permission policy no longer allows the remote domain), or a session that
 * Stream Management kept after its connection broke ends without being resumed. A session that is detached by Stream
 * Management is not destroyed until it is closed or its resumption window ends: detaching and resuming it dispatch
 * nothing.
 *
 * Openfire dispatches these events through {@link #dispatchLifecycleEvent(Session, EventType)}, which keeps that
 * promise: it remembers which sessions it dispatched events for, drops {@link EventType#session_destroyed} for a
 * session for which it did not dispatch {@link EventType#session_created}, or for which it already dispatched
 * {@link EventType#session_destroyed}, and drops {@link EventType#session_created} for a session that was destroyed.
 * Sessions are remembered through weak references, so that this does not keep them in memory. Events dispatched
 * through {@link #dispatchEvent(Session, EventType)} are delivered as given, and are not remembered.
 *
 * Listeners are invoked on the thread that dispatches the event, which can be a network thread, and events for one
 * session can be dispatched on different threads. This class holds no lock of its own while a listener is invoked, but
 * the code that dispatches an event can hold one: an outgoing session is reported as created while the cluster-wide
 * lock for its domain pair is held, so a listener must not wait for the establishment of an outgoing session. Events
 * for one session that are dispatched at the same moment on different threads can reach listeners in either order. An
 * exception that a listener throws is logged, and does not stop the event from being dispatched to other listeners.
 *
 * @author Manasse Ngudia manasse@mnsuccess.com
 */
public class ServerSessionEventDispatcher {

    private static final Logger Log = LoggerFactory.getLogger(ServerSessionEventDispatcher.class);

    private static List<ServerSessionEventListener> listeners =
            new CopyOnWriteArrayList<>();

    /**
     * Per session, whether it ended (true) or was reported as created and did not end yet (false), so that a session is
     * reported as destroyed once, only when it was reported as created, and is not reported as created after it ended.
     * Access is synchronised on the map.
     */
    private static final Map<Session, Boolean> destroyedBySession = Collections.synchronizedMap(new WeakHashMap<>());

    private ServerSessionEventDispatcher() {
        // Not instantiable.
    }

    /**
     * Registers a listener to receive events.
     *
     * @param listener the listener.
     */
    public static void addListener(ServerSessionEventListener listener) {
        if (listener == null) {
            throw new NullPointerException();
        }
        listeners.add(listener);
    }

    /**
     * Unregisters a listener to receive events.
     *
     * @param listener the listener.
     */
    public static void removeListener(ServerSessionEventListener listener) {
        listeners.remove(listener);
    }

    /**
     * Dispatches an event to all listeners, as given. Listeners are invoked on the calling thread.
     *
     * Openfire itself dispatches through {@link #dispatchLifecycleEvent(Session, EventType)}; an event dispatched
     * through this method is not paired with the events that Openfire dispatches for the session.
     *
     * @param session the session.
     * @param eventType the event type.
     */
    public static void dispatchEvent(Session session, EventType eventType) {
        for (ServerSessionEventListener listener : listeners) {
            try {
                switch (eventType) {
                    case session_created: {
                        listener.sessionCreated(session);
                        break;
                    }
                    case session_destroyed: {
                        listener.sessionDestroyed(session);
                        break;
                    }
                    default:
                        break;
                }
            }
            catch (Exception e) {
                Log.error(e.getMessage(), e);
            }
        }
    }

    /**
     * Dispatches an event that Openfire's own session processing raises for a session it created or ended, unless the
     * event does not apply to the session: {@link EventType#session_destroyed} is dispatched only for a session for
     * which {@link EventType#session_created} was dispatched through this method, and only once, and
     * {@link EventType#session_created} is not dispatched for a session that was destroyed. Listeners are invoked on the
     * calling thread, with any lock that it holds; this method holds no lock of its own while it invokes them.
     *
     * This method is internal to Openfire: plugins dispatch through {@link #dispatchEvent(Session, EventType)}.
     *
     * @param session the session.
     * @param eventType the event type.
     */
    public static void dispatchLifecycleEvent(Session session, EventType eventType) {
        if (!applies(session, eventType)) {
            Log.trace("Not dispatching {} for session {}, which was not reported as created, or was reported as destroyed already.", eventType, session);
            return;
        }
        dispatchEvent(session, eventType);
    }

    /**
     * Records the event for the session, and returns whether it is to be dispatched.
     *
     * @param session the session.
     * @param eventType the event type.
     * @return true if the event is to be dispatched.
     */
    private static boolean applies(Session session, EventType eventType) {
        synchronized (destroyedBySession) {
            final Boolean destroyed = destroyedBySession.get(session);
            switch (eventType) {
                case session_created:
                    if (Boolean.TRUE.equals(destroyed)) {
                        return false;
                    }
                    destroyedBySession.put(session, Boolean.FALSE);
                    return true;
                case session_destroyed:
                    // Recorded also for a session that was not reported as created, so that it is not reported as created after it ended.
                    destroyedBySession.put(session, Boolean.TRUE);
                    return Boolean.FALSE.equals(destroyed);
                default:
                    return true;
            }
        }
    }

    /**
     * Represents valid event types.
     */
    public enum EventType {

        /**
         * A domain was authenticated on a server session. Dispatched again for a session when a domain is authenticated
         * on it again.
         */
        session_created,

        /**
         * A server session for which {@link #session_created} was dispatched ended. Dispatched once per session.
         */
        session_destroyed,
    }
}
