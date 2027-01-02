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
package org.jivesoftware.openfire.event;

import org.jivesoftware.openfire.session.Session;

import javax.annotation.Nonnull;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A listener for server session events that records the events that it receives, in order, for tests. It is registered
 * with {@link ServerSessionEventDispatcher} when it is created, and unregistered when it is closed.
 *
 * @author Matthew Vivian
 */
public final class RecordingServerSessionEventListener implements ServerSessionEventListener, AutoCloseable
{
    /**
     * An event that the listener received.
     *
     * @param type the type of the event.
     * @param session the session that the event was for.
     */
    public record Event(@Nonnull ServerSessionEventDispatcher.EventType type, @Nonnull Session session) {}

    private final List<Event> events = new CopyOnWriteArrayList<>();

    private RecordingServerSessionEventListener()
    {
    }

    /**
     * Creates a listener and registers it with the dispatcher.
     *
     * @return the registered listener, to be closed when the test is done with it.
     */
    @Nonnull
    public static RecordingServerSessionEventListener register()
    {
        final RecordingServerSessionEventListener listener = new RecordingServerSessionEventListener();
        ServerSessionEventDispatcher.addListener(listener);
        return listener;
    }

    /**
     * Returns the events that were received so far, in order.
     *
     * @return a copy of the received events.
     */
    @Nonnull
    public List<Event> events()
    {
        return List.copyOf(events);
    }

    /**
     * An event of type {@link ServerSessionEventDispatcher.EventType#session_created} for the provided session.
     *
     * @param session the session.
     * @return the event.
     */
    @Nonnull
    public static Event created(@Nonnull final Session session)
    {
        return new Event(ServerSessionEventDispatcher.EventType.session_created, session);
    }

    /**
     * An event of type {@link ServerSessionEventDispatcher.EventType#session_destroyed} for the provided session.
     *
     * @param session the session.
     * @return the event.
     */
    @Nonnull
    public static Event destroyed(@Nonnull final Session session)
    {
        return new Event(ServerSessionEventDispatcher.EventType.session_destroyed, session);
    }

    @Override
    public void sessionCreated(final Session session)
    {
        events.add(created(session));
    }

    @Override
    public void sessionDestroyed(final Session session)
    {
        events.add(destroyed(session));
    }

    @Override
    public void close()
    {
        ServerSessionEventDispatcher.removeListener(this);
    }
}
