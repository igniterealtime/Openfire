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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Instant;
import java.time.format.DateTimeParseException;

/**
 * Where a room's high-water mark is kept across a restart (R64): the latest timestamp that the room received from the
 * room it joins, with the address of that room. A room that kept its history across the restart asks, when it joins
 * again, for the history since that mark (R62), as it would have without the restart.
 *
 * The mark is written when the federation with the outbound peer changes phase and when the service shuts down, never
 * for each stanza, so a crash leaves the mark of the last change of phase: an earlier mark, which asks for more history
 * than needed, and the room recognises what it already holds (R28).
 *
 * @author Matthew Vivian
 */
interface FMUCHighWaterMarkStore
{
    /**
     * A stored mark.
     *
     * @param peer the bare address of the room that the mark was received from.
     * @param mark the latest timestamp received from that room.
     */
    record Stored(@Nonnull JID peer, @Nonnull Instant mark) {}

    /**
     * Returns the mark stored for a room.
     *
     * @param room the address of the room.
     * @return the stored mark, or null when none is stored.
     */
    @Nullable
    Stored load(@Nonnull JID room);

    /**
     * Stores the mark of a room, replacing any that was stored.
     *
     * @param room the address of the room.
     * @param stored the mark and the room it was received from.
     * @return false when the mark could not be written this time, so that it is written again at the next opportunity;
     *         true when it was written, or can never be written for this room.
     */
    boolean save(@Nonnull JID room, @Nonnull Stored stored);

    /**
     * Removes the mark stored for a room, if any.
     *
     * @param room the address of the room.
     */
    void delete(@Nonnull JID room);

    /**
     * A store that keeps nothing, for a handler whose room's service has no coordinator.
     */
    FMUCHighWaterMarkStore NONE = new FMUCHighWaterMarkStore()
    {
        @Override
        public Stored load(@Nonnull final JID room) {
            return null;
        }

        @Override
        public boolean save(@Nonnull final JID room, @Nonnull final Stored stored) {
            return true;
        }

        @Override
        public void delete(@Nonnull final JID room) {
        }
    };

    /**
     * Keeps the marks of the rooms of a group chat service as properties of the service, one for each room, so that no
     * table or column is added to the database.
     */
    final class InServiceProperties implements FMUCHighWaterMarkStore
    {
        private static final Logger Log = LoggerFactory.getLogger(InServiceProperties.class);

        /**
         * The start of the name of the service property that holds the mark of a room; the room's name follows.
         */
        static final String PROPERTY_PREFIX = "fmuc.highwatermark.";

        /**
         * The longest name that a service property can have.
         */
        private static final int MAX_PROPERTY_NAME_LENGTH = 100;

        private final String serviceName;

        /**
         * Creates the store of a service.
         *
         * @param serviceName the name of the service (its subdomain).
         */
        InServiceProperties(@Nonnull final String serviceName) {
            this.serviceName = serviceName;
        }

        @Override
        @Nullable
        public Stored load(@Nonnull final JID room) {
            final String name = propertyName(room);
            if (name == null) {
                return null;
            }
            try {
                return parse(MUCPersistenceManager.getProperty(serviceName, name));
            } catch (final RuntimeException e) {
                Log.warn("(room: '{}'): Unable to read the stored high-water mark. The room asks for all history.", room, e);
                return null;
            }
        }

        @Override
        public boolean save(@Nonnull final JID room, @Nonnull final Stored stored) {
            final String name = propertyName(room);
            if (name == null) {
                Log.debug("(room: '{}'): Not storing the high-water mark: the name of the room is too long for a service property.", room);
                return true;
            }
            try {
                // Exactly this name: a room whose name ends in a dot must not share the mark of the room without it.
                if (!MUCPersistenceManager.setExactProperty(serviceName, name, format(stored))) {
                    Log.warn("(room: '{}'): Unable to store the high-water mark. It is written again at the next opportunity.", room);
                    return false;
                }
                return true;
            } catch (final RuntimeException e) {
                Log.warn("(room: '{}'): Unable to store the high-water mark. After a restart, the room asks for all history again.", room, e);
                return false;
            }
        }

        @Override
        public void delete(@Nonnull final JID room) {
            final String name = propertyName(room);
            if (name == null) {
                return;
            }
            try {
                if (MUCPersistenceManager.getProperty(serviceName, name) == null) {
                    return; // Nothing is written for a room that has no mark.
                }
                // Only this key: another room can have a name that starts with this one.
                if (!MUCPersistenceManager.deleteExactProperty(serviceName, name)) {
                    Log.warn("(room: '{}'): Unable to remove the stored high-water mark. It is kept, and removed at the next opportunity.", room);
                }
            } catch (final RuntimeException e) {
                Log.warn("(room: '{}'): Unable to remove the stored high-water mark.", room, e);
            }
        }

        /**
         * Returns the name of the service property that holds the mark of a room.
         *
         * @param room the address of the room.
         * @return the name, or null when it would be longer than a service property's name can be.
         */
        @Nullable
        static String propertyName(@Nonnull final JID room) {
            final String name = PROPERTY_PREFIX + room.getNode();
            return name.length() > MAX_PROPERTY_NAME_LENGTH ? null : name;
        }

        /**
         * Returns the value of the service property that holds a mark: the bare address of the peer, a space, and the
         * mark in ISO-8601 form.
         *
         * @param stored the mark.
         * @return the value.
         */
        @Nonnull
        static String format(@Nonnull final Stored stored) {
            return stored.peer().toBareJID() + " " + stored.mark();
        }

        /**
         * Reads the value of the service property that holds a mark. A value that cannot be read is taken as no mark,
         * so that the room asks for all history.
         *
         * @param value the value, or null.
         * @return the mark, or null when there is none or the value cannot be read.
         */
        @Nullable
        static Stored parse(@Nullable final String value) {
            if (value == null) {
                return null;
            }
            final int space = value.indexOf(' ');
            if (space <= 0) {
                return null;
            }
            try {
                return new Stored(new JID(value.substring(0, space)).asBareJID(), Instant.parse(value.substring(space + 1).trim()));
            } catch (final IllegalArgumentException | DateTimeParseException e) {
                Log.debug("Ignoring a stored high-water mark that cannot be read: {}", value);
                return null;
            }
        }
    }
}
