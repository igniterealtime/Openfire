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

import org.jivesoftware.util.SystemProperty;

import javax.annotation.Nonnull;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.function.Supplier;

/**
 * The durations and limits that govern the federations of a room.
 *
 * @param joinTimeout how long a joining node waits without progress for the answer to a join request: the time is
 * counted from the last stanza of the answer to arrive, or from the last sign that repair traffic moves on the link.
 * See FMUCLinkSupervisor.
 * @param retryInitial the interval after which a failed join is first tried again.
 * @param retryMax the longest interval between two attempts to join.
 * @param confirmDelay how long after sending a stanza a probe is sent to confirm that it arrived.
 * @param probeInterval how long nothing may be received from the peer before a probe is sent.
 * @param probeTimeout how long a probe may go unanswered, without any other progress on the link, before the link is
 * regarded as failed.
 * @param linkTimeout how long the occupants of a peer stay listed after a failure or an end notice.
 * @param resumptionHold how long, at most, the join timeout, the probe timeout and the link timeout are held while the
 * outgoing server-to-server session to the peer's server is detached and Stream Management can still resume it (R90);
 * zero, the default, holds nothing. See FMUCLinkSupervisor.
 * @author Matthew Vivian
 */
record FMUCSettings(Duration joinTimeout, Duration retryInitial, Duration retryMax, Duration confirmDelay, Duration probeInterval, Duration probeTimeout, Duration linkTimeout, Duration resumptionHold)
{
    // The server-wide values of the settings. Each takes effect between MIN_DURATION and MAX_DURATION (from zero for
    // the resumption hold), as withinBounds() applies; a value outside is taken as the nearest bound. The bounds are not
    // declared on the properties, since a property returns its default, not the nearest bound, for a value outside them.

    /**
     * How long a joining room waits, without any progress of the answer, for a complete answer to a join request.
     */
    static final SystemProperty<Duration> JOIN_TIMEOUT = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.join.timeout")
        .setDynamic(true)
        .setDefaultValue(Duration.ofSeconds(30))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * The interval after which a joining room first tries again to join.
     */
    static final SystemProperty<Duration> RETRY_INITIAL = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.retry.initial")
        .setDynamic(true)
        .setDefaultValue(Duration.ofSeconds(5))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * The longest interval between two attempts to join.
     */
    static final SystemProperty<Duration> RETRY_MAX = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.retry.max")
        .setDynamic(true)
        .setDefaultValue(Duration.ofMinutes(1))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * How long after sending a stanza to a federated room the link is probed.
     */
    static final SystemProperty<Duration> CONFIRM_DELAY = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.link.confirm-delay")
        .setDynamic(true)
        .setDefaultValue(Duration.ofSeconds(5))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * How long nothing may be received from a federated room before the link is probed.
     */
    static final SystemProperty<Duration> PROBE_INTERVAL = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.link.probe-interval")
        .setDynamic(true)
        .setDefaultValue(Duration.ofMinutes(5))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * How long a probe may go unanswered, without any other progress on the link, before the link is regarded as failed.
     */
    static final SystemProperty<Duration> PROBE_TIMEOUT = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.link.probe-timeout")
        .setDynamic(true)
        .setDefaultValue(Duration.ofSeconds(30))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * How long the occupants of a federated room stay listed after a failure or an end notice.
     */
    static final SystemProperty<Duration> LINK_TIMEOUT = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.link.timeout")
        .setDynamic(true)
        .setDefaultValue(Duration.ofSeconds(10))
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * How long, at most, the join timeout, the probe timeout and the link timeout of a federation are held while the
     * outgoing server-to-server session to the peer's server is detached and Stream Management can still resume it
     * (R90). Zero, the default, holds nothing, so that a peer that stopped or crashed is found out as quickly as
     * without Stream Management.
     */
    static final SystemProperty<Duration> RESUMPTION_HOLD = SystemProperty.Builder.ofType(Duration.class)
        .setKey("xmpp.muc.room.fmuc.link.resumption-hold")
        .setDynamic(true)
        .setDefaultValue(Duration.ZERO)
        .setMinValue(Duration.ZERO)
        .setChronoUnit(ChronoUnit.SECONDS)
        .build();

    /**
     * Creates settings that hold nothing while a session can be resumed.
     */
    FMUCSettings(Duration joinTimeout, Duration retryInitial, Duration retryMax, Duration confirmDelay, Duration probeInterval, Duration probeTimeout, Duration linkTimeout) {
        this(joinTimeout, retryInitial, retryMax, confirmDelay, probeInterval, probeTimeout, linkTimeout, Duration.ZERO);
    }

    /**
     * Returns the default settings.
     *
     * @return the default settings.
     */
    static FMUCSettings defaults() {
        return new FMUCSettings(
            Duration.ofSeconds(30),
            Duration.ofSeconds(5),
            Duration.ofMinutes(1),
            Duration.ofSeconds(5),
            Duration.ofMinutes(5),
            Duration.ofSeconds(30),
            Duration.ofSeconds(10),
            Duration.ZERO
        );
    }

    /**
     * Returns these settings with another resumption hold.
     *
     * @param hold the resumption hold, or null for its default.
     * @return the settings.
     */
    FMUCSettings withResumptionHold(Duration hold) {
        return new FMUCSettings(joinTimeout, retryInitial, retryMax, confirmDelay, probeInterval, probeTimeout, linkTimeout, hold);
    }

    /**
     * Returns the settings as the system properties of the server set them, kept within bounds (see
     * {@link #withinBounds()}).
     *
     * @return the settings in effect.
     */
    static FMUCSettings fromProperties() {
        return serverWide().withinBounds();
    }

    /**
     * Returns the settings as the system properties of the server set them, not yet kept within bounds, so that a
     * group chat service's defaults and its overrides for a peer can replace any of them before the bounds apply (R86).
     *
     * @return the server-wide settings.
     */
    static FMUCSettings serverWide() {
        return new FMUCSettings(
            FMUCSettings.JOIN_TIMEOUT.getValue(),
            FMUCSettings.RETRY_INITIAL.getValue(),
            FMUCSettings.RETRY_MAX.getValue(),
            FMUCSettings.CONFIRM_DELAY.getValue(),
            FMUCSettings.PROBE_INTERVAL.getValue(),
            FMUCSettings.PROBE_TIMEOUT.getValue(),
            FMUCSettings.LINK_TIMEOUT.getValue(),
            FMUCSettings.RESUMPTION_HOLD.getValue()
        );
    }

    /**
     * Where the settings that govern the federations with a peer server come from (R86): a group chat service gives
     * each peer its own override, else the service's default, else the server-wide value.
     */
    @FunctionalInterface
    interface Source
    {
        /**
         * Returns the settings that govern the federations with the rooms of a peer's group chat service.
         *
         * @param peerDomain the domain of the peer room's group chat service.
         * @return the settings, within bounds.
         */
        @Nonnull
        FMUCSettings forPeer(@Nonnull String peerDomain);

        /**
         * Returns whether a room carries out a kick that a federated room of a peer announced for one of the room's
         * own occupants (R87): the room's own setting, else the override for the peer, else the service's default.
         *
         * @param roomName the name of the room that received the kick.
         * @param peerDomain the domain of the group chat service of the room that announced it.
         * @return true when the kick is carried out; this source answers true, the default.
         */
        default boolean carriesOutRemoteKicks(@Nonnull String roomName, @Nonnull String peerDomain) {
            return true;
        }

        /**
         * Returns a source that gives every peer the same settings.
         *
         * @param settings the settings for every peer.
         * @return the source.
         */
        @Nonnull
        static Source same(@Nonnull final Supplier<FMUCSettings> settings) {
            return peerDomain -> settings.get();
        }
    }

    /**
     * The shortest duration that any setting takes. Deadlines are acted on once a second, so nothing shorter has an
     * effect, and a zero or negative value would make a node retry or fail on every tick.
     */
    static final Duration MIN_DURATION = Duration.ofSeconds(1);

    /**
     * The longest duration that any setting takes: long enough for any link, and short enough that adding it to the
     * current time can never overflow.
     */
    static final Duration MAX_DURATION = Duration.ofDays(1);

    /**
     * Returns these settings with every duration between {@link #MIN_DURATION} and {@link #MAX_DURATION}, except the
     * resumption hold, which may be zero (no hold) and is between zero and {@link #MAX_DURATION}; and the maximum retry
     * interval no shorter than the initial one. A missing duration takes its default.
     *
     * @return the settings within bounds.
     */
    FMUCSettings withinBounds() {
        final FMUCSettings d = defaults();
        final Duration initial = bound(retryInitial, d.retryInitial);
        final Duration max = bound(retryMax, d.retryMax);
        return new FMUCSettings(
            bound(joinTimeout, d.joinTimeout),
            initial,
            max.compareTo(initial) < 0 ? initial : max,
            bound(confirmDelay, d.confirmDelay),
            bound(probeInterval, d.probeInterval),
            bound(probeTimeout, d.probeTimeout),
            bound(linkTimeout, d.linkTimeout),
            bound(resumptionHold, d.resumptionHold, Duration.ZERO)
        );
    }

    private static Duration bound(final Duration value, final Duration defaultValue) {
        return bound(value, defaultValue, MIN_DURATION);
    }

    private static Duration bound(final Duration value, final Duration defaultValue, final Duration min) {
        if (value == null) {
            return defaultValue;
        }
        if (value.compareTo(min) < 0) {
            return min;
        }
        return value.compareTo(MAX_DURATION) > 0 ? MAX_DURATION : value;
    }
}
