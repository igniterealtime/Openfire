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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the durations of FMUC are kept within bounds, so that a zero, negative or huge setting cannot make a
 * room retry or fail on every tick, or overflow a deadline, and that the first retry is never later than the maximum;
 * and that each setting is resolved for a peer server as the override for that peer, else the group chat service's
 * default, else the server-wide value (R86).
 *
 * @author Matthew Vivian
 */
public class FederatedRoomSettingsTest
{
    @Test
    public void testDurationsAreKeptWithinBounds() {
        // Arrange
        final FMUCSettings raw = new FMUCSettings(Duration.ZERO, Duration.ofSeconds(-5), Duration.ZERO, Duration.ofSeconds(-1),
            Duration.ofSeconds(Long.MAX_VALUE / 2), Duration.ZERO, Duration.ofDays(400));

        // Act
        final FMUCSettings s = raw.withinBounds();

        // Assert
        assertAll(
            () -> assertEquals(FMUCSettings.MIN_DURATION, s.joinTimeout(), "a join timeout of zero is raised to the minimum"),
            () -> assertEquals(FMUCSettings.MIN_DURATION, s.retryInitial(), "a negative initial retry interval is raised to the minimum"),
            () -> assertEquals(FMUCSettings.MIN_DURATION, s.retryMax(), "a maximum retry interval of zero is raised to the minimum"),
            () -> assertEquals(FMUCSettings.MIN_DURATION, s.confirmDelay(), "a negative confirmation delay is raised to the minimum"),
            () -> assertEquals(FMUCSettings.MAX_DURATION, s.probeInterval(), "a huge probe interval is lowered to the maximum, so a deadline cannot overflow"),
            () -> assertEquals(FMUCSettings.MIN_DURATION, s.probeTimeout(), "a probe timeout of zero is raised to the minimum, so a probe is not failed on the next tick"),
            () -> assertEquals(FMUCSettings.MAX_DURATION, s.linkTimeout(), "a link timeout above the maximum is lowered to it"));
    }

    @Test
    public void testMaximumRetryIntervalIsNeverShorterThanTheInitialOne() {
        final FMUCSettings raw = new FMUCSettings(Duration.ofSeconds(30), Duration.ofMinutes(5), Duration.ofSeconds(10), Duration.ofSeconds(5),
            Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofMinutes(2));

        assertEquals(Duration.ofMinutes(5), raw.withinBounds().retryMax(), "a maximum retry interval shorter than the initial one is raised to it");
    }

    @Test
    public void testFirstRetryIsNoLaterThanTheMaximum() {
        // Arrange
        final FMUCSettings s = new FMUCSettings(Duration.ofSeconds(30), Duration.ofMinutes(5), Duration.ofSeconds(10), Duration.ofSeconds(5),
            Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofMinutes(2));
        final FMUCFederation federation = new FMUCFederation(new JID("orchard@rooms.north.example"), FMUCFederation.Role.JOINING);
        final Instant now = Instant.parse("2026-11-28T10:00:00Z");
        federation.joinRequested(now, s);

        // Act
        federation.joinFailed(FMUCCause.REFUSED, now, s);

        // Assert
        assertEquals(now.plus(Duration.ofSeconds(10)), federation.getNextAttempt(), "the first retry is capped at the maximum retry interval (R14)");
    }

    // --- Settings for each group chat service and each peer server (R86) ----------------------------------------------

    /**
     * The server-wide settings of the tests below: none of them is a default, so that a value taken from them is told
     * apart from one taken from the defaults.
     */
    private static final FMUCSettings SERVER_WIDE = new FMUCSettings(Duration.ofSeconds(31), Duration.ofSeconds(6), Duration.ofSeconds(61),
        Duration.ofSeconds(4), Duration.ofSeconds(301), Duration.ofSeconds(29), Duration.ofSeconds(11));

    private final Map<String, String> stored = new TreeMap<>();

    private FMUCServiceSettings service() {
        return service(() -> SERVER_WIDE);
    }

    private FMUCServiceSettings service(final java.util.function.Supplier<FMUCSettings> serverWide) {
        return new FMUCServiceSettings(new FMUCServiceSettings.Store() {
            @Override
            public String get(final String name) {
                return stored.get(name);
            }

            @Override
            public void set(final String name, final String value) {
                stored.put(name, value);
            }

            @Override
            public void delete(final String name) {
                stored.remove(name);
            }

            @Override
            public Collection<String> names() {
                return List.copyOf(stored.keySet());
            }
        }, serverWide);
    }

    @Test
    @Tag("fmuc-R86")
    public void resolvedSettingsAreReusedWhileNothingThatTheyComeFromChanges() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setServiceDefaults(Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(60)));
        service.setPeerOverride("south.example", Map.of(FMUCServiceSettings.Timing.LINK_TIMEOUT, Duration.ofSeconds(120)));

        // Act
        final FMUCSettings first = service.forPeer("conference.south.example");
        final FMUCSettings second = service.forPeer("conference.south.example");

        // Assert
        assertSame(first, second, "settings whose properties did not change must not be resolved again for each stanza");
    }

    @Test
    @Tag("fmuc-R86")
    public void changeToATimingSettingTakesEffectOnTheNextResolution() {
        // Arrange
        final java.util.concurrent.atomic.AtomicReference<FMUCSettings> serverWide = new java.util.concurrent.atomic.AtomicReference<>(SERVER_WIDE);
        final FMUCServiceSettings service = service(serverWide::get);
        final String peer = "conference.south.example";
        final FMUCSettings before = service.forPeer(peer);

        // Act: each level changes in turn, written to the properties directly rather than through the setters.
        stored.put(FMUCServiceSettings.TIMING_PREFIX + FMUCServiceSettings.Timing.PROBE_TIMEOUT.getKey(), "61");
        final FMUCSettings afterServiceDefault = service.forPeer(peer);
        stored.put(FMUCServiceSettings.PEER_PREFIX + "south.example", FMUCServiceSettings.Timing.PROBE_TIMEOUT.getKey() + "=62");
        final FMUCSettings afterParentOverride = service.forPeer(peer);
        stored.put(FMUCServiceSettings.PEER_PREFIX + peer, FMUCServiceSettings.Timing.PROBE_TIMEOUT.getKey() + "=63");
        final FMUCSettings afterOwnOverride = service.forPeer(peer);
        serverWide.set(new FMUCSettings(Duration.ofSeconds(32), SERVER_WIDE.retryInitial(), SERVER_WIDE.retryMax(), SERVER_WIDE.confirmDelay(),
            SERVER_WIDE.probeInterval(), SERVER_WIDE.probeTimeout(), SERVER_WIDE.linkTimeout(), SERVER_WIDE.resumptionHold()));
        final FMUCSettings afterServerWide = service.forPeer(peer);
        stored.remove(FMUCServiceSettings.PEER_PREFIX + peer);
        final FMUCSettings afterOwnOverrideRemoved = service.forPeer(peer);

        // Assert
        assertAll(
            () -> assertEquals(SERVER_WIDE.probeTimeout(), before.probeTimeout(), "scenario: the server-wide value applies at first"),
            () -> assertEquals(Duration.ofSeconds(61), afterServiceDefault.probeTimeout(), "a changed service default must apply to the next resolution"),
            () -> assertEquals(Duration.ofSeconds(62), afterParentOverride.probeTimeout(), "a new override for a parent domain must apply to the next resolution"),
            () -> assertEquals(Duration.ofSeconds(63), afterOwnOverride.probeTimeout(), "a new override for the peer's own domain must apply to the next resolution"),
            () -> assertEquals(Duration.ofSeconds(32), afterServerWide.joinTimeout(), "a changed server-wide value must apply to the next resolution"),
            () -> assertEquals(Duration.ofSeconds(62), afterOwnOverrideRemoved.probeTimeout(), "a removed override must stop applying at the next resolution"));
    }

    @Test
    @Tag("fmuc-R86")
    public void peerOverrideReplacesTheServiceDefault() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setServiceDefaults(Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(60), FMUCServiceSettings.Timing.LINK_TIMEOUT, Duration.ofSeconds(90)));
        service.setPeerOverride("conference.south.example", Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(120)));

        // Act
        final FMUCSettings s = service.forPeer("conference.south.example");

        // Assert
        assertAll(
            () -> assertEquals(Duration.ofSeconds(120), s.probeTimeout(), "the override for the peer must replace the service's default"),
            () -> assertEquals(Duration.ofSeconds(90), s.linkTimeout(), "a setting the peer does not override must come from the service's default"),
            () -> assertEquals(SERVER_WIDE.joinTimeout(), s.joinTimeout(), "a setting neither overrides must keep the server-wide value"));
    }

    @Test
    @Tag("fmuc-R86")
    public void serviceDefaultReplacesTheServerWideValue() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setServiceDefaults(Map.of(FMUCServiceSettings.Timing.JOIN_TIMEOUT, Duration.ofSeconds(90)));

        // Act
        final FMUCSettings s = service.forPeer("conference.anywhere.example");

        // Assert
        assertAll(
            () -> assertEquals(Duration.ofSeconds(90), s.joinTimeout(), "the service's default must replace the server-wide value"),
            () -> assertEquals(SERVER_WIDE.withinBounds().probeInterval(), s.probeInterval(), "a setting the service does not set must keep the server-wide value"));
    }

    @Test
    @Tag("fmuc-R86")
    public void peerWithoutAnOverrideUsesTheServiceDefault() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setServiceDefaults(Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(60)));
        service.setPeerOverride("conference.south.example", Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(120)));

        // Act
        final FMUCSettings s = service.forPeer("conference.north.example");

        // Assert
        assertEquals(Duration.ofSeconds(60), s.probeTimeout(), "a peer with no override of its own must use the service's default, not another peer's override");
    }

    @Test
    @Tag("fmuc-R86")
    public void overrideForAServerDomainAppliesToItsGroupChatServicesUnlessOneHasItsOwn() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setPeerOverride("south.example", Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(120)));
        service.setPeerOverride("rooms.south.example", Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(200)));

        // Act
        final FMUCSettings conference = service.forPeer("conference.south.example");
        final FMUCSettings rooms = service.forPeer("rooms.south.example");
        final FMUCSettings elsewhere = service.forPeer("conference.southern.example");

        // Assert
        assertAll(
            () -> assertEquals(Duration.ofSeconds(120), conference.probeTimeout(), "an override for a server's domain must apply to a group chat service of that server"),
            () -> assertEquals(Duration.ofSeconds(200), rooms.probeTimeout(), "an override for the service's own domain must win over the one for its server"),
            () -> assertEquals(SERVER_WIDE.probeTimeout(), elsewhere.probeTimeout(), "an override must not apply to a domain that only shares a suffix of characters with it"));
    }

    @Test
    @Tag("fmuc-R86")
    public void settingThatASubdomainOverrideLeavesUnsetComesFromTheParentDomain() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setPeerOverride("south.example", Map.of(FMUCServiceSettings.Timing.JOIN_TIMEOUT, Duration.ofSeconds(45)));
        service.setPeerOverride("rooms.south.example", Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(200)));

        // Act
        final FMUCSettings rooms = service.forPeer("rooms.south.example");

        // Assert
        assertAll(
            () -> assertEquals(Duration.ofSeconds(200), rooms.probeTimeout(), "the subdomain's own override must apply"),
            () -> assertEquals(Duration.ofSeconds(45), rooms.joinTimeout(), "a setting that the subdomain does not override must come from its parent domain's override"));
    }

    @Test
    @Tag("fmuc-R86")
    public void withNothingSetTheServerWideSettingsApply() {
        // Act
        final FMUCSettings s = service().forPeer("conference.south.example");

        // Assert
        assertEquals(SERVER_WIDE.withinBounds(), s, "with no service default and no override, the settings must be the server-wide ones, as before");
    }

    @Test
    @Tag("fmuc-R86")
    public void settingsAreStoredAsServicePropertiesAndReadBack() {
        // Arrange
        final FMUCServiceSettings service = service();

        // Act
        service.setServiceDefaults(Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(60)));
        service.setPeerOverride("conference.south.example", Map.of(FMUCServiceSettings.Timing.JOIN_TIMEOUT, Duration.ofSeconds(90), FMUCServiceSettings.Timing.LINK_TIMEOUT, Duration.ofMinutes(2)));

        // Assert
        assertAll(
            () -> assertEquals("60", stored.get("fmuc.timing.link.probe-timeout"), "a service default must be stored in whole seconds, under the key of its system property"),
            () -> assertEquals("join.timeout=90,link.timeout=120", stored.get("fmuc.peer.conference.south.example"), "a peer's overrides must be stored in one property named after the peer's domain"),
            () -> assertEquals(Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(60)), service().getServiceDefaults(), "the service defaults must be read back as they were saved"),
            () -> assertEquals(Map.of("conference.south.example", Map.of(FMUCServiceSettings.Timing.JOIN_TIMEOUT, Duration.ofSeconds(90), FMUCServiceSettings.Timing.LINK_TIMEOUT, Duration.ofMinutes(2))),
                service().getPeerOverrides(), "the peer overrides must be read back as they were saved"));
    }

    // --- The resumption hold (R90) ----------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R90")
    public void resumptionHoldIsOffByDefault() {
        assertAll(
            () -> assertEquals(Duration.ZERO, FMUCSettings.defaults().resumptionHold(), "by default, no deadline is held while a session can be resumed"),
            () -> assertEquals(Duration.ZERO, FMUCSettings.RESUMPTION_HOLD.getDefaultValue(), "the server-wide property must default to no hold"));
    }

    @Test
    @Tag("fmuc-R90")
    public void resumptionHoldOfZeroIsKeptAndOthersAreKeptWithinBounds() {
        // Arrange
        final FMUCSettings defaults = FMUCSettings.defaults();

        // Act
        final FMUCSettings zero = defaults.withResumptionHold(Duration.ZERO).withinBounds();
        final FMUCSettings negative = defaults.withResumptionHold(Duration.ofSeconds(-5)).withinBounds();
        final FMUCSettings huge = defaults.withResumptionHold(Duration.ofDays(400)).withinBounds();
        final FMUCSettings missing = defaults.withResumptionHold(null).withinBounds();

        // Assert
        assertAll(
            () -> assertEquals(Duration.ZERO, zero.resumptionHold(), "a hold of zero, which switches the hold off, must not be raised to the minimum of the other settings"),
            () -> assertEquals(Duration.ZERO, negative.resumptionHold(), "a negative hold must be taken as no hold"),
            () -> assertEquals(FMUCSettings.MAX_DURATION, huge.resumptionHold(), "a hold above the maximum must be lowered to it"),
            () -> assertEquals(Duration.ZERO, missing.resumptionHold(), "a missing hold must take its default, no hold"));
    }

    @Test
    @Tag("fmuc-R86")
    @Tag("fmuc-R90")
    public void resumptionHoldIsResolvedForAPeerAndMayBeOverriddenWithZero() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setServiceDefaults(Map.of(FMUCServiceSettings.Timing.RESUMPTION_HOLD, Duration.ofSeconds(60)));
        service.setPeerOverride("conference.south.example", Map.of(FMUCServiceSettings.Timing.RESUMPTION_HOLD, Duration.ZERO));

        // Act
        final FMUCSettings south = service.forPeer("conference.south.example");
        final FMUCSettings north = service.forPeer("conference.north.example");

        // Assert
        assertAll(
            () -> assertEquals(Duration.ofSeconds(60), north.resumptionHold(), "the service's default hold must apply to a peer without an override"),
            () -> assertEquals(Duration.ZERO, south.resumptionHold(), "an override of zero must switch the hold off for that peer"),
            () -> assertEquals("60", stored.get("fmuc.timing.link.resumption-hold"), "the service default must be stored under the key of its system property"),
            () -> assertEquals("link.resumption-hold=0", stored.get("fmuc.peer.conference.south.example"), "an override of zero must be stored"));
    }

    @Test
    @Tag("fmuc-R86")
    public void onlyTheResumptionHoldMayBeZero() {
        // Arrange
        final FMUCServiceSettings service = service();

        // Act and Assert
        assertAll(
            () -> assertEquals(0L, FMUCServiceSettings.Timing.RESUMPTION_HOLD.getMinSeconds(), "the hold may be set to zero, which switches it off"),
            () -> assertEquals(FMUCServiceSettings.MIN_SECONDS, FMUCServiceSettings.Timing.PROBE_TIMEOUT.getMinSeconds(), "the other settings keep their minimum"),
            () -> assertThrows(IllegalArgumentException.class,
                () -> service.setServiceDefaults(Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ZERO)), "a probe timeout of zero must be refused"));
    }

    @Test
    @Tag("fmuc-R86")
    public void clearingSettingsRemovesTheirProperties() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setServiceDefaults(Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(60)));
        service.setPeerOverride("conference.south.example", Map.of(FMUCServiceSettings.Timing.JOIN_TIMEOUT, Duration.ofSeconds(90)));

        // Act
        service.setServiceDefaults(Map.of());
        service.removePeerOverride("conference.south.example");

        // Assert
        assertEquals(Map.of(), stored, "a service default that is cleared, and a peer override that is removed, must leave no property behind");
    }

    @Test
    @Tag("fmuc-R86")
    public void unreadableStoredValuesAreIgnoredAndStoredValuesKeptWithinBounds() {
        // Arrange
        stored.put("fmuc.timing.join.timeout", "soon");
        stored.put("fmuc.timing.link.probe-interval", "0");
        stored.put("fmuc.peer.conference.south.example", "link.timeout=ninety,link.probe-timeout=999999999,no.such.setting=5");

        // Act
        final FMUCSettings s = service().forPeer("conference.south.example");

        // Assert
        assertAll(
            () -> assertEquals(SERVER_WIDE.joinTimeout(), s.joinTimeout(), "a stored value that is not a number must be ignored"),
            () -> assertEquals(FMUCSettings.MIN_DURATION, s.probeInterval(), "a stored zero must be raised to the minimum, as a server-wide value is"),
            () -> assertEquals(SERVER_WIDE.linkTimeout(), s.linkTimeout(), "an override that is not a number must be ignored"),
            () -> assertEquals(FMUCSettings.MAX_DURATION, s.probeTimeout(), "a huge override must be lowered to the maximum"));
    }

    @Test
    @Tag("fmuc-R86")
    public void peerDomainsAreNormalisedAndThoseThatCannotBeStoredAreRefused() {
        assertAll(
            () -> assertEquals("conference.south.example", FMUCServiceSettings.normalisePeerDomain(" Conference.South.Example "), "a domain must be stored in lower case, without surrounding spaces"),
            () -> assertNull(FMUCServiceSettings.normalisePeerDomain("room@conference.south.example"), "an address with a local part is not a domain"),
            () -> assertNull(FMUCServiceSettings.normalisePeerDomain("conference.south.example/desk"), "an address with a resource is not a domain"),
            () -> assertNull(FMUCServiceSettings.normalisePeerDomain("not a domain"), "a domain cannot hold spaces"),
            () -> assertNull(FMUCServiceSettings.normalisePeerDomain(""), "an empty domain is refused"),
            () -> assertNull(FMUCServiceSettings.normalisePeerDomain("a".repeat(FMUCServiceSettings.MAX_PEER_DOMAIN_LENGTH + 1) + ".example"), "a domain too long for the name of a service property is refused"));
    }

    @Test
    @Tag("fmuc-R85")
    public void listOfPresenceExtensionsIsCheckedBeforeItIsStored() {
        assertAll(
            () -> assertTrue(FMUCServiceSettings.isValidStrippedPresenceExtensions(""), "an empty list removes nothing and is accepted"),
            () -> assertTrue(FMUCServiceSettings.isValidStrippedPresenceExtensions("http://jabber.org/protocol/caps, {vcard-temp:x:update}x"), "namespaces and {namespace}name entries are accepted"),
            () -> assertFalse(FMUCServiceSettings.isValidStrippedPresenceExtensions("{vcard-temp:x:update}"), "an entry with a namespace and no element name is refused"),
            () -> assertFalse(FMUCServiceSettings.isValidStrippedPresenceExtensions("has space"), "a namespace cannot hold spaces"),
            () -> assertFalse(FMUCServiceSettings.isValidStrippedPresenceExtensions("http://jabber.org/protocol/muc#user"), "the room's own elements are never removed, so listing them is refused"),
            () -> assertFalse(FMUCServiceSettings.isValidStrippedPresenceExtensions("urn:x,".repeat(1000)), "a list longer than the limit is refused"));
    }

    @Nested
    public class WiredIntoTheRoom
    {
        private FMUCTestHarness h;

        @BeforeEach
        public void createHarness() throws Exception {
            FMUCTestHarness.startServer();
            h = new FMUCTestHarness();
        }

        @AfterEach
        public void stopServer() {
            FMUCTestHarness.stopServer();
        }

        @Test
        @Tag("fmuc-R86")
        public void joinIsGovernedByTheSettingsOfItsPeer() {
            // Arrange: the room's outbound peer has a join timeout of five seconds; every other peer has the default.
            h.room.outboundPeer = FMUCTestHarness.NORTH;
            h.peerSettings.put(FMUCTestHarness.NORTH.getDomain(), new FMUCSettings(Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofMinutes(1),
                Duration.ofSeconds(5), Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofSeconds(10)));
            h.localJoins("Ada");

            // Act
            h.elapse(Duration.ofSeconds(7));

            // Assert
            assertEquals(FMUCFederation.Phase.WAITING, h.handler.getOutboundFederation().getPhase(),
                "the join must time out after the join timeout set for its peer, not after the server-wide thirty seconds");
        }
    }
}
