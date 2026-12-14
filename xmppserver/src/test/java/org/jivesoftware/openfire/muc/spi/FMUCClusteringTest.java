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

import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.spi.FMUCFederation.Phase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.IQ;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.FMUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.endNotice;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests of rule R81 of the FMUC profile (doc/plans/2026-11-28-fmuc-federated-muc-rework.md): while clustering is
 * enabled or started on this server, every room behaves as R1 describes for FMUC switched off, whatever the
 * server-wide switch and the room's own setting say; a federation that exists when clustering takes effect is ended as
 * R51 describes; a warning naming the reason is logged once each time this takes effect; and when clustering is
 * switched off, the settings apply again. FMUCClusteringConfiguredTest covers the room of a real server, which reads
 * clustering from the cluster manager.
 *
 * The room is configured as a federated room would be, with FMUC on for the server and the room, an outbound peer
 * (NORTH) and a permitted room (WEST), so that only clustering stands between it and a federation.
 *
 * Clustering is observed through the room: the fake room answers {@code isClusteringConfiguredOrStarted()} as the
 * test sets it, as the room of a real server answers from the cluster manager. When clustering starts or stops, the
 * service tells each
 * room's handler through {@link FMUCHandler#applyConfigurationChanges()}, as for any change to the federation
 * settings. A handler also reads the room's answer whenever it acts, so a room whose handler is created while
 * clustering is enabled behaves as if FMUC were off without being told.
 *
 * @author Matthew Vivian
 */
public class FMUCClusteringTest
{
    private static final String CY = "cy@west.example/phone";
    private static final String BEN = "ben@north.example/desk";

    private FMUCTestHarness h;

    @BeforeAll
    public static void startServer() throws Exception {
        FMUCTestHarness.startServer();
    }

    @AfterAll
    public static void stopServer() {
        FMUCTestHarness.stopServer();
    }

    @BeforeEach
    public void configureAFederatedRoom() {
        FMUCTestHarness.setFmucEnabledForServer(true);
        h = new FMUCTestHarness();
        h.room.federationEnabled = true;
        h.room.outboundPeer = NORTH;
        h.room.permittedNodes.add(WEST);
    }

    @AfterEach
    public void switchFmucBackOn() {
        FMUCTestHarness.setFmucEnabledForServer(true);
    }

    private void assertNoFederationAndNothingSent(String why) {
        final FMUCFederation outbound = h.handler.getOutboundFederation();
        assertAll(
            () -> assertTrue(h.sent().isEmpty(), why + ": while clustering is enabled the room sends no stanza: " + describe(h.sent())),
            () -> assertTrue(h.room.events.isEmpty(), why + ": while clustering is enabled nothing changes in the room: " + h.room.events),
            () -> assertTrue(outbound == null || outbound.getPhase() == Phase.NOT_FEDERATED, why + ": while clustering is enabled there is no outbound federation"),
            () -> assertTrue(h.handler.getInboundFederations().stream().allMatch(federation -> federation.getPhase() == Phase.NOT_FEDERATED), why + ": while clustering is enabled there is no inbound federation"),
            () -> assertTrue(outbound == null || (outbound.getNextAttempt() == null && outbound.getLinkDeadline() == null), why + ": while clustering is enabled no deadline is kept, so no timer is needed"));
    }

    private static List<String> aboutClustering(List<String> warnings) {
        return warnings.stream().filter(line -> line.toLowerCase(Locale.ROOT).contains("cluster")).collect(Collectors.toList());
    }

    // --- While clustering is enabled, the room behaves as with FMUC off (R1) ------------------------------------------

    @Test
    @Tag("fmuc-R81")
    @Tag("fmuc-needs-R1")
    public void testLocalJoinSendsNothingWhileClusteringIsStarted() {
        // Arrange
        h.room.clusteringConfiguredOrStarted = true;
        final MUCOccupant ada = h.addLocalOccupant("Ada", "<status>Here</status>");

        // Act
        final Future<?> join = h.handler.join(ada);
        final Future<?> presence = h.handler.propagate(ada.getPresence(), ada);
        h.elapse(Duration.ofMinutes(5));

        // Assert
        assertAll(
            () -> assertTrue(join.isDone(), "while clustering is enabled a join does not wait for anything"),
            () -> assertTrue(presence.isDone(), "while clustering is enabled a presence does not wait for anything"),
            () -> assertNoFederationAndNothingSent("a user joins a room whose outbound peer is set, with FMUC on for the server and the room"));
    }

    @Test
    @Tag("fmuc-R81")
    @Tag("fmuc-needs-R1")
    public void testLocalTrafficSendsNothingWhileClusteringIsStarted() {
        // Arrange
        h.room.clusteringConfiguredOrStarted = true;
        final MUCOccupant ada = h.localJoins("Ada");
        final MUCOccupant bea = h.localJoins("Bea");

        // Act
        h.localSays(ada, "m1", "Hello");
        h.localUpdates(ada, "<show>away</show>");
        h.localSetsSubject(ada, "A subject");
        h.localRenames(bea, "Beatrice");
        h.localLeaves(bea);
        h.elapse(Duration.ofMinutes(30));

        // Assert
        assertNoFederationAndNothingSent("local users talk, change presence, subject and nickname, and leave, and half an hour passes");
    }

    @Test
    @Tag("fmuc-R81")
    @Tag("fmuc-needs-R1")
    public void testJoinRequestFromAPermittedRoomIsIgnoredWhileClusteringIsStarted() {
        // Arrange
        h.room.clusteringConfiguredOrStarted = true;
        h.addLocalOccupant("Ada", "<status>Private</status>");

        // Act
        h.receive(h.joinRequest(WEST, "Cy", CY));
        h.receive(h.joinRequestWithoutMarker(WEST, "Cy", CY));

        // Assert
        assertNoFederationAndNothingSent("a permitted room asks to join: as with FMUC off it is ignored, not refused");
    }

    @Test
    @Tag("fmuc-R81")
    @Tag("fmuc-needs-R1")
    public void testOtherFmucStanzasAreIgnoredWhileClusteringIsStarted() {
        // Arrange
        h.room.clusteringConfiguredOrStarted = true;
        h.addLocalOccupant("Ada", "");

        // Act
        h.receive(h.peerPresence(WEST, "Cy", CY, "<show>away</show>"));
        h.receive(h.peerMessage(WEST, "Cy", CY, "m-1", "Hello", UUID.randomUUID().toString()));
        h.receive(h.peerHistory(WEST, "Cy", CY, "m-0", "Earlier", UUID.randomUUID().toString(), START.minusSeconds(60)));
        h.receive(h.peerSubject(WEST, "Cy", CY, "A subject", h.now()));
        h.receive(endNotice(WEST, "<left/><stop/>"));
        h.receive(endNotice(NORTH, "<left/><stop/>"));
        h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.receive(h.joinSubject(NORTH, "A subject", START.minusSeconds(60)));
        h.handler.probeReceived(WEST);
        h.handler.probeReceived(NORTH);

        // Assert
        assertAll(
            () -> assertNoFederationAndNothingSent("rooms send presences, messages, a subject, end notices and probes"),
            () -> assertEquals(1, h.room.getOccupants().size(), "the room's own user stays, and nobody is added"));
    }

    @Test
    @Tag("fmuc-R81")
    @Tag("fmuc-needs-R1")
    public void testIqRequestWithAnFmucElementIsAnsweredWithServiceUnavailableWhileClusteringIsStarted() {
        // Arrange
        h.room.clusteringConfiguredOrStarted = true;

        // Act
        h.receive("<iq type='get' id='iq-1' from='" + WEST + "/Cy' to='" + ROOM + "/Ada'><vCard xmlns='vcard-temp'/><fmuc xmlns='" + FMUC_NS + "' from='" + CY + "'/></iq>");

        // Assert
        assertEquals(1, h.sent().size(), "while clustering is enabled an IQ request that carries an 'fmuc' element is answered, once: " + describe(h.sent()));
        final Packet answer = h.sent().get(0);
        assertAll(
            () -> assertTrue(answer instanceof IQ && ((IQ) answer).getType() == IQ.Type.error, "the answer is an IQ error: " + describe(h.sent())),
            () -> assertEquals(PacketError.Condition.service_unavailable, answer.getError().getCondition(), "the condition is 'service-unavailable', as with FMUC off"),
            () -> assertEquals("iq-1", answer.getID(), "the answer carries the id of the request"),
            () -> assertTrue(h.room.events.isEmpty(), "nothing changes in the room: " + h.room.events));
    }

    // --- A federation that exists when clustering starts is ended as R51 describes ---------------------------------------

    @Test
    @Tag("fmuc-R81")
    @Tag("fmuc-needs-R51")
    public void testFederationsThatExistWhenClusteringStartsAreEndedAsByAnAdministrator() {
        // Arrange
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.acceptJoinFrom(WEST, "Cy");
        h.forget();

        // Act
        h.room.clusteringConfiguredOrStarted = true;
        h.handler.applyConfigurationChanges();

        // Assert
        final List<Packet> toNorth = h.stanzasTo(NORTH);
        assertAll(
            () -> assertEquals(1, h.endNoticesTo(NORTH).size(), "the joining side tells the room it joins with an end notice: " + describe(toNorth)),
            () -> assertTrue(toNorth.stream().anyMatch(stanza -> stanza instanceof Presence presence && presence.getType() == Presence.Type.unavailable
                    && ada.getNickname().equals(presence.getFrom().getResource())),
                "before its end notice, the joining side sends an unavailable presence for each of its occupants: " + describe(toNorth)),
            () -> assertTrue(!toNorth.isEmpty() && FMUCTestHarness.isEndNotice(toNorth.get(toNorth.size() - 1)), "the end notice comes last: " + describe(toNorth)),
            () -> assertEquals(1, h.endNoticesTo(WEST).size(), "the joined side tells the room that joined it with an end notice: " + describe(h.sentTo(WEST))),
            () -> assertTrue(h.room.nicknamesThrough(NORTH).isEmpty() && h.room.nicknamesThrough(WEST).isEmpty(), "the other sides' occupants are removed, which local occupants see as leaving: " + h.room.events),
            () -> assertEquals(Phase.NOT_FEDERATED, h.handler.getOutboundFederation() == null ? Phase.NOT_FEDERATED : h.handler.getOutboundFederation().getPhase(), "the outbound federation is over"),
            () -> assertTrue(h.handler.getInboundFederations().stream().allMatch(federation -> federation.getPhase() == Phase.NOT_FEDERATED), "every inbound federation is over"));
    }

    @Test
    @Tag("fmuc-R81")
    @Tag("fmuc-needs-R51")
    public void testRoomDoesNotJoinAgainWhileClusteringIsStarted() {
        // Arrange
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.room.clusteringConfiguredOrStarted = true;
        h.handler.applyConfigurationChanges();
        h.forget();

        // Act
        h.elapse(Duration.ofMinutes(30));
        h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-1", "Still there?", UUID.randomUUID().toString()));

        // Assert
        assertNoFederationAndNothingSent("the federation was ended when clustering started, and half an hour passes: a joining room does not retry, as it would after an administrator's stop");
    }

    // --- A warning naming the reason is logged once each time this takes effect ----------------------------------------

    @Test
    @Tag("fmuc-R81")
    public void testWarningNamingClusteringIsLoggedOnceWhenItTakesEffect() {
        // Arrange
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.room.clusteringConfiguredOrStarted = true;

        // Act
        final List<String> whenItTakesEffect = FMUCTestHarness.warningsLoggedDuring(() -> h.handler.applyConfigurationChanges());
        final List<String> whileItApplies = FMUCTestHarness.warningsLoggedDuring(() -> {
            h.handler.applyConfigurationChanges();
            h.localSays(ada, "m1", "Hello");
            h.localJoins("Bea");
            h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-1", "Hello", UUID.randomUUID().toString()));
            h.elapse(Duration.ofMinutes(5));
        });

        // Assert
        assertAll(
            () -> assertEquals(1, aboutClustering(whenItTakesEffect).size(), "when clustering takes effect, one warning naming clustering as the reason is logged: " + whenItTakesEffect),
            () -> assertTrue(aboutClustering(whileItApplies).isEmpty(), "while it goes on applying, the warning is not logged again: " + whileItApplies));
    }

    @Test
    @Tag("fmuc-R81")
    public void testWarningIsLoggedAgainEachTimeClusteringTakesEffectAgain() {
        // Arrange
        h.localJoins("Ada");
        h.room.clusteringConfiguredOrStarted = true;
        final List<String> first = FMUCTestHarness.warningsLoggedDuring(() -> h.handler.applyConfigurationChanges());
        h.room.clusteringConfiguredOrStarted = false;
        h.handler.applyConfigurationChanges();

        // Act
        h.room.clusteringConfiguredOrStarted = true;
        final List<String> second = FMUCTestHarness.warningsLoggedDuring(() -> h.handler.applyConfigurationChanges());

        // Assert
        assertAll(
            () -> assertEquals(1, aboutClustering(first).size(), "the warning is logged when clustering first takes effect: " + first),
            () -> assertEquals(1, aboutClustering(second).size(), "and again, once, when it takes effect again after clustering stopped: " + second));
    }

    // --- What the admin console shows ----------------------------------------------------------------------------------

    /**
     * The Federation page of a room shows the reason in place of the federation's state. The page reads what it shows
     * from the room's handler: {@link FMUCHandler#getFederationStatus()} for the state of each federation, and
     * {@code getUnavailableReason()} for why federation does not run although the settings say it should, or null when
     * nothing stops it.
     */
    @Test
    @Tag("fmuc-R81")
    @Tag("fmuc-R71")
    public void testAdminConsoleIsGivenTheReasonInPlaceOfTheStateWhileClusteringIsStarted() {
        // Arrange
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        final String reasonBefore = h.handler.getUnavailableReason();

        // Act
        h.room.clusteringConfiguredOrStarted = true;
        h.handler.applyConfigurationChanges();
        final String reasonWhileClustered = h.handler.getUnavailableReason();
        final List<FederationStatus> statusWhileClustered = h.handler.getFederationStatus();
        h.room.clusteringConfiguredOrStarted = false;
        h.handler.applyConfigurationChanges();

        // Assert
        assertAll(
            () -> assertNull(reasonBefore, "while nothing stops federation, the page is given no reason"),
            () -> assertTrue(reasonWhileClustered != null && reasonWhileClustered.toLowerCase(Locale.ROOT).contains("cluster"), "while clustering is enabled, the page is given a reason that names clustering: " + reasonWhileClustered),
            () -> assertTrue(statusWhileClustered.isEmpty(), "no federation is shown as under way while clustering is enabled: " + statusWhileClustered.size()),
            () -> assertNull(h.handler.getUnavailableReason(), "when clustering stops, the page is given no reason any more"));
    }

    // --- When clustering stops, the settings apply again --------------------------------------------------------------

    @Test
    @Tag("fmuc-R81")
    @Tag("fmuc-needs-R14")
    public void testRoomJoinsItsOutboundPeerAgainWhenClusteringStops() {
        // Arrange
        h.room.clusteringConfiguredOrStarted = true;
        h.localJoins("Ada");
        assertTrue(h.sent().isEmpty(), "scenario: nothing may be sent while clustering is enabled: " + describe(h.sent()));

        // Act
        h.room.clusteringConfiguredOrStarted = false;
        h.handler.applyConfigurationChanges();

        // Assert
        assertEquals(1, h.joinRequestsTo(NORTH).size(), "when clustering stops the settings apply again: a room with an occupant and an outbound peer joins it: " + describe(h.sent()));
    }

    @Test
    @Tag("fmuc-R81")
    @Tag("fmuc-needs-R3")
    public void testPermittedRoomCanJoinAgainWhenClusteringStops() {
        // Arrange
        h.room.outboundPeer = null;
        h.room.clusteringConfiguredOrStarted = true;
        h.localJoins("Ada");
        h.receive(h.joinRequest(WEST, "Cy", CY));
        assertTrue(h.sent().isEmpty(), "scenario: a join request is ignored while clustering is enabled: " + describe(h.sent()));

        // Act
        h.room.clusteringConfiguredOrStarted = false;
        h.handler.applyConfigurationChanges();
        h.receive(h.joinRequest(WEST, "Cy", CY));

        // Assert
        assertAll(
            () -> assertEquals(Phase.FEDERATED, h.inbound(WEST) == null ? Phase.NOT_FEDERATED : h.inbound(WEST).getPhase(), "when clustering stops a permitted room's join is accepted again"),
            () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "its occupant is admitted"));
    }
}
