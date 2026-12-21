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

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies how a group chat service decides whether a room carries out a kick that a federated room announced (R87):
 * the room's own setting, else the override for the peer server (its domain or the nearest parent domain with
 * overrides, as for the timing settings of R86), else the service's default, which is on. Each level overrides the
 * one below it in both directions.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomRemoteKickSettingsTest
{
    private static final String ROOM = "harbour";
    private static final String PEER = "conference.south.example";

    private final Map<String, String> stored = new TreeMap<>();

    private FMUCServiceSettings service() {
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
        }, FMUCSettings::defaults);
    }

    @Test
    @Tag("fmuc-R87")
    public void kicksAreCarriedOutWhenNothingIsSet() {
        assertAll(
            () -> assertTrue(service().carriesOutRemoteKicks(ROOM, PEER), "with nothing set, a kick announced by an admitted room is carried out"),
            () -> assertTrue(service().getServiceRemoteKicks(), "the service's default is on"),
            () -> assertTrue(stored.isEmpty(), "reading the settings stores nothing"));
    }

    @Test
    @Tag("fmuc-R87")
    public void serviceDefaultOffAppliesToEveryPeer() {
        // Arrange
        final FMUCServiceSettings service = service();

        // Act
        service.setServiceRemoteKicks(false);

        // Assert
        assertAll(
            () -> assertFalse(service.carriesOutRemoteKicks(ROOM, PEER), "the service's default applies to a peer without an override"),
            () -> assertFalse(service.carriesOutRemoteKicks("other", "elsewhere.example"), "and to every room and peer"),
            () -> assertFalse(service().getServiceRemoteKicks(), "the default is read back as saved"));
    }

    @Test
    @Tag("fmuc-R87")
    public void peerOverrideReplacesTheServiceDefaultInBothDirections() {
        // Arrange
        final FMUCServiceSettings off = service();
        off.setServiceRemoteKicks(false);
        off.setPeerOverride(PEER, Map.of(), true);
        final boolean onDespiteServiceOff = off.carriesOutRemoteKicks(ROOM, PEER);
        stored.clear();
        final FMUCServiceSettings on = service();
        on.setPeerOverride(PEER, Map.of(), false);
        final boolean offDespiteServiceOn = on.carriesOutRemoteKicks(ROOM, PEER);

        // Assert
        assertAll(
            () -> assertTrue(onDespiteServiceOff, "an override on for a peer replaces a service default that is off"),
            () -> assertFalse(offDespiteServiceOn, "an override off for a peer replaces a service default that is on"),
            () -> assertTrue(on.carriesOutRemoteKicks(ROOM, "elsewhere.example"), "another peer keeps the service's default"));
    }

    @Test
    @Tag("fmuc-R87")
    public void peerOverrideForAServerCoversItsGroupChatServicesAndTheNearestDomainWins() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setPeerOverride("south.example", Map.of(), false);
        service.setPeerOverride("rooms.south.example", Map.of(), true);

        // Assert
        assertAll(
            () -> assertFalse(service.carriesOutRemoteKicks(ROOM, PEER), "an override for a server's domain covers its group chat services"),
            () -> assertTrue(service.carriesOutRemoteKicks(ROOM, "rooms.south.example"), "an override for a service's own domain wins over its server's"));
    }

    @Test
    @Tag("fmuc-R87")
    public void timingOverrideForAGroupChatServiceKeepsItsServersKickOverride() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setPeerOverride("south.example", Map.of(), false);
        service.setPeerOverride(PEER, Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(90)));

        // Assert
        assertFalse(service.carriesOutRemoteKicks(ROOM, PEER), "a subdomain override that does not set kicks must keep the kick override of its parent domain");
    }

    @Test
    @Tag("fmuc-R87")
    public void peerOverrideWithOnlyTimingsLeavesKicksToTheServiceDefault() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setServiceRemoteKicks(false);
        service.setPeerOverride(PEER, Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(90)));

        // Assert
        assertAll(
            () -> assertFalse(service.carriesOutRemoteKicks(ROOM, PEER), "a peer whose overrides do not set kicks takes the service's default"),
            () -> assertNull(service.getPeerRemoteKicks().get(PEER), "no kick override is read back for it"),
            () -> assertEquals(Duration.ofSeconds(90), service.forPeer(PEER).probeTimeout(), "its timing override still applies"));
    }

    @Test
    @Tag("fmuc-R87")
    @Tag("fmuc-R86")
    public void kickOverrideAndTimingOverridesOfAPeerAreKeptTogether() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setPeerOverride(PEER, Map.of(FMUCServiceSettings.Timing.PROBE_TIMEOUT, Duration.ofSeconds(90)), false);

        // Act: the timings alone are saved again, as an older caller would.
        service.setPeerOverride(PEER, Map.of(FMUCServiceSettings.Timing.LINK_TIMEOUT, Duration.ofSeconds(40)));

        // Assert
        final FMUCServiceSettings read = service();
        assertAll(
            () -> assertEquals(Map.of(FMUCServiceSettings.Timing.LINK_TIMEOUT, Duration.ofSeconds(40)), read.getPeerOverrides().get(PEER), "the timing overrides are replaced"),
            () -> assertEquals(Boolean.FALSE, read.getPeerRemoteKicks().get(PEER), "the kick override is kept when only the timings are saved"),
            () -> assertFalse(read.carriesOutRemoteKicks(ROOM, PEER), "and applies"));
    }

    @Test
    @Tag("fmuc-R87")
    public void peerOverrideWithOnlyKicksIsKeptAndRemovedWithThePeer() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setPeerOverride(PEER, Map.of(), false);

        // Act
        final Map<String, Boolean> kicksBefore = service.getPeerRemoteKicks();
        final Map<FMUCServiceSettings.Timing, Duration> timingsBefore = service.getPeerOverrides().get(PEER);
        service.removePeerOverride(PEER);

        // Assert
        assertAll(
            () -> assertEquals(Map.of(PEER, false), kicksBefore, "a peer may have a kick override and no timing override"),
            () -> assertEquals(Map.of(), timingsBefore, "such a peer is listed among the peers with overrides, with no timing override"),
            () -> assertTrue(service.getPeerRemoteKicks().isEmpty(), "removing the peer removes its kick override"),
            () -> assertTrue(service.carriesOutRemoteKicks(ROOM, PEER), "and the service's default applies again"));
    }

    @Test
    @Tag("fmuc-R87")
    public void roomSettingReplacesThePeerOverrideAndTheServiceDefaultInBothDirections() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setServiceRemoteKicks(false);
        service.setPeerOverride(PEER, Map.of(), false);
        service.setRoomRemoteKicks(ROOM, true);
        final boolean onDespiteBothOff = service.carriesOutRemoteKicks(ROOM, PEER);
        service.setServiceRemoteKicks(true);
        service.setPeerOverride(PEER, Map.of(), true);
        service.setRoomRemoteKicks(ROOM, false);
        final boolean offDespiteBothOn = service.carriesOutRemoteKicks(ROOM, PEER);

        // Assert
        assertAll(
            () -> assertTrue(onDespiteBothOff, "a room's setting on replaces a peer override and a service default that are off"),
            () -> assertFalse(offDespiteBothOn, "a room's setting off replaces a peer override and a service default that are on"),
            () -> assertTrue(service.carriesOutRemoteKicks("other", PEER), "another room keeps the peer's override"),
            () -> assertEquals(Boolean.FALSE, service.getRoomRemoteKicks(ROOM), "the room's setting is read back as saved"));
    }

    @Test
    @Tag("fmuc-R87")
    public void clearingTheRoomSettingLeavesThePeerAndServiceToDecide() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setPeerOverride(PEER, Map.of(), false);
        service.setRoomRemoteKicks(ROOM, true);

        // Act
        service.setRoomRemoteKicks(ROOM, null);

        // Assert
        assertAll(
            () -> assertNull(service.getRoomRemoteKicks(ROOM), "a cleared room setting is unset"),
            () -> assertFalse(service.carriesOutRemoteKicks(ROOM, PEER), "and the peer's override applies again"),
            () -> assertTrue(stored.keySet().stream().noneMatch(name -> name.contains(ROOM)), "nothing is kept for the room: " + stored.keySet()));
    }

    @Test
    @Tag("fmuc-R87")
    public void serviceDefaultOnIsNotStored() {
        // Arrange
        final FMUCServiceSettings service = service();
        service.setServiceRemoteKicks(false);

        // Act
        service.setServiceRemoteKicks(true);

        // Assert
        assertTrue(stored.isEmpty(), "the default, on, is kept by storing nothing: " + stored);
    }

    @Test
    @Tag("fmuc-R87")
    public void roomNameThatCannotBeStoredIsRefused() {
        final String tooLong = "r".repeat(FMUCServiceSettings.MAX_ROOM_NAME_LENGTH + 1);

        assertThrows(IllegalArgumentException.class, () -> service().setRoomRemoteKicks(tooLong, false),
            "a room whose name does not fit in the name of a service property cannot have a setting of its own");
    }
}
