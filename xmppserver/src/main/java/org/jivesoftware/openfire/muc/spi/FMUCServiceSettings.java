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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The FMUC settings of one group chat service (R85, R86): its defaults for the timing settings, its overrides of them
 * for each peer server, and the presence extensions it leaves out of what it relays.
 *
 * Each timing setting that governs the federations with a peer is resolved as the override for that peer, else the
 * service's default, else the server-wide system property. An override is kept for a domain: it applies to the
 * group chat service of that domain and to those of its subdomains, so that an override for a server's domain covers
 * its group chat services, and one for a group chat service's own domain wins over the one for its server. With
 * nothing set, the server-wide settings apply, as they did before these settings existed.
 *
 * Everything is stored as properties of the group chat service, so no table or column is added: a service default as
 * {@code fmuc.timing.<setting>}, in whole seconds, and the overrides for a peer as one property
 * {@code fmuc.peer.<domain>} that lists them as {@code <setting>=<seconds>} separated by commas. A setting is named as
 * its system property is, without the prefix {@code xmpp.muc.room.fmuc.}. The settings are read each time a room needs
 * them, so a change takes effect at once.
 *
 * Used by the group chat service's FMUC settings page of the admin console.
 *
 * @author Matthew Vivian
 */
public final class FMUCServiceSettings
{
    private static final Logger Log = LoggerFactory.getLogger(FMUCServiceSettings.class);

    /**
     * The start of the name of the service property that holds a service default; the setting's name follows.
     */
    static final String TIMING_PREFIX = "fmuc.timing.";

    /**
     * The start of the name of the service property that holds the overrides for a peer; the peer's domain follows.
     */
    static final String PEER_PREFIX = "fmuc.peer.";

    /**
     * The longest name that a service property can have.
     */
    private static final int MAX_PROPERTY_NAME_LENGTH = 100;

    /**
     * The longest peer domain for which overrides can be kept: the name of the service property that holds them must
     * fit.
     */
    public static final int MAX_PEER_DOMAIN_LENGTH = MAX_PROPERTY_NAME_LENGTH - PEER_PREFIX.length();

    /**
     * The most peers for which one service keeps overrides. Each is a service property, which every node loads with the
     * service.
     */
    public static final int MAX_PEERS = 200;

    /**
     * The longest list of presence extensions that a service leaves out of what it relays (R85).
     */
    public static final int MAX_STRIPPED_PRESENCE_EXTENSIONS_LENGTH = 2000;

    /**
     * The shortest duration a setting can be given, in seconds: deadlines are acted on once a second.
     */
    public static final long MIN_SECONDS = FMUCSettings.MIN_DURATION.toSeconds();

    /**
     * The longest duration a setting can be given, in seconds.
     */
    public static final long MAX_SECONDS = FMUCSettings.MAX_DURATION.toSeconds();

    private static final String SYSTEM_PROPERTY_PREFIX = "xmpp.muc.room.fmuc.";

    /**
     * An entry of the list of presence extensions that names an element: {@code {namespace}name}.
     */
    private static final Pattern NAMED_ELEMENT = Pattern.compile("\\{([^{}\\s,]+)}([A-Za-z_][A-Za-z0-9_.\\-]*)");

    /**
     * An entry of the list of presence extensions that names a namespace.
     */
    private static final Pattern NAMESPACE = Pattern.compile("[^{}\\s,]+");

    /**
     * The timing settings that a group chat service can set for itself and for each peer server.
     */
    public enum Timing
    {
        JOIN_TIMEOUT(FMUCHandler.JOIN_TIMEOUT),
        RETRY_INITIAL(FMUCHandler.RETRY_INITIAL),
        RETRY_MAX(FMUCHandler.RETRY_MAX),
        CONFIRM_DELAY(FMUCHandler.CONFIRM_DELAY),
        PROBE_INTERVAL(FMUCHandler.PROBE_INTERVAL),
        PROBE_TIMEOUT(FMUCHandler.PROBE_TIMEOUT),
        LINK_TIMEOUT(FMUCHandler.LINK_TIMEOUT);

        private final SystemProperty<Duration> property;

        Timing(final SystemProperty<Duration> property) {
            this.property = property;
        }

        /**
         * Returns the name of the setting: that of its system property without the prefix {@code xmpp.muc.room.fmuc.},
         * such as {@code link.probe-timeout}.
         *
         * @return the name.
         */
        @Nonnull
        public String getKey() {
            return property.getKey().substring(SYSTEM_PROPERTY_PREFIX.length());
        }

        /**
         * Returns the server-wide value of the setting: its system property.
         *
         * @return the server-wide value.
         */
        @Nonnull
        public Duration getServerWideValue() {
            return property.getValue();
        }

        @Nullable
        private static Timing ofKey(@Nonnull final String key) {
            for (final Timing timing : values()) {
                if (timing.getKey().equals(key)) {
                    return timing;
                }
            }
            return null;
        }

        @Nullable
        private Duration of(@Nonnull final FMUCSettings s) {
            return switch (this) {
                case JOIN_TIMEOUT -> s.joinTimeout();
                case RETRY_INITIAL -> s.retryInitial();
                case RETRY_MAX -> s.retryMax();
                case CONFIRM_DELAY -> s.confirmDelay();
                case PROBE_INTERVAL -> s.probeInterval();
                case PROBE_TIMEOUT -> s.probeTimeout();
                case LINK_TIMEOUT -> s.linkTimeout();
            };
        }
    }

    /**
     * Where the properties of the service are kept.
     */
    interface Store
    {
        @Nullable
        String get(@Nonnull String name);

        void set(@Nonnull String name, @Nonnull String value);

        void delete(@Nonnull String name);

        @Nonnull
        Collection<String> names();
    }

    private final Store store;
    private final Supplier<FMUCSettings> serverWide;

    /**
     * Creates the settings of a service over a store of its properties.
     *
     * @param store the properties of the service.
     * @param serverWide the server-wide settings, not yet kept within bounds.
     */
    FMUCServiceSettings(@Nonnull final Store store, @Nonnull final Supplier<FMUCSettings> serverWide) {
        this.store = store;
        this.serverWide = serverWide;
    }

    /**
     * Returns the FMUC settings of a group chat service.
     *
     * @param serviceName the name of the service (its subdomain).
     * @return the settings, which read and write the properties of the service.
     */
    @Nonnull
    public static FMUCServiceSettings of(@Nonnull final String serviceName) {
        return new FMUCServiceSettings(new Store()
        {
            @Override
            public String get(@Nonnull final String name) {
                return MUCPersistenceManager.getProperty(serviceName, name);
            }

            @Override
            public void set(@Nonnull final String name, @Nonnull final String value) {
                MUCPersistenceManager.setProperty(serviceName, name, value);
            }

            @Override
            public void delete(@Nonnull final String name) {
                MUCPersistenceManager.deleteProperty(serviceName, name);
            }

            @Nonnull
            @Override
            public Collection<String> names() {
                return MUCPersistenceManager.getPropertyNames(serviceName);
            }
        }, FMUCSettings::serverWide);
    }

    // ================================================================================================================
    // Resolution
    // ================================================================================================================

    /**
     * Returns the settings that govern the federations with the rooms of a peer's group chat service: for each
     * setting, the override for the peer's domain or the nearest of its parent domains that has one, else the
     * service's default, else the server-wide value; then kept within bounds, as server-wide values are.
     *
     * @param peerDomain the domain of the peer room's group chat service.
     * @return the settings.
     */
    @Nonnull
    FMUCSettings forPeer(@Nonnull final String peerDomain) {
        final FMUCSettings server = serverWide.get();
        final Map<Timing, Duration> peer = overridesApplyingTo(peerDomain);
        final EnumMap<Timing, Duration> resolved = new EnumMap<>(Timing.class);
        for (final Timing timing : Timing.values()) {
            Duration value = peer.get(timing);
            if (value == null) {
                value = parseSeconds(store.get(TIMING_PREFIX + timing.getKey()));
            }
            resolved.put(timing, value != null ? value : timing.of(server));
        }
        return new FMUCSettings(
            resolved.get(Timing.JOIN_TIMEOUT),
            resolved.get(Timing.RETRY_INITIAL),
            resolved.get(Timing.RETRY_MAX),
            resolved.get(Timing.CONFIRM_DELAY),
            resolved.get(Timing.PROBE_INTERVAL),
            resolved.get(Timing.PROBE_TIMEOUT),
            resolved.get(Timing.LINK_TIMEOUT)
        ).withinBounds();
    }

    /**
     * Returns the overrides that apply to a peer's domain: those kept for the domain itself, else for the nearest of
     * its parent domains that has any.
     */
    @Nonnull
    private Map<Timing, Duration> overridesApplyingTo(@Nonnull final String peerDomain) {
        String domain = peerDomain.toLowerCase(Locale.ROOT);
        while (!domain.isEmpty()) {
            final String value = store.get(PEER_PREFIX + domain);
            if (value != null) {
                return parseOverrides(domain, value);
            }
            final int dot = domain.indexOf('.');
            domain = dot < 0 ? "" : domain.substring(dot + 1);
        }
        return Map.of();
    }

    // ================================================================================================================
    // Reading and writing, for the admin console
    // ================================================================================================================

    /**
     * Returns the service's defaults: the timing settings that the service sets for every peer.
     *
     * @return the defaults that are set; a setting that is not set takes its server-wide value.
     */
    @Nonnull
    public Map<Timing, Duration> getServiceDefaults() {
        final EnumMap<Timing, Duration> defaults = new EnumMap<>(Timing.class);
        for (final Timing timing : Timing.values()) {
            final Duration value = parseSeconds(store.get(TIMING_PREFIX + timing.getKey()));
            if (value != null) {
                defaults.put(timing, value);
            }
        }
        return Collections.unmodifiableMap(defaults);
    }

    /**
     * Replaces the service's defaults. A setting that is absent from the map is cleared, so that it takes its
     * server-wide value.
     *
     * @param defaults the defaults, each a whole number of seconds from {@link #MIN_SECONDS} to {@link #MAX_SECONDS}.
     * @throws IllegalArgumentException when a duration is out of bounds or not a whole number of seconds.
     */
    public void setServiceDefaults(@Nonnull final Map<Timing, Duration> defaults) {
        defaults.values().forEach(FMUCServiceSettings::checkDuration);
        for (final Timing timing : Timing.values()) {
            final String name = TIMING_PREFIX + timing.getKey();
            final Duration value = defaults.get(timing);
            if (value != null) {
                final String seconds = String.valueOf(value.toSeconds());
                if (!seconds.equals(store.get(name))) {
                    store.set(name, seconds);
                }
            } else if (store.get(name) != null) {
                store.delete(name);
            }
        }
    }

    /**
     * Returns the overrides of the service for each peer.
     *
     * @return the overrides, by peer domain, in the order of the domains.
     */
    @Nonnull
    public SortedMap<String, Map<Timing, Duration>> getPeerOverrides() {
        final SortedMap<String, Map<Timing, Duration>> overrides = new TreeMap<>();
        for (final String name : store.names()) {
            if (name.startsWith(PEER_PREFIX)) {
                final String domain = name.substring(PEER_PREFIX.length());
                final String value = store.get(name);
                if (value != null) {
                    overrides.put(domain, parseOverrides(domain, value));
                }
            }
        }
        return Collections.unmodifiableSortedMap(overrides);
    }

    /**
     * Sets the overrides for a peer, replacing any it had. An empty map removes the peer's overrides.
     *
     * @param peerDomain the domain of the peer, as {@link #normalisePeerDomain(String)} returns it.
     * @param overrides the overrides, each a whole number of seconds from {@link #MIN_SECONDS} to {@link #MAX_SECONDS}.
     * @throws IllegalArgumentException when the domain cannot be stored, a duration is out of bounds, or the service
     * already has overrides for {@link #MAX_PEERS} other peers.
     */
    public void setPeerOverride(@Nonnull final String peerDomain, @Nonnull final Map<Timing, Duration> overrides) {
        final String domain = normalisePeerDomain(peerDomain);
        if (domain == null || !domain.equals(peerDomain)) {
            throw new IllegalArgumentException("Not a domain for which overrides can be kept: " + peerDomain);
        }
        if (overrides.isEmpty()) {
            removePeerOverride(domain);
            return;
        }
        overrides.values().forEach(FMUCServiceSettings::checkDuration);
        final String name = PEER_PREFIX + domain;
        if (store.get(name) == null && store.names().stream().filter(n -> n.startsWith(PEER_PREFIX)).count() >= MAX_PEERS) {
            throw new IllegalArgumentException("The service already has overrides for " + MAX_PEERS + " peers.");
        }
        final StringBuilder value = new StringBuilder();
        for (final Timing timing : Timing.values()) {
            final Duration duration = overrides.get(timing);
            if (duration != null) {
                if (value.length() > 0) {
                    value.append(',');
                }
                value.append(timing.getKey()).append('=').append(duration.toSeconds());
            }
        }
        store.set(name, value.toString());
    }

    /**
     * Removes the overrides for a peer, if it has any.
     *
     * @param peerDomain the domain of the peer.
     */
    public void removePeerOverride(@Nonnull final String peerDomain) {
        final String name = PEER_PREFIX + peerDomain;
        if (store.get(name) != null) {
            store.delete(name);
        }
    }

    /**
     * Returns the list of presence extensions that the service's rooms leave out of the presence they relay to a peer
     * (R85).
     *
     * @return the list, or an empty string when nothing is left out.
     */
    @Nonnull
    public String getStrippedPresenceExtensions() {
        final String value = store.get(FMUCStanzas.STRIPPED_PRESENCE_EXTENSIONS_PROPERTY);
        return value == null ? "" : value;
    }

    /**
     * Sets the list of presence extensions that the service's rooms leave out of the presence they relay to a peer
     * (R85). An empty list removes the property, so that nothing is left out.
     *
     * @param list the list, which {@link #isValidStrippedPresenceExtensions(String)} accepts.
     * @throws IllegalArgumentException when the list is not valid.
     */
    public void setStrippedPresenceExtensions(@Nonnull final String list) {
        if (!isValidStrippedPresenceExtensions(list)) {
            throw new IllegalArgumentException("Not a valid list of presence extensions.");
        }
        final String normalised = String.join(",", entries(list));
        final String name = FMUCStanzas.STRIPPED_PRESENCE_EXTENSIONS_PROPERTY;
        if (normalised.isEmpty()) {
            if (store.get(name) != null) {
                store.delete(name);
            }
        } else if (!normalised.equals(store.get(name))) {
            store.set(name, normalised);
        }
    }

    // ================================================================================================================
    // Validation
    // ================================================================================================================

    /**
     * Returns a peer domain in the form in which overrides are kept for it (lower case, as XMPP prepares a domain), or
     * null when it is not a domain or is longer than {@link #MAX_PEER_DOMAIN_LENGTH}.
     *
     * @param input the domain, as an administrator entered it.
     * @return the domain, or null.
     */
    @Nullable
    public static String normalisePeerDomain(@Nullable final String input) {
        if (input == null) {
            return null;
        }
        final String trimmed = input.trim();
        if (trimmed.isEmpty() || trimmed.contains("@") || trimmed.contains("/") || trimmed.chars().anyMatch(Character::isWhitespace)
            || trimmed.startsWith(".") || trimmed.endsWith(".") || trimmed.contains("..")) {
            return null;
        }
        final String domain;
        try {
            domain = JID.domainprep(trimmed);
        } catch (final IllegalArgumentException e) {
            return null;
        }
        return domain == null || domain.isEmpty() || domain.length() > MAX_PEER_DOMAIN_LENGTH ? null : domain;
    }

    /**
     * Returns whether a list of presence extensions can be stored (R85): entries separated by commas, each the namespace
     * of an extension or {@code {namespace}name}, none of them the namespace of the room's own elements or of the
     * federation (which are never removed), and no longer than {@link #MAX_STRIPPED_PRESENCE_EXTENSIONS_LENGTH}. An
     * empty list is valid.
     *
     * @param list the list, as an administrator entered it.
     * @return whether it can be stored.
     */
    public static boolean isValidStrippedPresenceExtensions(@Nullable final String list) {
        if (list == null) {
            return false;
        }
        if (list.length() > MAX_STRIPPED_PRESENCE_EXTENSIONS_LENGTH) {
            return false;
        }
        for (final String entry : entries(list)) {
            final String namespace;
            final Matcher named = NAMED_ELEMENT.matcher(entry);
            if (named.matches()) {
                namespace = named.group(1);
            } else if (NAMESPACE.matcher(entry).matches()) {
                namespace = entry;
            } else {
                return false;
            }
            if (FMUCStanzas.NEVER_STRIPPED.contains(namespace)) {
                return false;
            }
        }
        return true;
    }

    @Nonnull
    private static List<String> entries(@Nonnull final String list) {
        return Arrays.stream(list.split(",")).map(String::trim).filter(entry -> !entry.isEmpty()).toList();
    }

    private static void checkDuration(@Nullable final Duration duration) {
        if (duration == null || duration.getNano() != 0 || duration.toSeconds() < MIN_SECONDS || duration.toSeconds() > MAX_SECONDS) {
            throw new IllegalArgumentException("A duration must be a whole number of seconds from " + MIN_SECONDS + " to " + MAX_SECONDS + ": " + duration);
        }
    }

    @Nullable
    private static Duration parseSeconds(@Nullable final String value) {
        if (value == null) {
            return null;
        }
        try {
            return Duration.ofSeconds(Long.parseLong(value.trim()));
        } catch (final NumberFormatException e) {
            Log.debug("Ignoring a stored FMUC setting that is not a whole number of seconds: {}", value);
            return null;
        }
    }

    @Nonnull
    private static Map<Timing, Duration> parseOverrides(@Nonnull final String domain, @Nonnull final String value) {
        final EnumMap<Timing, Duration> overrides = new EnumMap<>(Timing.class);
        for (final String entry : entries(value)) {
            final int equals = entry.indexOf('=');
            final Timing timing = equals < 0 ? null : Timing.ofKey(entry.substring(0, equals).trim());
            final Duration duration = timing == null ? null : parseSeconds(entry.substring(equals + 1));
            if (duration == null) {
                Log.debug("Ignoring a stored FMUC override for '{}' that cannot be read: {}", domain, entry);
                continue;
            }
            overrides.put(timing, duration);
        }
        return overrides;
    }
}
