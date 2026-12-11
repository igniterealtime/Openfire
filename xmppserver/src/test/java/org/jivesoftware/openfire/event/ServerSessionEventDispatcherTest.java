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
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.jivesoftware.openfire.event.RecordingServerSessionEventListener.created;
import static org.jivesoftware.openfire.event.RecordingServerSessionEventListener.destroyed;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * Verifies the rules with which {@link ServerSessionEventDispatcher} dispatches the server session events that Openfire
 * raises: a session is reported as destroyed once, only when it was reported as created, and not as created after it
 * ended. Also verifies that events dispatched by others, such as plugins, are delivered as given.
 *
 * @author Matthew Vivian
 */
public class ServerSessionEventDispatcherTest
{
    /**
     * Verifies that a session that is reported as created and then as ended is reported as destroyed once, also when
     * it is reported as ended again.
     */
    @Test
    public void sessionIsReportedAsDestroyedOnce()
    {
        try (final RecordingServerSessionEventListener events = RecordingServerSessionEventListener.register()) {
            // Setup test fixture.
            final Session session = mock(Session.class);

            // Execute system under test.
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_created);
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_destroyed);
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_destroyed);

            // Verify result.
            assertEquals(List.of(created(session), destroyed(session)), events.events(), "A session must be reported as destroyed exactly once.");
        }
    }

    /**
     * Verifies that a session that was never reported as created is not reported as destroyed, such as a session of
     * which the remote server never authenticated a domain.
     */
    @Test
    public void sessionThatWasNotCreatedIsNotReportedAsDestroyed()
    {
        try (final RecordingServerSessionEventListener events = RecordingServerSessionEventListener.register()) {
            // Setup test fixture.
            final Session session = mock(Session.class);

            // Execute system under test.
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_destroyed);

            // Verify result.
            assertEquals(List.of(), events.events(), "A session that was not reported as created must not be reported as destroyed.");
        }
    }

    /**
     * Verifies that a session that ended before it was reported as created, as when its connection closes while it is
     * being authenticated, is not reported as created after that, as it would never be reported as destroyed.
     */
    @Test
    public void sessionThatEndedIsNotReportedAsCreated()
    {
        try (final RecordingServerSessionEventListener events = RecordingServerSessionEventListener.register()) {
            // Setup test fixture.
            final Session session = mock(Session.class);
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_destroyed);

            // Execute system under test.
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_created);

            // Verify result.
            assertEquals(List.of(), events.events(), "A session that ended must not be reported as created.");
        }
    }

    /**
     * Verifies that a session on which a domain is authenticated again is reported as created again, as it was before
     * these rules, and is still reported as destroyed once.
     */
    @Test
    public void repeatedCreationIsReported()
    {
        try (final RecordingServerSessionEventListener events = RecordingServerSessionEventListener.register()) {
            // Setup test fixture.
            final Session session = mock(Session.class);

            // Execute system under test.
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_created);
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_created);
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_destroyed);

            // Verify result.
            assertEquals(List.of(created(session), created(session), destroyed(session)), events.events(), "Each authentication must be reported as created, and the end of the session as destroyed once.");
        }
    }

    /**
     * Verifies that events dispatched through the public dispatch method, as a plugin can, are delivered as given:
     * none of the rules for Openfire's own events applies to them.
     */
    @Test
    public void eventsDispatchedByOthersAreDeliveredAsGiven()
    {
        try (final RecordingServerSessionEventListener events = RecordingServerSessionEventListener.register()) {
            // Setup test fixture.
            final Session session = mock(Session.class);

            // Execute system under test.
            ServerSessionEventDispatcher.dispatchEvent(session, ServerSessionEventDispatcher.EventType.session_destroyed);
            ServerSessionEventDispatcher.dispatchEvent(session, ServerSessionEventDispatcher.EventType.session_destroyed);
            ServerSessionEventDispatcher.dispatchEvent(session, ServerSessionEventDispatcher.EventType.session_created);

            // Verify result.
            assertEquals(List.of(destroyed(session), destroyed(session), created(session)), events.events(), "Events dispatched through dispatchEvent must be delivered as given.");
        }
    }

    /**
     * Verifies that events dispatched by others for a session do not change which of Openfire's own events for that
     * session are delivered.
     */
    @Test
    public void eventsDispatchedByOthersDoNotAffectOpenfireEvents()
    {
        try (final RecordingServerSessionEventListener events = RecordingServerSessionEventListener.register()) {
            // Setup test fixture.
            final Session session = mock(Session.class);
            ServerSessionEventDispatcher.dispatchEvent(session, ServerSessionEventDispatcher.EventType.session_destroyed);

            // Execute system under test.
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_created);
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_destroyed);

            // Verify result.
            assertEquals(List.of(destroyed(session), created(session), destroyed(session)), events.events(), "An event dispatched by others must not suppress the events that Openfire dispatches.");
        }
    }

    /**
     * Verifies that a listener that throws an exception does not stop the event from being dispatched to the listeners
     * after it.
     */
    @Test
    public void failingListenerDoesNotStopDispatch()
    {
        final ServerSessionEventListener failing = new ServerSessionEventListener() {
            @Override
            public void sessionCreated(final Session session) {
                throw new IllegalStateException("Thrown by a listener in a test.");
            }

            @Override
            public void sessionDestroyed(final Session session) {
                throw new IllegalStateException("Thrown by a listener in a test.");
            }
        };
        ServerSessionEventDispatcher.addListener(failing);
        try (final RecordingServerSessionEventListener events = RecordingServerSessionEventListener.register()) {
            // Setup test fixture.
            final Session session = mock(Session.class);

            // Execute system under test.
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_created);
            ServerSessionEventDispatcher.dispatchLifecycleEvent(session, ServerSessionEventDispatcher.EventType.session_destroyed);

            // Verify result.
            assertEquals(List.of(created(session), destroyed(session)), events.events(), "A listener that throws must not stop other listeners from receiving the events.");
        } finally {
            ServerSessionEventDispatcher.removeListener(failing);
        }
    }
}
