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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.util.List;
import java.util.Set;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the warnings about a room whose federation settings keep it from federating (R89), which the room's
 * federation page of the admin console shows and which are logged once for each room when it starts.
 *
 * @author Matthew Vivian
 */
public class FMUCConfigurationCheckTest
{
    @BeforeAll
    public static void startServer() throws Exception {
        FMUCTestHarness.startServer();
    }

    @AfterAll
    public static void stopServer() {
        FMUCTestHarness.stopServer();
    }

    @Test
    @Tag("fmuc-R89")
    public void roomWithFederationOnAndNoPeerCannotFederate() {
        assertAll(
            () -> assertEquals(List.of(FMUCConfigurationCheck.Warning.NO_PEER), FMUCConfigurationCheck.of(true, null, null, null),
                "a room with federation on, no room to join and an unset list of permitted rooms is warned about"),
            () -> assertEquals(List.of(FMUCConfigurationCheck.Warning.NO_PEER), FMUCConfigurationCheck.of(true, null, FMUCMode.MasterMaster, Set.of()),
                "as is one whose list is empty"));
    }

    @Test
    @Tag("fmuc-R89")
    public void roomThatJoinsOrPermitsARoomIsNotWarnedAbout() {
        assertAll(
            () -> assertTrue(FMUCConfigurationCheck.of(true, NORTH, FMUCMode.MasterMaster, null).isEmpty(), "a room that joins another room can federate"),
            () -> assertTrue(FMUCConfigurationCheck.of(true, null, null, Set.of(WEST)).isEmpty(), "a room that permits another room to join it can federate"),
            () -> assertTrue(FMUCConfigurationCheck.of(false, null, null, null).isEmpty(), "a room with federation off and nothing set is an ordinary room"));
    }

    @Test
    @Tag("fmuc-R89")
    @Tag("fmuc-R5")
    public void roomThatJoinsInPrimaryReplicaModeIsWarnedAbout() {
        assertEquals(List.of(FMUCConfigurationCheck.Warning.PRIMARY_REPLICA), FMUCConfigurationCheck.of(true, NORTH, FMUCMode.MasterSlave, null),
            "a room whose outbound mode is primary-replica does not federate, and is warned about");
    }

    @Test
    @Tag("fmuc-R89")
    public void roomWithPeersButFederationOffIsWarnedAbout() {
        assertAll(
            () -> assertEquals(List.of(FMUCConfigurationCheck.Warning.ROOM_SWITCHED_OFF), FMUCConfigurationCheck.of(false, NORTH, FMUCMode.MasterMaster, null),
                "a room with a room to join but federation off is warned about"),
            () -> assertEquals(List.of(FMUCConfigurationCheck.Warning.ROOM_SWITCHED_OFF), FMUCConfigurationCheck.of(false, null, null, Set.of(WEST)),
                "as is one with permitted rooms but federation off"));
    }

    @Test
    @Tag("fmuc-R89")
    public void eachWarningHasAMessageThatSaysWhatToChange() {
        for (final FMUCConfigurationCheck.Warning warning : FMUCConfigurationCheck.Warning.values()) {
            final String text = org.jivesoftware.util.LocaleUtils.getLocalizedString(warning.getKey());
            assertTrue(text != null && !text.isBlank() && !text.startsWith("???"), "the warning " + warning + " has a message in the admin console's bundle: " + text);
        }
    }

    @Test
    @Tag("fmuc-R89")
    public void roomWithNoPeerIsLoggedOnceAtStartUp() {
        // Arrange
        final FMUCTestHarness h = new FMUCTestHarness();
        h.room.federationEnabled = true;
        h.room.outboundPeer = null;
        h.room.permittedNodes = null;

        // Act
        final List<String> atStart = FMUCTestHarness.warningsLoggedDuring(h.handler::applyConfigurationChanges);
        final List<String> later = FMUCTestHarness.warningsLoggedDuring(() -> {
            h.handler.applyConfigurationChanges();
            h.handler.applyConfigurationChanges();
        });

        // Assert
        assertAll(
            () -> assertEquals(1, atStart.stream().filter(line -> line.contains("cannot federate")).count(), "a room that cannot federate is logged when it starts: " + atStart),
            () -> assertTrue(atStart.stream().anyMatch(line -> line.contains("federation settings")), "the line says where to change it: " + atStart),
            () -> assertTrue(later.stream().noneMatch(line -> line.contains("cannot federate")), "and not again while nothing changes: " + later));
    }

    @Test
    @Tag("fmuc-R89")
    public void roomThatJoinsAnotherIsNotLoggedAsUnableToFederate() {
        // Arrange
        final FMUCTestHarness h = new FMUCTestHarness();
        h.room.federationEnabled = true;
        h.room.outboundPeer = new JID("orchard@rooms.north.example");
        h.room.permittedNodes = null;

        // Act
        final List<String> logged = FMUCTestHarness.warningsLoggedDuring(h.handler::applyConfigurationChanges);

        // Assert
        assertTrue(logged.stream().noneMatch(line -> line.contains("cannot federate")), "a room that joins another can federate: " + logged);
    }
}
