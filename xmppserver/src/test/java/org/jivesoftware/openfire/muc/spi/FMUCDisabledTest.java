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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.xmpp.packet.IQ;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Future;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.FMUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.endNotice;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.refusal;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests of rule R1 of the FMUC profile (doc/plans/2026-11-28-fmuc-federated-muc-rework.md): while FMUC is off,
 * for the server or for the room, {@link FMUCHandler} sends no FMUC stanza, keeps no federation state, answers an IQ
 * request that carries an 'fmuc' element with 'service-unavailable', and ignores any other stanza that carries one.
 *
 * Each test runs twice: with the server-wide switch off, and with the switch on and federation off for the room. In
 * both the room is configured as a federated room would be (an outbound peer, a permitted room), so that only the
 * switch stands between it and a federation.
 *
 * @author Matthew Vivian
 */
public class FMUCDisabledTest
{
    /**
     * The two ways in which FMUC can be off.
     */
    public enum Off { FOR_THE_SERVER, FOR_THE_ROOM }

    private static final String CY = "cy@west.example/phone";
    private static final String BEN = "ben@north.example/desk";

    @BeforeAll
    public static void startServer() throws Exception {
        FMUCTestHarness.startServer();
    }

    @AfterAll
    public static void stopServer() {
        FMUCTestHarness.stopServer();
    }

    @AfterEach
    public void switchFmucBackOn() {
        FMUCTestHarness.setFmucEnabledForServer(true);
    }

    /**
     * A room that is configured to federate in both directions, with FMUC off in the given way.
     */
    private static FMUCTestHarness harness(Off off) {
        FMUCTestHarness.setFmucEnabledForServer(off != Off.FOR_THE_SERVER);
        final FMUCTestHarness h = new FMUCTestHarness();
        h.room.federationEnabled = off != Off.FOR_THE_ROOM;
        h.room.outboundPeer = NORTH;
        h.room.permittedNodes.add(WEST);
        return h;
    }

    private static void assertNoFederationAndNothingSent(FMUCTestHarness h, String why) {
        final FMUCFederation outbound = h.handler.getOutboundFederation();
        assertAll(
            () -> assertTrue(h.sent().isEmpty(), why + ": with FMUC off the room sends no stanza: " + describe(h.sent())),
            () -> assertTrue(h.room.events.isEmpty(), why + ": with FMUC off nothing changes in the room: " + h.room.events),
            () -> assertTrue(outbound == null || outbound.getPhase() == Phase.NOT_FEDERATED, why + ": with FMUC off there is no outbound federation"),
            () -> assertTrue(h.handler.getInboundFederations().stream().allMatch(federation -> federation.getPhase() == Phase.NOT_FEDERATED), why + ": with FMUC off there is no inbound federation"),
            () -> assertTrue(outbound == null || (outbound.getNextAttempt() == null && outbound.getLinkDeadline() == null), why + ": with FMUC off no deadline is kept, so no timer is needed"));
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    @Tag("fmuc-R1")
    public void testLocalJoinSendsNothingAndDoesNotWait(Off off) {
        final FMUCTestHarness h = harness(off);
        final MUCOccupant ada = h.addLocalOccupant("Ada", "<status>Here</status>");

        final Future<?> join = h.handler.join(ada);
        final Future<?> presence = h.handler.propagate(ada.getPresence(), ada);

        assertAll(
            () -> assertTrue(join.isDone(), "with FMUC off a join does not wait for anything"),
            () -> assertTrue(presence.isDone(), "with FMUC off a presence does not wait for anything"),
            () -> assertNoFederationAndNothingSent(h, "a user joins"));
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    @Tag("fmuc-R1")
    public void testLocalTrafficSendsNothing(Off off) {
        // Arrange
        final FMUCTestHarness h = harness(off);
        final MUCOccupant ada = h.localJoins("Ada");
        final MUCOccupant bea = h.localJoins("Bea");

        // Act
        h.localSays(ada, "m1", "Hello");
        h.localUpdates(ada, "<show>away</show>");
        h.localSetsSubject(ada, "A subject");
        h.localRenames(bea, "Beatrice");
        h.localWhispers(ada, bea, "A word in private");
        h.localLeaves(bea);

        // Assert
        assertNoFederationAndNothingSent(h, "local users talk, change presence, subject and nickname, and leave");
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    @Tag("fmuc-R1")
    public void testNoTimerDoesAnything(Off off) {
        final FMUCTestHarness h = harness(off);
        h.localJoins("Ada");

        h.elapse(Duration.ofMinutes(30));

        assertNoFederationAndNothingSent(h, "half an hour passes");
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    @Tag("fmuc-R1")
    public void testJoinRequestIsIgnored(Off off) {
        final FMUCTestHarness h = harness(off);
        h.addLocalOccupant("Ada", "<status>Private</status>");

        h.receive(h.joinRequest(WEST, "Cy", CY));
        h.receive(h.joinRequestWithoutMarker(WEST, "Cy", CY));

        assertNoFederationAndNothingSent(h, "a permitted room asks to join");
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    @Tag("fmuc-R1")
    public void testEveryOtherPresenceAndMessageWithAnFmucElementIsIgnored(Off off) {
        // Arrange
        final FMUCTestHarness h = harness(off);
        h.addLocalOccupant("Ada", "");

        // Act
        h.receive(h.peerPresence(WEST, "Cy", CY, "<show>away</show>"));
        h.receive(h.peerLeave(WEST, "Cy", CY));
        h.receive(h.peerMessage(WEST, "Cy", CY, "m-1", "Hello", UUID.randomUUID().toString()));
        h.receive(h.peerHistory(WEST, "Cy", CY, "m-0", "Earlier", UUID.randomUUID().toString(), START.minusSeconds(60)));
        h.receive(h.peerSubject(WEST, "Cy", CY, "A subject", h.now()));
        h.receive("<message type='chat' id='pm-1' from='" + WEST + "/Cy' to='" + ROOM + "/Ada'><body>A word in private</body>" + h.fmucElement(CY) + "</message>");
        h.receive(endNotice(WEST, "<left/><stop/>"));
        h.receive(endNotice(NORTH, "<left/><stop/>"));
        h.receive(refusal(NORTH, "No."));
        h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.receive(h.joinSubject(NORTH, "A subject", START.minusSeconds(60)));
        h.receive("<presence type='error' from='" + NORTH + "/Ada' to='" + ROOM + "'><fmuc xmlns='" + FMUC_NS + "' from='" + FMUCTestHarness.localUser("Ada") + "'/>"
            + "<error type='cancel'><conflict xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></presence>");

        // Assert
        assertAll(
            () -> assertNoFederationAndNothingSent(h, "a room sends presences, messages, end notices, a refusal and a collision"),
            () -> assertEquals(1, h.room.getOccupants().size(), "the room's own user stays, and nobody is added"));
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    @Tag("fmuc-R1")
    public void testIqRequestWithAnFmucElementIsAnsweredWithServiceUnavailable(Off off) {
        // Arrange
        final FMUCTestHarness h = harness(off);

        // Act
        h.receive("<iq type='get' id='iq-1' from='" + WEST + "/Cy' to='" + ROOM + "/Ada'><vCard xmlns='vcard-temp'/><fmuc xmlns='" + FMUC_NS + "' from='" + CY + "'/></iq>");

        // Assert
        assertEquals(1, h.sent().size(), "with FMUC off an IQ request that carries an 'fmuc' element is answered, once: " + describe(h.sent()));
        final Packet answer = h.sent().get(0);
        assertAll(
            () -> assertTrue(answer instanceof IQ && ((IQ) answer).getType() == IQ.Type.error, "the answer is an IQ error: " + describe(h.sent())),
            () -> assertEquals(PacketError.Condition.service_unavailable, answer.getError().getCondition(), "the condition is 'service-unavailable'"),
            () -> assertEquals("iq-1", answer.getID(), "the answer carries the id of the request"),
            () -> assertEquals(WEST + "/Cy", answer.getTo().toString(), "the answer goes to the address the request came from"),
            () -> assertEquals(ROOM + "/Ada", answer.getFrom().toString(), "the answer comes from the address the request was sent to"),
            () -> assertTrue(h.room.events.isEmpty(), "nothing changes in the room: " + h.room.events));
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    @Tag("fmuc-R1")
    public void testIqAnswerWithAnFmucElementIsIgnored(Off off) {
        final FMUCTestHarness h = harness(off);

        h.receive("<iq type='result' id='iq-1' from='" + WEST + "/Cy' to='" + ROOM + "/Ada'><fmuc xmlns='" + FMUC_NS + "' from='" + CY + "'/></iq>");
        h.receive("<iq type='error' id='iq-2' from='" + WEST + "/Cy' to='" + ROOM + "/Ada'><fmuc xmlns='" + FMUC_NS + "' from='" + CY + "'/><error type='cancel'><item-not-found xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></iq>");

        assertNoFederationAndNothingSent(h, "an IQ answer with an 'fmuc' element arrives: only a request is answered, or two rooms could answer each other for ever");
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    @Tag("fmuc-R1")
    public void testErrorsProbesAndProbeAnswersAreIgnored(Off off) {
        // Arrange
        final FMUCTestHarness h = harness(off);
        h.addLocalOccupant("Ada", "");

        // Act
        h.receiveError("<message type='error' id='m-1' from='" + NORTH + "' to='" + ROOM + "/Ada'><body>Hello</body><error type='cancel'><remote-server-not-found xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></message>");
        h.receiveError("<presence type='error' from='" + WEST + "' to='" + ROOM + "/Ada'><error type='cancel'><service-unavailable xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></presence>");
        h.handler.processProbeAnswer(FMUCTestHarness.iq("<iq type='result' id='fmuc-probe-41' from='" + NORTH + "' to='" + ROOM + "'/>"));
        h.handler.processProbeAnswer(FMUCTestHarness.iq("<iq type='error' id='fmuc-probe-42' from='" + NORTH + "' to='" + ROOM + "'><error type='cancel'><item-not-found xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></iq>"));
        h.handler.probeReceived(WEST);
        h.handler.probeReceived(NORTH);

        // Assert
        assertNoFederationAndNothingSent(h, "errors, probe answers and probes arrive");
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    @Tag("fmuc-R1")
    public void testAdministrativeEntryPointsSendNothing(Off off) {
        // Arrange
        final FMUCTestHarness h = harness(off);
        h.addLocalOccupant("Ada", "");

        // Act
        h.handler.applyConfigurationChanges();
        h.handler.startOutbound();
        h.handler.stopOutbound();
        h.handler.stopInbound();
        h.handler.stopInbound(WEST);
        h.handler.abortOutboundJoinProgress();
        h.handler.stop();

        // Assert
        assertNoFederationAndNothingSent(h, "the configuration is applied and federations are started and stopped");
    }

    @ParameterizedTest
    @EnumSource(Off.class)
    @Tag("fmuc-R1")
    public void testSwitchingOffAFederatedRoomLeavesNoStateAndNoTimer(Off off) {
        // Arrange
        FMUCTestHarness.setFmucEnabledForServer(true);
        final FMUCTestHarness h = new FMUCTestHarness();
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        h.acceptJoinFrom(WEST, "Cy");
        if (off == Off.FOR_THE_SERVER) {
            FMUCTestHarness.setFmucEnabledForServer(false);
        } else {
            h.room.federationEnabled = false;
        }
        h.handler.applyConfigurationChanges();
        h.forget();

        // Act
        h.elapse(Duration.ofMinutes(30));
        h.receive(h.peerMessage(WEST, "Cy", CY, "m-1", "Still there?", UUID.randomUUID().toString()));
        h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-2", "Still there?", UUID.randomUUID().toString()));

        // Assert
        assertNoFederationAndNothingSent(h, "FMUC is switched off for a room that was federated, and time passes");
    }
}
