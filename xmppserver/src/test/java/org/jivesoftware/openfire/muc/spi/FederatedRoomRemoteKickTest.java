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

import org.dom4j.Element;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Presence;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.EAST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.MUC_USER_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.STRANGER;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.localUser;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the kicks that cross a federation (XEP-0289 section 5.5): a kick that a federated room announces for a local
 * occupant is carried out when the kicker is known there as a moderator, under a setting of the service, of each peer
 * server and of each room (R87); and a local moderator's kick of an occupant known through another room is relayed to
 * that room, whose own setting decides whether its user leaves it, and the occupant is removed here only when that room
 * reports it gone (R88).
 *
 * WEST and EAST join the room under test; Ada is a local occupant.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomRemoteKickTest
{
    private static final String MOD_OF_WEST = "mo@west.example/desk";
    private static final String CY = "cy@west.example/phone";

    private final FMUCTestHarness h = new FMUCTestHarness();

    @BeforeAll
    public static void startServer() throws Exception {
        FMUCTestHarness.startServer();
    }

    @AfterAll
    public static void stopServer() {
        FMUCTestHarness.stopServer();
    }

    /**
     * The presence with which a room announces that one of the occupants it lists was kicked: unavailable, with role
     * 'none', status 307 and, when given, the actor and a reason; its author is the kicked user's real address.
     *
     * @param actorOrNull the 'actor' element, as XML, or null for none.
     */
    private String kickNotice(JID node, String nickname, String user, String actorOrNull) {
        return "<presence type='unavailable' from='" + node + "/" + nickname + "' to='" + ROOM + "/" + nickname + "'>" + h.fmucElement(user)
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='none'>" + (actorOrNull == null ? "" : actorOrNull)
            + "<reason>Out</reason></item><status code='307'/></x></presence>";
    }

    private static String actorNick(String nickname) {
        return "<actor nick='" + nickname + "'/>";
    }

    /**
     * Ada joins the room under test, WEST joins it for Cy, and WEST announces Mo, a moderator of WEST.
     */
    private MUCOccupant adaWithModeratorMoOfWest() {
        final MUCOccupant ada = h.localJoins("Ada");
        h.acceptJoinFrom(WEST, "Cy");
        h.receive(h.peerPresence(WEST, "Mo", MOD_OF_WEST, "", "moderator", "owner"));
        h.forget();
        return ada;
    }

    private static List<String> statusCodes(Presence presence) {
        return FMUCTestHarness.statusCodes(presence);
    }

    private static boolean isLeaveOf(Presence presence, String nickname) {
        return presence.getType() == Presence.Type.unavailable && presence.getFrom() != null && nickname.equals(presence.getFrom().getResource());
    }

    // --- R87: a kick announced by an admitted room ---------------------------------------------------------------------

    @Test
    @Tag("fmuc-R87")
    public void testKickByAModeratorOfAnAdmittedRoomRemovesTheLocalOccupant() {
        // Arrange
        adaWithModeratorMoOfWest();
        h.acceptJoinFrom(EAST, "Dee");

        // Act
        h.receive(kickNotice(WEST, "Ada", localUser("Ada").toString(), actorNick("Mo")));

        // Assert
        final List<Presence> leaveToEast = h.presencesTo(EAST).stream().filter(presence -> isLeaveOf(presence, "Ada")).collect(Collectors.toList());
        assertAll(
            () -> assertEquals(List.of(new FMUCFakeRoom.Kick("Ada", "Mo", "Out")), h.room.kicked, "the local occupant is kicked, with the actor and reason that the room announced"),
            () -> assertNull(h.room.occupant("Ada"), "the kicked occupant is no longer in the room"),
            () -> assertEquals(1, leaveToEast.size(), "the kick is passed on to the other federated room as the occupant's leave: " + FMUCTestHarness.describe(h.sentTo(EAST))),
            () -> assertTrue(statusCodes(leaveToEast.get(0)).contains("307"), "the leave that is passed on carries the kick's status code: " + leaveToEast.get(0).toXML()),
            () -> assertEquals(localUser("Ada").toString(), FMUCTestHarness.fmucAttribute(leaveToEast.get(0), "from"), "the leave names the kicked user as its author"),
            () -> assertTrue(h.room.toldOfRemoteKick.isEmpty(), "a user who is kicked is not also told that the kick was not carried out"));
    }

    @Test
    @Tag("fmuc-R87")
    public void testKickWhoseActorIsNotKnownIsNotCarriedOut() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();

        // Act
        h.receive(kickNotice(WEST, "Ada", localUser("Ada").toString(), actorNick("Nobody")));

        // Assert
        assertAll(
            () -> assertTrue(h.room.kicked.isEmpty(), "a kick whose actor the room does not know is not carried out"),
            () -> assertSame(ada, h.room.occupant("Ada"), "the local occupant is still in the room"),
            () -> assertTrue(h.room.toldOfRemoteKick.isEmpty(), "the local occupant is not told about a kick whose actor cannot be established"));
    }

    @Test
    @Tag("fmuc-R87")
    public void testKickWithoutAnActorIsNotCarriedOut() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();

        // Act
        h.receive(kickNotice(WEST, "Ada", localUser("Ada").toString(), null));

        // Assert
        assertAll(
            () -> assertTrue(h.room.kicked.isEmpty(), "a kick that names no actor is not carried out"),
            () -> assertSame(ada, h.room.occupant("Ada"), "the local occupant is still in the room"));
    }

    @Test
    @Tag("fmuc-R87")
    public void testKickWhoseActorIsAnOccupantOfAnotherRoomIsNotCarriedOut() {
        // Arrange: Dee of EAST is a moderator, but the kick comes from WEST.
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        h.acceptJoinFrom(EAST, "Dee");
        h.receive(h.peerPresence(EAST, "Eli", "eli@east.example/desk", "", "moderator", "owner"));

        // Act
        h.receive(kickNotice(WEST, "Ada", localUser("Ada").toString(), actorNick("Eli")));

        // Assert
        assertAll(
            () -> assertTrue(h.room.kicked.isEmpty(), "a room may name as the actor of a kick only an occupant known through it"),
            () -> assertSame(ada, h.room.occupant("Ada"), "the local occupant is still in the room"));
    }

    @Test
    @Tag("fmuc-R87")
    public void testKickWhoseActorIsALocalModeratorIsNotCarriedOut() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        h.room.entry(h.localJoins("Bo")).role = org.jivesoftware.openfire.muc.Role.moderator;

        // Act
        h.receive(kickNotice(WEST, "Ada", localUser("Ada").toString(), actorNick("Bo")));

        // Assert
        assertAll(
            () -> assertTrue(h.room.kicked.isEmpty(), "another room cannot act in the name of a local moderator"),
            () -> assertSame(ada, h.room.occupant("Ada"), "the local occupant is still in the room"));
    }

    @Test
    @Tag("fmuc-R87")
    public void testKickFromARoomThatIsNotAdmittedIsNotCarriedOut() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();

        // Act
        h.receive(kickNotice(STRANGER, "Ada", localUser("Ada").toString(), actorNick("Mo")));

        // Assert
        assertAll(
            () -> assertTrue(h.room.kicked.isEmpty(), "a kick from a room that is not federated with this room is not carried out"),
            () -> assertSame(ada, h.room.occupant("Ada"), "the local occupant is still in the room"),
            () -> assertTrue(h.room.toldOfRemoteKick.isEmpty(), "the local occupant is not told about it"));
    }

    @Test
    @Tag("fmuc-R87")
    public void testKickOfAnOccupantWithAHigherAffiliationThanTheActorsIsNotCarriedOut() {
        // Arrange: Mo is announced as a moderator without affiliation; Ada is an owner here.
        final MUCOccupant ada = h.localJoins("Ada");
        h.room.entry(ada).affiliation = org.jivesoftware.openfire.muc.Affiliation.owner;
        h.acceptJoinFrom(WEST, "Cy");
        h.receive(h.peerPresence(WEST, "Mo", MOD_OF_WEST, "", "moderator", "none"));

        // Act
        h.receive(kickNotice(WEST, "Ada", localUser("Ada").toString(), actorNick("Mo")));

        // Assert
        assertAll(
            () -> assertTrue(h.room.kicked.isEmpty(), "a moderator cannot kick an occupant whose affiliation is higher than its own, as for a local kick"),
            () -> assertSame(ada, h.room.occupant("Ada"), "the local occupant is still in the room"));
    }

    @ParameterizedTest(name = "local {0}, remote kicks {1}")
    @CsvSource({"owner, true", "owner, false", "admin, true", "admin, false"})
    @Tag("fmuc-R87")
    public void testKickOfALocalOwnerOrAdminIsNeverCarriedOut(final String affiliation, final boolean remoteKicks) {
        // Arrange: WEST announces Mo as a moderator and owner, which this room cannot check.
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        h.room.entry(ada).affiliation = org.jivesoftware.openfire.muc.Affiliation.valueOf(affiliation);
        h.serviceSettings.setServiceRemoteKicks(remoteKicks);
        final String id = FMUCHandler.KICK_ID_PREFIX + "1";

        // Act
        h.receive(kickNotice(WEST, "Ada", localUser("Ada").toString(), actorNick("Mo")).replaceFirst("<presence ", "<presence id='" + id + "' "));

        // Assert
        final List<Presence> refusals = h.presencesTo(WEST).stream().filter(presence -> presence.getType() == Presence.Type.error && id.equals(presence.getID())).collect(Collectors.toList());
        assertAll(
            () -> assertTrue(h.room.kicked.isEmpty(), "a kick announced by another room never removes a local " + affiliation + ", whatever the remote-kick setting"),
            () -> assertSame(ada, h.room.occupant("Ada"), "the local occupant is still in the room"),
            () -> assertTrue(h.presencesTo(WEST).stream().noneMatch(presence -> isLeaveOf(presence, "Ada")), "no leave is passed on: " + FMUCTestHarness.describe(h.sentTo(WEST))),
            () -> assertEquals(1, refusals.size(), "the kick is refused to the room that relayed it: " + FMUCTestHarness.describe(h.sentTo(WEST))),
            () -> assertEquals(org.xmpp.packet.PacketError.Condition.not_allowed, refusals.get(0).getError().getCondition(), "with 'not-allowed'"),
            () -> assertEquals(List.of(new FMUCFakeRoom.ToldOfKick("Ada", WEST, "Mo")), h.room.toldOfRemoteKick,
                "the local occupant is told, by the room, that it was removed on the other room and by whom"));
    }

    @Test
    @Tag("fmuc-R87")
    public void testKickOfALocalMemberByAModeratorOfAnAdmittedRoomIsCarriedOut() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        h.room.entry(ada).affiliation = org.jivesoftware.openfire.muc.Affiliation.member;

        // Act
        h.receive(kickNotice(WEST, "Ada", localUser("Ada").toString(), actorNick("Mo")));

        // Assert
        assertEquals(List.of(new FMUCFakeRoom.Kick("Ada", "Mo", "Out")), h.room.kicked, "only an owner or admin is protected from a remote kick; a member is kicked");
    }

    @Test
    @Tag("fmuc-R87")
    public void testWithRemoteKicksOffForTheServiceTheKickIsNotCarriedOutAndTheUserIsTold() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        h.serviceSettings.setServiceRemoteKicks(false);

        // Act
        h.receive(kickNotice(WEST, "Ada", localUser("Ada").toString(), actorNick("Mo")));

        // Assert
        assertAll(
            () -> assertTrue(h.room.kicked.isEmpty(), "with the setting off, a kick announced by another room is not carried out"),
            () -> assertSame(ada, h.room.occupant("Ada"), "the local occupant is still in the room"),
            () -> assertEquals(List.of(new FMUCFakeRoom.ToldOfKick("Ada", WEST, "Mo")), h.room.toldOfRemoteKick,
                "the local occupant is told, by the room, that it was removed on the other room and by whom"),
            () -> assertTrue(h.presencesTo(WEST).stream().noneMatch(presence -> isLeaveOf(presence, "Ada")), "nothing is sent to the other room about it"));
    }

    @Test
    @Tag("fmuc-R87")
    public void testRoomOverrideOnCarriesOutAKickThatThePeerOverrideWouldRefuse() {
        // Arrange
        adaWithModeratorMoOfWest();
        h.serviceSettings.setServiceRemoteKicks(false);
        h.serviceSettings.setPeerOverride("west.example", java.util.Map.of(), false);
        h.serviceSettings.setRoomRemoteKicks(ROOM.getNode(), true);

        // Act
        h.receive(kickNotice(WEST, "Ada", localUser("Ada").toString(), actorNick("Mo")));

        // Assert
        assertEquals(List.of(new FMUCFakeRoom.Kick("Ada", "Mo", "Out")), h.room.kicked, "the room's own setting decides over the peer's and the service's");
    }

    @Test
    @Tag("fmuc-R87")
    public void testKickOfAnOccupantKnownThroughAThirdRoomIsPassedToThatRoom() {
        // Arrange: Dee is known through EAST; Mo of WEST kicks Dee.
        adaWithModeratorMoOfWest();
        final String dee = h.acceptJoinFrom(EAST, "Dee");

        // Act
        h.receive(kickNotice(WEST, "Dee", dee, actorNick("Mo")));

        // Assert
        final List<Presence> toEast = h.presencesTo(EAST).stream().filter(presence -> isLeaveOf(presence, "Dee")).collect(Collectors.toList());
        assertAll(
            () -> assertTrue(h.room.kicked.isEmpty() && h.room.removed.isEmpty(), "the room does not remove an occupant that another room governs: " + h.room.events),
            () -> assertEquals(1, toEast.size(), "the kick is passed to the room through which the occupant is known: " + FMUCTestHarness.describe(h.sentTo(EAST))),
            () -> assertTrue(statusCodes(toEast.get(0)).contains("307"), "with its status code"),
            () -> assertEquals("Mo", actorOf(toEast.get(0)), "and its actor, whom that room knows through this one"),
            () -> assertEquals(dee, FMUCTestHarness.fmucAttribute(toEast.get(0), "from"), "naming the kicked user as its author"));
    }

    private static String actorOf(Presence presence) {
        final Element item = FMUCTestHarness.item(presence);
        final Element actor = item == null ? null : item.element("actor");
        return actor == null ? null : actor.attributeValue("nick");
    }

    // --- R88: a local moderator's kick of a remote occupant ------------------------------------------------------------

    /**
     * The one kick that the room under test sent to a room for one of that room's occupants.
     */
    private Presence kickSentTo(JID node, String nickname) {
        final List<Presence> kicks = h.presencesTo(node).stream().filter(presence -> isLeaveOf(presence, nickname) && statusCodes(presence).contains("307")).collect(Collectors.toList());
        assertEquals(1, kicks.size(), "scenario: one kick of " + nickname + " must be sent to " + node + ": " + FMUCTestHarness.describe(h.sentTo(node)));
        return kicks.get(0);
    }

    /**
     * The error with which a room refuses a kick that it was sent, as Openfire returns one: an error presence with the
     * kick's 'id', from the address that the kick was sent to, and without the kick's content.
     */
    private static String refusalOf(Presence kick) {
        return "<presence type='error' id='" + kick.getID() + "' from='" + kick.getTo() + "' to='" + kick.getFrom() + "'>"
            + "<error type='cancel'><not-allowed xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></presence>";
    }

    private Duration linkTimeout() {
        return h.settings.get().linkTimeout();
    }

    @Test
    @Tag("fmuc-R88")
    public void testLocalModeratorsKickOfARemoteOccupantIsRelayedToItsRoom() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        h.acceptJoinFrom(EAST, "Dee");
        final MUCOccupant cy = h.room.occupant("Cy");

        // Act
        final boolean relayed = h.handler.kickRemoteOccupant(cy, ada, "Out", null);

        // Assert
        final List<Presence> toWest = h.presencesTo(WEST).stream().filter(presence -> isLeaveOf(presence, "Cy")).collect(Collectors.toList());
        assertTrue(relayed, "a kick of an occupant of a federated room is relayed");
        assertEquals(1, toWest.size(), "the kick is sent to the room through which the occupant is known: " + FMUCTestHarness.describe(h.sentTo(WEST)));
        assertAll(
            () -> assertEquals(WEST, toWest.get(0).getTo().asBareJID(), "to that room"),
            () -> assertTrue(statusCodes(toWest.get(0)).contains("307"), "with the kick's status code: " + toWest.get(0).toXML()),
            () -> assertEquals("Ada", actorOf(toWest.get(0)), "naming the local moderator as its actor"),
            () -> assertEquals(CY, FMUCTestHarness.fmucAttribute(toWest.get(0), "from"), "naming the kicked user as its author"),
            () -> assertNotNull(toWest.get(0).getID(), "with an id, by which a refusal can be matched to it"),
            () -> assertSame(cy, h.room.occupant("Cy"), "the occupant stays listed here until its room reports it gone"),
            () -> assertTrue(h.room.removed.isEmpty(), "no occupant is removed at the moment of the kick: " + h.room.events),
            () -> assertTrue(h.presencesTo(EAST).stream().noneMatch(presence -> isLeaveOf(presence, "Cy")), "the other federated room is not told of a leave that has not happened: " + FMUCTestHarness.describe(h.sentTo(EAST))));
    }

    @Test
    @Tag("fmuc-R88")
    public void testRelayedKickRemovesTheOccupantWhenItsRoomReportsTheKick() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        h.acceptJoinFrom(EAST, "Dee");
        h.handler.kickRemoteOccupant(h.room.occupant("Cy"), ada, "Out", null);
        h.forget();

        // Act: WEST carries out the kick and announces the occupant's leave, as a kick.
        h.receive(kickNotice(WEST, "Cy", CY, actorNick("Ada")));
        h.elapse(linkTimeout().plusSeconds(2));

        // Assert
        final List<Presence> toEast = h.presencesTo(EAST).stream().filter(presence -> isLeaveOf(presence, "Cy")).collect(Collectors.toList());
        assertAll(
            () -> assertEquals(List.of(new FMUCFakeRoom.Removal(WEST, new JID(CY), "Cy", 307)), h.room.removed, "the occupant is removed when its room reports it gone, shown as kicked"),
            () -> assertEquals(1, toEast.size(), "the other federated room is told that the occupant left: " + FMUCTestHarness.describe(h.sentTo(EAST))),
            () -> assertTrue(statusCodes(toEast.get(0)).contains("307"), "as a kick: " + toEast.get(0).toXML()),
            () -> assertTrue(h.room.toldOfKickNotCarriedOut.isEmpty(), "the moderator is not told that a kick that was carried out was not: " + h.room.toldOfKickNotCarriedOut));
    }

    @Test
    @Tag("fmuc-R88")
    public void testFederationWithAJoiningRoomEndsOnlyWhenItReportsItsLastOccupantKicked() {
        // Arrange: WEST's only occupant is Cy.
        final MUCOccupant ada = h.localJoins("Ada");
        h.acceptJoinFrom(WEST, "Cy");

        // Act
        h.handler.kickRemoteOccupant(h.room.occupant("Cy"), ada, null, null);
        final FMUCFederation.Phase phaseAfterKick = h.inbound(WEST) == null ? null : h.inbound(WEST).getPhase();
        final int endNoticesAfterKick = h.endNoticesTo(WEST).size();
        h.receive(kickNotice(WEST, "Cy", CY, actorNick("Ada")));

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, phaseAfterKick, "the federation does not end at the moment of the kick"),
            () -> assertEquals(0, endNoticesAfterKick, "no end notice is sent at the moment of the kick: " + FMUCTestHarness.describe(h.sentTo(WEST))),
            () -> assertNull(h.inbound(WEST), "the federation ends when the joining room reports its last occupant gone, as for any leave"),
            () -> assertEquals(1, h.endNoticesTo(WEST).size(), "the joining room is then sent an end notice: " + FMUCTestHarness.describe(h.sentTo(WEST))));
    }

    @Test
    @Tag("fmuc-R88")
    public void testModeratorIsToldWhenTheOccupantsRoomDoesNotCarryOutTheKickInTime() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        final MUCOccupant cy = h.room.occupant("Cy");
        h.handler.kickRemoteOccupant(cy, ada, "Out", null);

        // Act: WEST does nothing with the kick.
        h.elapse(linkTimeout().minusSeconds(1));
        final List<FMUCFakeRoom.ToldOfKickNotCarriedOut> beforeTheDeadline = List.copyOf(h.room.toldOfKickNotCarriedOut);
        h.elapse(linkTimeout());

        // Assert
        assertAll(
            () -> assertTrue(beforeTheDeadline.isEmpty(), "the moderator is not told before the link timeout has passed: " + beforeTheDeadline),
            () -> assertEquals(List.of(new FMUCFakeRoom.ToldOfKickNotCarriedOut("Ada", "Cy", WEST, false)), h.room.toldOfKickNotCarriedOut,
                "once the link timeout has passed without the occupant's room reporting it gone, the moderator is told, once, that the kick was not carried out there"),
            () -> assertSame(cy, h.room.occupant("Cy"), "the occupant stays listed, as its own room still lists it"),
            () -> assertTrue(h.room.removed.isEmpty(), "no occupant is removed: " + h.room.events),
            () -> assertNotNull(h.inbound(WEST), "the federation goes on"));
    }

    @Test
    @Tag("fmuc-R88")
    public void testModeratorIsToldAtOnceWhenTheOccupantsRoomRefusesTheKick() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        final MUCOccupant cy = h.room.occupant("Cy");
        h.handler.kickRemoteOccupant(cy, ada, "Out", null);
        final Presence kick = kickSentTo(WEST, "Cy");

        // Act
        h.receiveError(refusalOf(kick));
        final List<FMUCFakeRoom.ToldOfKickNotCarriedOut> atOnce = List.copyOf(h.room.toldOfKickNotCarriedOut);
        h.elapse(linkTimeout().plusSeconds(2));

        // Assert
        assertAll(
            () -> assertEquals(List.of(new FMUCFakeRoom.ToldOfKickNotCarriedOut("Ada", "Cy", WEST, true)), atOnce,
                "the moderator is told as soon as the occupant's room refuses the kick"),
            () -> assertEquals(atOnce, h.room.toldOfKickNotCarriedOut, "and is not told again when the link timeout passes"),
            () -> assertSame(cy, h.room.occupant("Cy"), "the occupant stays listed"),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.inbound(WEST).getPhase(), "a refusal is not a failure of the link"));
    }

    @Test
    @Tag("fmuc-R88")
    public void testRefusalThatCarriesTheKickBackIsRecognised() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        h.handler.kickRemoteOccupant(h.room.occupant("Cy"), ada, null, null);
        final Presence kick = kickSentTo(WEST, "Cy");

        // Act: a refusal that returns the kick's content, its 'fmuc' element included.
        final Presence refusal = kick.createCopy();
        refusal.setType(Presence.Type.error);
        refusal.setFrom(kick.getTo());
        refusal.setTo(kick.getFrom());
        refusal.setError(org.xmpp.packet.PacketError.Condition.not_allowed);
        h.receive(refusal.toXML());

        // Assert
        assertAll(
            () -> assertEquals(List.of(new FMUCFakeRoom.ToldOfKickNotCarriedOut("Ada", "Cy", WEST, true)), h.room.toldOfKickNotCarriedOut, "the moderator is told that the kick was refused"),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.inbound(WEST).getPhase(), "the federation goes on"));
    }

    @Test
    @Tag("fmuc-R88")
    public void testErrorWithAnotherIdIsNotTakenForARefusalOfTheKick() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        h.handler.kickRemoteOccupant(h.room.occupant("Cy"), ada, null, null);
        final Presence kick = kickSentTo(WEST, "Cy");
        kick.setID("another-" + kick.getID());

        // Act
        h.receiveError(refusalOf(kick));

        // Assert
        assertTrue(h.room.toldOfKickNotCarriedOut.isEmpty(), "only an error with the id of the kick is a refusal of it: " + h.room.toldOfKickNotCarriedOut);
    }

    @Test
    @Tag("fmuc-R88")
    public void testModeratorIsToldOnceForAnOccupantWithSeveralSessions() {
        // Arrange: Cy is in WEST with two sessions, both known here under the nickname Cy.
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        h.receive(h.peerPresence(WEST, "Cy", "cy@west.example/tablet", ""));
        final List<MUCOccupant> sessions = h.room.getOccupants().stream().filter(occupant -> "Cy".equals(occupant.getNickname())).collect(Collectors.toList());
        assertEquals(2, sessions.size(), "scenario: Cy must be known here with two sessions");

        // Act: the moderator's kick is relayed for each session, and WEST does nothing with it.
        sessions.forEach(session -> h.handler.kickRemoteOccupant(session, ada, "Out", null));
        h.elapse(linkTimeout().plusSeconds(2));

        // Assert
        assertEquals(List.of(new FMUCFakeRoom.ToldOfKickNotCarriedOut("Ada", "Cy", WEST, false)), h.room.toldOfKickNotCarriedOut,
            "the moderator is told once that the kick of the occupant was not carried out, not once for each session");
    }

    @Test
    @Tag("fmuc-R88")
    public void testKickOfAnOccupantWithSeveralSessionsIsRelayedForEachAndAnsweredWhenAllAreGone() {
        // Arrange: Cy is in WEST with two sessions, both known here under the nickname Cy.
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        final String tablet = "cy@west.example/tablet";
        h.receive(h.peerPresence(WEST, "Cy", tablet, ""));
        final List<MUCOccupant> sessions = h.room.getOccupants().stream().filter(occupant -> "Cy".equals(occupant.getNickname())).collect(Collectors.toList());
        assertEquals(2, sessions.size(), "scenario: Cy must be known here with two sessions");
        final List<IQ> answers = new ArrayList<>();
        final FMUCKickAnswer answer = new FMUCKickAnswer(new IQ(IQ.Type.result), answers::add);
        h.forget();

        // Act: one request kicks both sessions; WEST then reports each session gone.
        sessions.forEach(session -> h.handler.kickRemoteOccupant(session, ada, "Out", answer));
        answer.release();
        final List<String> kickedUsers = h.presencesTo(WEST).stream().filter(presence -> isLeaveOf(presence, "Cy") && statusCodes(presence).contains("307"))
            .map(presence -> FMUCTestHarness.fmucAttribute(presence, "from")).sorted().collect(Collectors.toList());
        h.receive(kickNotice(WEST, "Cy", CY, actorNick("Ada")));
        h.elapse(Duration.ofSeconds(2));
        final List<IQ> afterTheFirst = List.copyOf(answers);
        h.receive(kickNotice(WEST, "Cy", tablet, actorNick("Ada")));
        h.elapse(Duration.ofSeconds(2));

        // Assert
        assertAll(
            () -> assertEquals(List.of(CY, tablet).stream().sorted().collect(Collectors.toList()), kickedUsers, "a kick naming each session is relayed, as the kicked room removes the session that a kick names"),
            () -> assertTrue(afterTheFirst.isEmpty(), "the request is not answered while a kicked session stays: " + afterTheFirst),
            () -> assertEquals(1, answers.size(), "the request is answered once every kicked session is gone"),
            () -> assertNull(answers.get(0).getError(), "with success"),
            () -> assertTrue(h.room.toldOfKickNotCarriedOut.isEmpty(), "the moderator is not told of a kick not carried out: " + h.room.toldOfKickNotCarriedOut));
    }

    @Test
    @Tag("fmuc-R88")
    public void testKickThatTheSenderRefusesIsNotAwaited() {
        // Arrange: the answer to WEST's join request fills what the sender holds for WEST's server.
        final FMUCTestHarness h = new FMUCTestHarness(2, 2);
        final MUCOccupant ada = h.localJoins("Ada");
        for (int i = 0; i < 2; i++) {
            h.addLocalOccupant("Local" + i, "");
        }
        h.room.permittedNodes.add(WEST);
        h.receive(h.joinRequest(WEST, "Wes", "wes@west.example/phone"));
        assertTrue(h.transmitter.backlog(WEST.getDomain()).isFull() && h.transmitter.backlog(WEST.getDomain()).refused() == 0, "scenario: the sender must hold as many stanzas for WEST's server as it may, and have refused none: " + h.transmitter.backlog(WEST.getDomain()));
        final MUCOccupant cy = h.room.occupant("Wes");
        final List<IQ> answers = new ArrayList<>();
        final FMUCKickAnswer answer = new FMUCKickAnswer(new IQ(IQ.Type.result), answers::add);

        // Act
        final boolean relayed = h.handler.kickRemoteOccupant(cy, ada, "Out", answer);
        answer.release();

        // Assert
        assertAll(
            () -> assertFalse(relayed, "a kick that the sender refused was not relayed, so that the request is refused at once"),
            () -> assertEquals(1, answers.size(), "the request does not wait on a kick that was never sent: " + answers));
    }

    @Test
    @Tag("fmuc-R88")
    public void testKickOfARemoteOccupantIsRefusedWhileItsRoomIsNotFederated() {
        // Arrange: the link to WEST fails, so WEST's occupants are still listed but nothing can reach WEST.
        final MUCOccupant ada = h.localJoins("Ada");
        h.acceptJoinFrom(WEST, "Cy");
        final MUCOccupant cy = h.room.occupant("Cy");
        h.inbound(WEST).failure(FMUCCause.PROBE_TIMEOUT, h.now(), FMUCSettings.defaults());
        h.forget();

        // Act
        final boolean relayed = h.handler.kickRemoteOccupant(cy, ada, null, null);

        // Assert
        assertAll(
            () -> assertFalse(relayed, "a kick that cannot reach the occupant's room is refused"),
            () -> assertSame(cy, h.room.occupant("Cy"), "the occupant stays listed"),
            () -> assertTrue(h.sentTo(WEST).isEmpty(), "nothing is sent: " + FMUCTestHarness.describe(h.sentTo(WEST))));
    }

    @Test
    @Tag("fmuc-R88")
    public void testKickOfALocalOccupantIsNotRelayed() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        final MUCOccupant bo = h.localJoins("Bo");
        h.forget();

        // Act
        final boolean relayed = h.handler.kickRemoteOccupant(ada, bo, null, null);

        // Assert
        assertAll(
            () -> assertFalse(relayed, "only an occupant known through another room is relayed"),
            () -> assertNotNull(h.room.occupant("Ada"), "the local occupant is untouched"),
            () -> assertTrue(h.sent().isEmpty(), "nothing is sent: " + FMUCTestHarness.describe(h.sent())));
    }

    // --- R87 and R88: the room that receives a relayed kick ------------------------------------------------------------

    @Test
    @Tag("fmuc-R87")
    @Tag("fmuc-R88")
    public void testRoomThatDoesNotCarryOutAKickRefusesItToTheKickingRoom() {
        // Arrange
        adaWithModeratorMoOfWest();
        h.serviceSettings.setServiceRemoteKicks(false);
        final String kick = kickNotice(WEST, "Ada", localUser("Ada").toString(), actorNick("Mo")).replaceFirst("<presence ", "<presence id='" + FMUCHandler.KICK_ID_PREFIX + "1' ");

        // Act
        h.receive(kick);

        // Assert
        final List<Presence> refusals = h.presencesTo(WEST).stream().filter(presence -> presence.getType() == Presence.Type.error).collect(Collectors.toList());
        assertEquals(1, refusals.size(), "the kicking room is sent one refusal: " + FMUCTestHarness.describe(h.sentTo(WEST)));
        assertAll(
            () -> assertEquals(FMUCHandler.KICK_ID_PREFIX + "1", refusals.get(0).getID(), "with the id of the kick, so that the kicking room can match it"),
            () -> assertEquals(new JID(WEST + "/Ada"), refusals.get(0).getTo(), "to the address that the kick came from"),
            () -> assertEquals(new JID(ROOM + "/Ada"), refusals.get(0).getFrom(), "from the address that the kick was sent to"),
            () -> assertEquals(org.xmpp.packet.PacketError.Condition.not_allowed, refusals.get(0).getError() == null ? null : refusals.get(0).getError().getCondition(), "as not allowed"),
            () -> assertNull(refusals.get(0).getChildElement("fmuc", FMUCTestHarness.FMUC_NS), "without an 'fmuc' element, as an error returned to its sender"),
            () -> assertNotNull(h.room.occupant("Ada"), "the local occupant stays"));
    }

    @Test
    @Tag("fmuc-R87")
    @Tag("fmuc-R88")
    public void testKickThatOpenfireDidNotRelayIsNotRefused() {
        // Arrange: a kick with an id of another form, as a node of the published XEP or another implementation sends.
        adaWithModeratorMoOfWest();
        h.serviceSettings.setServiceRemoteKicks(false);
        final String kick = kickNotice(WEST, "Ada", localUser("Ada").toString(), actorNick("Mo")).replaceFirst("<presence ", "<presence id='kick-3' ");

        // Act
        h.receive(kick);

        // Assert
        assertAll(
            () -> assertTrue(h.presencesTo(WEST).stream().noneMatch(presence -> presence.getType() == Presence.Type.error),
                "only a kick that Openfire relayed is refused, so that a node that does not expect a refusal is never sent one: " + FMUCTestHarness.describe(h.sentTo(WEST))),
            () -> assertEquals(List.of(new FMUCFakeRoom.ToldOfKick("Ada", WEST, "Mo")), h.room.toldOfRemoteKick, "the local occupant is still told"),
            () -> assertNotNull(h.room.occupant("Ada"), "and stays"));
    }

    @Test
    @Tag("fmuc-R87")
    public void testKickThatIsCarriedOutIsNotRefused() {
        // Arrange
        adaWithModeratorMoOfWest();
        final String kick = kickNotice(WEST, "Ada", localUser("Ada").toString(), actorNick("Mo")).replaceFirst("<presence ", "<presence id='" + FMUCHandler.KICK_ID_PREFIX + "2' ");

        // Act
        h.receive(kick);

        // Assert
        assertAll(
            () -> assertNull(h.room.occupant("Ada"), "scenario: the kick must be carried out"),
            () -> assertTrue(h.presencesTo(WEST).stream().noneMatch(presence -> presence.getType() == Presence.Type.error), "a kick that is carried out is not refused: " + FMUCTestHarness.describe(h.sentTo(WEST))));
    }

    // --- R88: when the moderator's request is answered (XEP-0045 section 8.2) ------------------------------------------

    private final List<org.xmpp.packet.Packet> answered = new java.util.ArrayList<>();

    /**
     * The answer to a moderator's request that kicks Cy, as the request handler creates it; what it sends is kept.
     */
    private FMUCKickAnswer requestAnswer() {
        final org.xmpp.packet.IQ request = new org.xmpp.packet.IQ(org.xmpp.packet.IQ.Type.set, "kick-request");
        request.setFrom(localUser("Ada"));
        request.setTo(ROOM);
        return new FMUCKickAnswer(org.xmpp.packet.IQ.createResultIQ(request), packet -> answered.add(packet.createCopy()));
    }

    /** Ada relays the kick of Cy with a request, which the request handler then releases. */
    private FMUCKickAnswer adaKicksCyWithARequest(final MUCOccupant ada) {
        final FMUCKickAnswer answer = requestAnswer();
        h.handler.kickRemoteOccupant(h.room.occupant("Cy"), ada, "Out", answer);
        answer.release();
        return answer;
    }

    private org.xmpp.packet.IQ onlyAnswer() {
        assertEquals(1, answered.size(), "the moderator's request is answered once: " + FMUCTestHarness.describe(answered));
        return (org.xmpp.packet.IQ) answered.get(0);
    }

    @Test
    @Tag("fmuc-R88")
    public void testModeratorsRequestIsAnsweredWithSuccessOnlyOnceTheOccupantHasLeft() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        adaKicksCyWithARequest(ada);
        final List<org.xmpp.packet.Packet> beforeTheLeave = List.copyOf(answered);

        // Act: WEST carries out the kick and announces the occupant's leave, as a kick.
        h.receive(kickNotice(WEST, "Cy", CY, actorNick("Ada")));

        // Assert
        assertAll(
            () -> assertTrue(beforeTheLeave.isEmpty(), "the request is not answered while the occupant is still in the room: " + FMUCTestHarness.describe(beforeTheLeave)),
            () -> assertEquals(org.xmpp.packet.IQ.Type.result, onlyAnswer().getType(), "once the occupant has left, the request is answered with success"));
    }

    @Test
    @Tag("fmuc-R88")
    public void testModeratorsRequestIsAnsweredWithNotAllowedWhenTheOccupantsRoomRefusesTheKick() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        adaKicksCyWithARequest(ada);
        final Presence kick = kickSentTo(WEST, "Cy");

        // Act
        h.receiveError(refusalOf(kick));
        final List<org.xmpp.packet.Packet> atOnce = List.copyOf(answered);
        h.elapse(linkTimeout().plusSeconds(2));

        // Assert
        assertAll(
            () -> assertEquals(1, atOnce.size(), "the request is answered as soon as the refusal arrives: " + FMUCTestHarness.describe(atOnce)),
            () -> assertEquals(org.xmpp.packet.IQ.Type.error, onlyAnswer().getType(), "with an error"),
            () -> assertEquals(org.xmpp.packet.PacketError.Condition.not_allowed, onlyAnswer().getError().getCondition(), "'not-allowed'"),
            () -> assertNotNull(h.room.occupant("Cy"), "the occupant stays listed"));
    }

    @Test
    @Tag("fmuc-R88")
    public void testModeratorsRequestIsAnsweredWithNotAllowedWhenTheLinkTimeoutPasses() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        adaKicksCyWithARequest(ada);

        // Act: WEST does nothing with the kick.
        h.elapse(linkTimeout().minusSeconds(1));
        final List<org.xmpp.packet.Packet> beforeTheDeadline = List.copyOf(answered);
        h.elapse(linkTimeout());

        // Assert
        assertAll(
            () -> assertTrue(beforeTheDeadline.isEmpty(), "the request is not answered before the link timeout has passed: " + FMUCTestHarness.describe(beforeTheDeadline)),
            () -> assertEquals(org.xmpp.packet.PacketError.Condition.not_allowed, onlyAnswer().getError().getCondition(), "once it has passed, the request is answered with 'not-allowed'"),
            () -> assertNotNull(h.room.occupant("Cy"), "the occupant stays listed"));
    }

    @Test
    @Tag("fmuc-R88")
    public void testRequestThatKicksSeveralSessionsIsAnsweredOnceTheLastHasLeft() {
        // Arrange: Cy is in WEST with two sessions, both known here under the nickname Cy.
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        h.receive(h.peerPresence(WEST, "Cy", "cy@west.example/tablet", ""));
        final List<MUCOccupant> sessions = h.room.getOccupants().stream().filter(occupant -> "Cy".equals(occupant.getNickname())).collect(Collectors.toList());
        assertEquals(2, sessions.size(), "scenario: Cy must be known here with two sessions");
        final FMUCKickAnswer answer = requestAnswer();
        sessions.forEach(session -> h.handler.kickRemoteOccupant(session, ada, "Out", answer));
        answer.release();

        // Act: WEST reports one session gone, then the other.
        h.receive(kickNotice(WEST, "Cy", CY, actorNick("Ada")));
        final List<org.xmpp.packet.Packet> afterOne = List.copyOf(answered);
        h.receive(kickNotice(WEST, "Cy", "cy@west.example/tablet", actorNick("Ada")));

        // Assert
        assertAll(
            () -> assertTrue(afterOne.isEmpty(), "the request is not answered while a session of the occupant is still in the room: " + FMUCTestHarness.describe(afterOne)),
            () -> assertEquals(org.xmpp.packet.IQ.Type.result, onlyAnswer().getType(), "it is answered with success, once, when the last session has left"));
    }

    @Test
    @Tag("fmuc-R88")
    public void testModeratorsRequestIsAnsweredWithNotAllowedWhenTheRoomIsDestroyed() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        adaKicksCyWithARequest(ada);

        // Act
        h.handler.stop();
        h.elapse(linkTimeout().plusSeconds(2));

        // Assert
        assertEquals(org.xmpp.packet.PacketError.Condition.not_allowed, onlyAnswer().getError().getCondition(), "a kick that can no longer be confirmed answers its request with 'not-allowed', once");
    }

    @Test
    @Tag("fmuc-R88")
    public void testRequestWithoutARelayedKickIsAnsweredAtItsRelease() {
        // Arrange
        final FMUCKickAnswer answer = requestAnswer();

        // Act
        answer.release();

        // Assert
        assertEquals(org.xmpp.packet.IQ.Type.result, onlyAnswer().getType(), "a request that relayed no kick is answered as soon as it has been handled");
    }

    // --- R88: which report settles a relayed kick ---------------------------------------------------------------------

    /** A change of nickname of an occupant of WEST, as WEST announces it: the unavailable presence with status 303. */
    private String nicknameChange(final String from, final String user, final String newNickname) {
        return "<presence type='unavailable' from='" + WEST + "/" + from + "' to='" + ROOM + "/" + from + "'>" + h.fmucElement(user)
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant' nick='" + newNickname + "'/><status code='303'/></x></presence>";
    }

    /** WEST announces a second session of Cy, under the same nickname; returns both sessions, the phone first. */
    private List<MUCOccupant> cyWithTwoSessions(final String tablet) {
        h.receive(h.peerPresence(WEST, "Cy", tablet, ""));
        final List<MUCOccupant> sessions = h.room.getOccupants().stream().filter(occupant -> "Cy".equals(occupant.getNickname()))
            .sorted(java.util.Comparator.comparing(occupant -> occupant.getUserAddress().equals(new JID(CY)) ? 0 : 1)).collect(Collectors.toList());
        assertEquals(2, sessions.size(), "scenario: Cy must be known here with two sessions");
        return sessions;
    }

    private org.xmpp.packet.PacketError.Condition onlyAnswersCondition() {
        final org.xmpp.packet.IQ answer = onlyAnswer();
        return answer.getError() == null ? null : answer.getError().getCondition();
    }

    @Test
    @Tag("fmuc-R88")
    public void testKickIsNotConfirmedByTheLeaveOfAnotherUserUnderTheKickedOccupantsOldNickname() {
        // Arrange: Ada kicks Cy; before WEST handles the kick, Cy is renamed Cyrus there, and another user of WEST takes the nickname Cy.
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        adaKicksCyWithARequest(ada);
        h.receive(nicknameChange("Cy", CY, "Cyrus"));
        h.receive(h.peerPresence(WEST, "Cyrus", CY, ""));
        h.receive(h.peerPresence(WEST, "Cy", "dan@west.example/pad", ""));
        assertNotNull(h.room.occupant("Cyrus"), "scenario: Cy must be renamed: " + h.room.events);
        assertNotNull(h.room.occupant("Cy"), "scenario: another user must hold the nickname Cy: " + h.room.events);

        // Act: the other user leaves under the nickname Cy; then the kicked user leaves.
        h.receive(h.peerLeave(WEST, "Cy", "dan@west.example/pad"));
        final List<org.xmpp.packet.Packet> afterTheOtherLeft = List.copyOf(answered);
        h.receive(kickNotice(WEST, "Cyrus", CY, actorNick("Ada")));

        // Assert
        assertAll(
            () -> assertTrue(afterTheOtherLeft.isEmpty(), "the kick is not confirmed by the leave of a user whom it did not name: " + FMUCTestHarness.describe(afterTheOtherLeft)),
            () -> assertEquals(org.xmpp.packet.IQ.Type.result, onlyAnswer().getType(), "it is confirmed when the kicked user leaves, under its new nickname"));
    }

    @Test
    @Tag("fmuc-R88")
    public void testKickOfOneSessionIsConfirmedWhenThatSessionLeavesAlthoughAnotherKeepsTheNickname() {
        // Arrange: a moderator kicks one session of Cy, by its full address.
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        final List<MUCOccupant> sessions = cyWithTwoSessions("cy@west.example/tablet");
        final FMUCKickAnswer answer = requestAnswer();
        h.handler.kickRemoteOccupant(sessions.get(0), ada, "Out", answer);
        answer.release();

        // Act: WEST reports the kicked session gone.
        h.receive(kickNotice(WEST, "Cy", CY, actorNick("Ada")));

        // Assert
        assertAll(
            () -> assertEquals(org.xmpp.packet.IQ.Type.result, onlyAnswer().getType(), "the request is answered with success once the session that it kicked has left"),
            () -> assertNotNull(h.room.occupant("Cy"), "the other session stays"));
    }

    @Test
    @Tag("fmuc-R88")
    public void testKickWhoseOccupantIsRemovedWithItsLinkIsNotReportedAsCarriedOut() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        adaKicksCyWithARequest(ada);

        // Act: WEST ends the federation, so that its occupants are removed without WEST reporting the kick.
        h.receive(FMUCTestHarness.endNotice(WEST, "<left/>"));
        h.elapse(Duration.ofSeconds(2));

        // Assert
        assertAll(
            () -> assertNull(h.room.occupant("Cy"), "scenario: the occupant must be gone with its link: " + h.room.events),
            () -> assertEquals(org.xmpp.packet.PacketError.Condition.not_allowed, onlyAnswersCondition(),
                "a kick that the occupant's room never confirmed is answered with 'not-allowed'"));
    }

    @Test
    @Tag("fmuc-R88")
    @Tag("fmuc-R81")
    public void testKickIsAnsweredWhenClusteringStopsTheRoomFederating() {
        // Arrange
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        adaKicksCyWithARequest(ada);

        // Act
        h.room.clusteringConfiguredOrStarted = true;
        h.handler.applyConfigurationChanges();
        h.elapse(linkTimeout().plusSeconds(2));

        // Assert
        assertEquals(org.xmpp.packet.PacketError.Condition.not_allowed, onlyAnswersCondition(),
            "a kick that can no longer be confirmed, because clustering stopped the room federating, answers its request with 'not-allowed', once");
    }

    @Test
    @Tag("fmuc-R88")
    public void testRefusalOfTheKickOfTheSecondSessionIsRecognised() {
        // Arrange: one request kicks both sessions of Cy.
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        final String tablet = "cy@west.example/tablet";
        final List<MUCOccupant> sessions = cyWithTwoSessions(tablet);
        final FMUCKickAnswer answer = requestAnswer();
        sessions.forEach(session -> h.handler.kickRemoteOccupant(session, ada, "Out", answer));
        answer.release();
        final Presence second = h.presencesTo(WEST).stream().filter(presence -> isLeaveOf(presence, "Cy") && tablet.equals(FMUCTestHarness.fmucAttribute(presence, "from"))).findFirst().orElseThrow();

        // Act: WEST refuses the kick of the second session only.
        h.receiveError(refusalOf(second));

        // Assert
        assertEquals(org.xmpp.packet.PacketError.Condition.not_allowed, onlyAnswersCondition(), "the request is refused at once");
    }

    @ParameterizedTest(name = "target {0}, {1}")
    @CsvSource({"participant, none", "visitor, none", "moderator, member", "moderator, owner"})
    @Tag("fmuc-R88")
    public void testKickOfARemoteOccupantIsRelayedAndConfirmedWhateverItsRole(final String role, final String affiliation) {
        // Arrange: WEST announces Wes with the role and affiliation that it has there.
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        h.receive(h.peerPresence(WEST, "Wes", "wes@west.example/desk", "", role, affiliation));
        final FMUCKickAnswer answer = requestAnswer();

        // Act
        final boolean relayed = h.handler.kickRemoteOccupant(h.room.occupant("Wes"), ada, "Out", answer);
        answer.release();
        h.receive(kickNotice(WEST, "Wes", "wes@west.example/desk", actorNick("Ada")));

        // Assert
        assertAll(
            () -> assertTrue(relayed, "the kick is relayed: the occupant's own room decides by the affiliation it holds"),
            () -> assertEquals(org.xmpp.packet.IQ.Type.result, onlyAnswer().getType(), "and answered with success once the occupant has left"));
    }

    // --- R87 and R88: a kick passed along a chain, and a kick that crosses a change of nickname -----------------------

    @Test
    @Tag("fmuc-R87")
    @Tag("fmuc-R88")
    public void testRefusalOfAKickPassedToAThirdRoomIsReturnedToTheKickingRoom() {
        // Arrange: Dee is known through EAST; Mo of WEST kicks Dee, and the kick is passed to EAST.
        adaWithModeratorMoOfWest();
        final String dee = h.acceptJoinFrom(EAST, "Dee");
        final String id = FMUCHandler.KICK_ID_PREFIX + "from-west";
        h.receive(kickNotice(WEST, "Dee", dee, actorNick("Mo")).replaceFirst("<presence ", "<presence id='" + id + "' "));
        final Presence passed = kickSentTo(EAST, "Dee");
        h.forget();

        // Act: EAST refuses it.
        h.receiveError(refusalOf(passed));

        // Assert
        final List<Presence> refusals = h.presencesTo(WEST).stream().filter(presence -> presence.getType() == Presence.Type.error).collect(Collectors.toList());
        assertEquals(1, refusals.size(), "the refusal is returned to the room that sent the kick: " + FMUCTestHarness.describe(h.sentTo(WEST)));
        assertAll(
            () -> assertEquals(id, refusals.get(0).getID(), "with the id of that room's kick"),
            () -> assertEquals(new JID(WEST + "/Dee"), refusals.get(0).getTo(), "to the address that its kick came from"),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.inbound(EAST).getPhase(), "a refusal is not a failure of the link"));
    }

    @Test
    @Tag("fmuc-R87")
    @Tag("fmuc-R88")
    public void testKickForAThirdRoomThatCannotBeReachedIsRefusedToTheKickingRoom() {
        // Arrange: Dee is known through EAST, whose link has failed.
        adaWithModeratorMoOfWest();
        final String dee = h.acceptJoinFrom(EAST, "Dee");
        h.inbound(EAST).failure(FMUCCause.PROBE_TIMEOUT, h.now(), FMUCSettings.defaults());
        final String id = FMUCHandler.KICK_ID_PREFIX + "from-west";

        // Act
        h.receive(kickNotice(WEST, "Dee", dee, actorNick("Mo")).replaceFirst("<presence ", "<presence id='" + id + "' "));

        // Assert
        final List<Presence> refusals = h.presencesTo(WEST).stream().filter(presence -> presence.getType() == Presence.Type.error && id.equals(presence.getID())).collect(Collectors.toList());
        assertEquals(1, refusals.size(), "the kick is refused at once to the room that sent it: " + FMUCTestHarness.describe(h.sentTo(WEST)));
    }

    @Test
    @Tag("fmuc-R87")
    @Tag("fmuc-R88")
    public void testKickThatCrossesTheChangeOfNicknameOfALocalOccupantIsRefused() {
        // Arrange: Ada is renamed Ava while WEST's kick of Ada is on its way.
        final MUCOccupant ada = adaWithModeratorMoOfWest();
        h.localRenames(ada, "Ava");
        h.forget();
        final String id = FMUCHandler.KICK_ID_PREFIX + "crossing";

        // Act
        h.receive(kickNotice(WEST, "Ada", localUser("Ada").toString(), actorNick("Mo")).replaceFirst("<presence ", "<presence id='" + id + "' "));

        // Assert
        final List<Presence> refusals = h.presencesTo(WEST).stream().filter(presence -> presence.getType() == Presence.Type.error && id.equals(presence.getID())).collect(Collectors.toList());
        assertAll(
            () -> assertEquals(1, refusals.size(), "the kick is refused at once, so that its moderator does not wait for the link timeout: " + FMUCTestHarness.describe(h.sentTo(WEST))),
            () -> assertNotNull(h.room.occupant("Ava"), "the occupant stays"));
    }
}
