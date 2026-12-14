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

import org.xmpp.packet.JID;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.Set;

/**
 * Where the coordinator of a group chat service keeps the federation state of the service's rooms, by room address.
 *
 * The state is kept apart from the room object, so that every copy of a room (a clustered room cache hands out a copy
 * built by MUCRoom.readExternal for each read) finds the same state. A store that a later change shares between
 * cluster nodes can replace the in-memory one without changing the rules that use the state.
 *
 * A room has state only while FMUC is switched on for the server and for the room; the coordinator removes it when the
 * room is destroyed, or removed from memory, or FMUC is switched off for it (R1).
 *
 * @author Matthew Vivian
 */
interface FMUCStateStore
{
    /**
     * Returns the federation state of a room.
     *
     * @param room the address of the room (its bare address is used).
     * @return the state, or null when the room has none.
     */
    @Nullable
    FMUCState get(@Nonnull JID room);

    /**
     * Returns the federation state of a room, creating empty state for it when it has none.
     *
     * @param room the address of the room (its bare address is used).
     * @return the state.
     */
    @Nonnull
    FMUCState getOrCreate(@Nonnull JID room);

    /**
     * Forgets the federation state of a room.
     *
     * @param room the address of the room (its bare address is used).
     * @return the state that was removed, or null when the room had none.
     */
    @Nullable
    FMUCState remove(@Nonnull JID room);

    /**
     * Returns the rooms that have federation state.
     *
     * @return the bare addresses of the rooms, as they are when this is invoked.
     */
    @Nonnull
    Set<JID> rooms();
}
