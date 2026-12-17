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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Keeps the federation state of the rooms of one group chat service in the memory of this server.
 *
 * The store itself is safe for use by several threads; the state of a room is used while holding the room's lock.
 *
 * @author Matthew Vivian
 */
final class InMemoryFMUCStateStore implements FMUCStateStore
{
    private final ConcurrentMap<JID, FMUCState> states = new ConcurrentHashMap<>();

    @Nullable
    @Override
    public FMUCState get(@Nonnull final JID room) {
        return states.get(room.asBareJID());
    }

    @Nonnull
    @Override
    public FMUCState getOrCreate(@Nonnull final JID room) {
        return states.computeIfAbsent(room.asBareJID(), address -> new FMUCState());
    }

    @Nullable
    @Override
    public FMUCState remove(@Nonnull final JID room) {
        return states.remove(room.asBareJID());
    }

    @Nonnull
    @Override
    public Set<JID> rooms() {
        return Set.copyOf(states.keySet());
    }
}
