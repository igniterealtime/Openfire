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
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.Role;
import org.jivesoftware.openfire.muc.spi.FMUCFederation.Phase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.DELAY_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.EAST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.FMUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.MUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.MUC_USER_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.STANZA_ID_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.STRANGER;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.endNotice;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.fmuc;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.fmucAttribute;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.fmucs;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.hasFmucChild;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.isEndNotice;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.isJoinRequest;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.isRefusal;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.iq;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.item;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.message;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.parse;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.presence;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.localUser;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.refusal;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.stamp;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.statusCodes;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests of {@link FMUCHandler} against the rules of the FMUC profile
 * (doc/plans/2026-11-28-fmuc-federated-muc-rework.md), written from the rules and from the contracts of the classes
 * around the handler, not from its code.
 *
 * The handler runs on a fake room, with a recording outbox and a clock that the test moves ({@link FMUCTestHarness},
 * which also says how local events and stanzas of other nodes are fed in). The room under test is 'harbour'. 'orchard'
 * (NORTH) is the room that it joins; 'quay' (WEST) and 'mill' (EAST) are rooms that join it.
 *
 * Each test is tagged with the rule that it proves ("fmuc-R10") and with any rule of a later step of the work that it
 * cannot pass without ("fmuc-needs-R57").
 *
 * @author Matthew Vivian
 */
public class FMUCHandlerTest
{
    private static final String BEN = "ben@north.example/desk";
    private static final String CY = "cy@north.example/phone";
    private static final String DEE = "dee@west.example/tablet";
    private static final String EVE = "eve@east.example/phone";
    private static final String UUID_PATTERN = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";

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
    public void createHarness() {
        FMUCTestHarness.setFmucEnabledForServer(true);
        h = new FMUCTestHarness();
    }

    @AfterEach
    public void restoreOccupantLimit() {
        org.jivesoftware.util.JiveGlobals.deleteProperty(FMUCLimits.OCCUPANTS_THROUGH_ONE_NODE.property().getKey());
    }

    /**
     * The phase of the federation with the room that the room under test joins; Not federated when there is none.
     */
    private Phase outboundPhase() {
        final FMUCFederation federation = h.handler.getOutboundFederation();
        return federation == null ? Phase.NOT_FEDERATED : federation.getPhase();
    }

    /**
     * The phase of the federation with a room that joined the room under test; Not federated when there is none.
     */
    private Phase inboundPhase(JID node) {
        final FMUCFederation federation = h.inbound(node);
        return federation == null ? Phase.NOT_FEDERATED : federation.getPhase();
    }

    private static List<String> nicknames(List<FMUCFakeRoom.Entry> entries) {
        return entries.stream().map(entry -> entry.nickname).collect(Collectors.toList());
    }

    private static List<String> bodies(List<? extends Packet> stanzas) {
        return stanzas.stream().filter(Message.class::isInstance).map(stanza -> ((Message) stanza).getBody()).collect(Collectors.toList());
    }

    private List<String> bodiesGivenToRoom() {
        return h.room.given.stream().map(given -> given.message().getBody()).collect(Collectors.toList());
    }

    /**
     * The messages with a body that were sent to a room.
     */
    private List<Message> chatTo(JID node) {
        return h.messagesTo(node).stream().filter(message -> message.getBody() != null).collect(Collectors.toList());
    }

    /**
     * Answers, for the service of a peer server, every probe that the sender of a paced harness wrote after a window
     * of repair stanzas, until no further window is released.
     */
    /**
     * The probes that followed a window of repair stanzas, of those that were sent to a peer server so far.
     */
    private static List<IQ> windowProbesTo(FMUCTestHarness harness, String peerDomain) {
        final List<IQ> result = new ArrayList<>();
        for (final Packet stanza : harness.sent()) {
            if (stanza instanceof IQ && stanza.getID() != null && stanza.getID().startsWith(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX)
                && stanza.getTo() != null && peerDomain.equals(stanza.getTo().getDomain())) {
                result.add((IQ) stanza);
            }
        }
        return result;
    }

    private static void releaseWindows(FMUCTestHarness harness, String peerDomain) {
        final Set<String> answered = new HashSet<>();
        boolean released = true;
        while (released) {
            released = false;
            for (final Packet stanza : harness.sent()) {
                if (stanza instanceof IQ && stanza.getID() != null && stanza.getID().startsWith(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX)
                    && stanza.getTo() != null && peerDomain.equals(stanza.getTo().getDomain()) && answered.add(stanza.getID())) {
                    harness.transmitter.confirm(IQ.createResultIQ((IQ) stanza));
                    released = true;
                }
            }
        }
    }

    /**
     * The messages that carry a subject and no body that were sent to a room.
     */
    private List<Message> subjectsTo(JID node) {
        return h.messagesTo(node).stream().filter(message -> message.getBody() == null && message.getElement().element("subject") != null).collect(Collectors.toList());
    }

    /**
     * The presences sent to a room that are neither end notices nor refusals.
     */
    private List<Presence> occupantPresencesTo(JID node) {
        return h.presencesTo(node).stream().filter(presence -> !isEndNotice(presence) && !isRefusal(presence)).collect(Collectors.toList());
    }

    private static String nicknameOf(Packet stanza) {
        return stanza.getFrom().getResource();
    }

    // ================================================================================================================
    // Establishing a federation: the joining side (R2, R5 to R8, R10 to R14, R76, R79)
    // ================================================================================================================

    @Nested
    public class JoiningSide
    {
        @BeforeEach
        public void configureOutboundPeer() {
            h.room.outboundPeer = NORTH;
        }

        @Test
        @Tag("fmuc-R13")
        public void testJoinRequestAnsweredWithForbiddenEndsTheAttempt() {
            // Arrange
            h.localJoins("Ada");

            // Act: the peer room answers the join request with an error that is not one of the refusals of R55.
            h.receive("<presence type='error' from='" + NORTH + "/Ada' to='" + ROOM + "/Ada'>"
                + "<x xmlns='" + MUC_NS + "'/><fmuc xmlns='" + FMUC_NS + "' from='" + localUser("Ada") + "'/>"
                + "<error type='auth'><forbidden xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></presence>");

            // Assert
            assertEquals(Phase.WAITING, outboundPhase(), "an error in answer to the join request must end the attempt");
        }

        @Test
        @Tag("fmuc-R12")
        public void testPresenceChangeOfTheRequestOccupantDuringTheJoinIsSentInTheCatchUp() {
            // Arrange: Ada's join request is sent, and Ada goes away before the answer completes.
            final MUCOccupant ada = h.localJoins("Ada");
            h.localUpdates(ada, "<show>away</show>");
            h.forget();

            // Act
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(60)));

            // Assert
            assertEquals(Phase.FEDERATED, outboundPhase());
            final List<Presence> sent = occupantPresencesTo(NORTH);
            assertAll(
                () -> assertEquals(1, sent.size(), "the request occupant's changed presence must be sent once the join completes: " + describe(h.sent())),
                () -> assertEquals(Presence.Show.away, sent.get(0).getShow(), "the peer must learn the presence that Ada has now"));
        }

        @Test
        @Tag("fmuc-R12")
        public void testUnchangedRequestOccupantIsNotSentAgainInTheCatchUp() {
            // Arrange
            h.localJoins("Ada");
            h.forget();

            // Act
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(60)));

            // Assert
            assertEquals(Phase.FEDERATED, outboundPhase());
            assertTrue(occupantPresencesTo(NORTH).isEmpty(), "the join request already announced Ada: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R6")
        public void testEmptyRoomSendsNothing() {
            h.handler.applyConfigurationChanges();
            h.elapse(Duration.ofMinutes(10));

            assertAll(
                () -> assertTrue(h.sent().isEmpty(), "a room without occupants must send nothing, however long it waits: " + describe(h.sent())),
                () -> assertEquals(Phase.NOT_FEDERATED, outboundPhase(), "a room without occupants is not federated"));
        }

        @Test
        @Tag("fmuc-R6")
        public void testFirstLocalJoinSendsOneJoinRequest() {
            h.localJoins("Ada");

            assertAll(
                () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "the first user to join must cause exactly one join request: " + describe(h.sent())),
                () -> assertEquals(1, h.sentTo(NORTH).size(), "nothing but the join request may be sent while the join is in progress: " + describe(h.sent())),
                () -> assertEquals(Phase.JOINING, outboundPhase(), "once the join request is sent the federation is Joining"));
        }

        @Test
        @Tag("fmuc-R6")
        public void testSwitchingFederationOnWhileUsersArePresentSendsAJoinRequest() {
            // Arrange
            h.room.federationEnabled = false;
            h.handler.applyConfigurationChanges();
            h.addLocalOccupant("Ada", "");
            h.forget();

            // Act
            h.room.federationEnabled = true;
            h.handler.applyConfigurationChanges();

            // Assert
            assertAll(
                () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "switching federation on for an occupied room must start a federation: " + describe(h.sent())),
                () -> assertEquals(Phase.JOINING, outboundPhase(), "once the join request is sent the federation is Joining"));
        }

        @Test
        @Tag("fmuc-R7")
        public void testJoinRequestIsTheFirstOccupantsOwnPresenceInTheWireFormat() {
            // Act
            h.localJoins("Ada", "<show>away</show><status>Back soon</status>");

            // Assert
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: one join request must be sent: " + describe(h.sent()));
            final Presence request = h.joinRequestsTo(NORTH).get(0);
            assertAll(
                () -> assertEquals(new JID(ROOM + "/Ada"), request.getFrom(), "a join request must come from the occupant's address in the local room"),
                () -> assertEquals(new JID(NORTH + "/Ada"), request.getTo(), "a join request must go to the same nickname in the peer room"),
                () -> assertEquals(Presence.Show.away, request.getShow(), "a join request is the occupant's own presence, with its 'show'"),
                () -> assertEquals("Back soon", request.getStatus(), "a join request is the occupant's own presence, with its 'status'"),
                () -> assertEquals(1, fmucs(request).size(), "a join request must carry exactly one 'fmuc' element"),
                () -> assertEquals(localUser("Ada").toString(), fmucAttribute(request, "from"), "the 'fmuc' element must name the user's real address"),
                () -> assertEquals("true", fmucAttribute(request, "initial"), "a join request must carry the first-join marker"),
                () -> assertEquals(1, request.getElement().elements(org.dom4j.QName.get("x", MUC_USER_NS)).size(), "a join request must carry exactly one 'muc#user' element"),
                () -> assertEquals("participant", item(request).attributeValue("role"), "the item must state the occupant's role"),
                () -> assertEquals("none", item(request).attributeValue("affiliation"), "the item must state the occupant's affiliation"));
        }

        @Test
        @Tag("fmuc-R7")
        @Tag("fmuc-needs-R26")
        public void testJoinRequestCarriesTheTimeItWasAccepted() {
            h.clock.advance(Duration.ofMillis(120));

            h.localJoins("Ada");

            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: one join request must be sent: " + describe(h.sent()));
            final String stamp = fmucAttribute(h.joinRequestsTo(NORTH).get(0), "sync_stamp");
            assertAll(
                () -> assertNotNull(stamp, "a join request must carry 'sync_stamp'"),
                () -> assertEquals(h.now(), Instant.parse(stamp), "'sync_stamp' must be the time, by this node's clock, at which the room accepted the presence"));
        }

        @Test
        @Tag("fmuc-R7")
        public void testJoinRequestShowsTheRealAddressInTheItemOnlyWhenTheRoomIsNotSemiAnonymous() {
            // Arrange, Act
            h.room.semiAnonymous = true;
            h.localJoins("Ada");
            final FMUCTestHarness open = new FMUCTestHarness();
            open.room.outboundPeer = NORTH;
            open.room.semiAnonymous = false;
            open.localJoins("Ada");

            // Assert
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: the semi-anonymous room must send a join request");
            assertEquals(1, open.joinRequestsTo(NORTH).size(), "scenario: the room that is not anonymous must send a join request");
            assertAll(
                () -> assertNull(item(h.joinRequestsTo(NORTH).get(0)).attributeValue("jid"), "a semi-anonymous room must not put the real address in the 'muc#user' item"),
                () -> assertEquals(localUser("Ada").toString(), fmucAttribute(h.joinRequestsTo(NORTH).get(0), "from"), "'fmuc from' always carries the real address between nodes"),
                () -> assertEquals(localUser("Ada").toString(), item(open.joinRequestsTo(NORTH).get(0)).attributeValue("jid"), "a room that is not semi-anonymous puts the real address in the 'muc#user' item"));
        }

        @Test
        @Tag("fmuc-R7")
        public void testOneJoinRequestIsSentForEachAttempt() {
            h.localJoins("Ada");

            h.localJoins("Bea");
            h.localJoins("Col");
            h.elapse(h.settings.get().joinTimeout().minusSeconds(5));

            assertEquals(1, h.joinRequestsTo(NORTH).size(), "users who join while a join is in progress must not cause further join requests: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R8")
        public void testLocalJoinDoesNotWaitForTheFederation() {
            final MUCOccupant ada = h.addLocalOccupant("Ada", "");

            final Future<?> join = h.handler.join(ada);
            final Future<?> presence = h.handler.propagate(ada.getPresence(), ada);

            assertAll(
                () -> assertTrue(join.isDone(), "a user who joins is admitted at once: the join must not wait for the peer's answer"),
                () -> assertTrue(presence.isDone(), "the user's presence is broadcast at once: it must not wait for the peer"),
                () -> assertEquals(Phase.JOINING, outboundPhase(), "the peer has not answered, so the federation is still Joining"));
        }

        @Test
        @Tag("fmuc-R8")
        public void testLocalMessageDoesNotWaitWhileTheFederationIsDown() {
            final MUCOccupant ada = h.localJoins("Ada");
            h.receive(refusal(NORTH, "No."));

            final Future<?> message = h.handler.propagate(FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada' id='m1'><body>Hello</body></message>"), ada);

            assertTrue(message.isDone(), "the room works as an ordinary room whatever the state of the federation: a message must not wait");
        }

        @Test
        @Tag("xep-C34")
        @DisplayName("C34: a message of a local occupant is sent to the live peer and handed back at once, without waiting for the peer")
        public void testLocalMessageDoesNotWaitForALivePeer() {
            // Arrange: a complete federation, in which the peer has sent nothing since the join
            final MUCOccupant ada = h.federateWithNorth();

            // Act
            final Future<?> message = h.handler.propagate(FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada' id='m1'><body>Hello</body></message>"), ada);

            // Assert
            assertAll(
                () -> assertTrue(message.isDone(), "the room delivers its own user's message locally at once: the call returns, and the room broadcasts, without waiting for anything from the peer"),
                () -> assertEquals(1, chatTo(NORTH).size(), "the message is sent to the live peer in the same call: " + describe(h.sentTo(NORTH))));
        }

        @Test
        @Tag("fmuc-R10")
        public void testJoinCompletesOnTheSubjectFromThePeersBareAddress() {
            // Arrange
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, "<status>In a meeting</status>", "moderator", "owner"));
            h.receive(h.peerPresence(NORTH, "Cy", CY, ""));
            final Phase beforeSubject = outboundPhase();
            final int admittedBeforeSubject = h.room.admitted.size();

            // Act
            h.receive(h.joinSubject(NORTH, "Site link trials", START.minusSeconds(3600)));

            // Assert
            assertAll(
                () -> assertEquals(Phase.JOINING, beforeSubject, "the join is not complete before the subject of the answer has arrived"),
                () -> assertEquals(0, admittedBeforeSubject, "nothing of the answer may be shown to occupants before it is complete"),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "the subject from the peer's bare address completes the join"),
                () -> assertEquals(List.of("Ben", "Cy"), h.room.nicknamesThrough(NORTH), "the occupants of the answer must be admitted, each known through the peer"));
        }

        @Test
        @Tag("fmuc-R10")
        public void testOccupantOfTheAnswerIsAdmittedAsAnnounced() {
            // Arrange, Act
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, "<status>In a meeting</status>", "moderator", "owner"));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertEquals(List.of("Ben"), nicknames(h.room.admitted), "scenario: Ben must be admitted");
            final FMUCFakeRoom.Entry ben = h.room.admitted.get(0);
            assertAll(
                () -> assertEquals(NORTH, ben.node, "the room must record the node through which the occupant is known"),
                () -> assertEquals(new JID(BEN), ben.user, "the occupant's real address is the one in 'fmuc from'"),
                () -> assertEquals(Role.moderator, ben.role, "the occupant must be admitted with the announced role"),
                () -> assertEquals(Affiliation.owner, ben.affiliation, "the occupant must be admitted with the announced affiliation"),
                () -> assertEquals("In a meeting", ben.presence.getStatus(), "the occupant must be admitted with its current presence"));
        }

        @Test
        @Tag("fmuc-R10")
        public void testJoinCompletesOnASubjectThatCarriesADelay() {
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));

            h.receive("<message type='groupchat' from='" + NORTH + "/Ben' to='" + ROOM + "'><subject>Site link trials</subject>"
                + "<delay xmlns='" + DELAY_NS + "' from='" + NORTH + "' stamp='2026-11-27T16:40:00.000Z'/>"
                + "<fmuc xmlns='" + FMUC_NS + "' from='" + BEN + "' sync_stamp='2026-11-27T16:40:00.000Z'/></message>");

            assertEquals(Phase.FEDERATED, outboundPhase(), "a subject message that carries a delay completes the join, whatever address it comes from");
        }

        @Test
        @Tag("fmuc-R10")
        public void testLiveSubjectChangeFromAPeerThatSendsTimestampsDoesNotCompleteTheJoin() {
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));

            h.receive(h.peerSubject(NORTH, "Ben", BEN, "Changed while you were joining", h.now()));
            final Phase afterLiveChange = outboundPhase();
            h.receive(h.joinSubject(NORTH, "Site link trials", START.minusSeconds(3600)));

            assertAll(
                () -> assertEquals(Phase.JOINING, afterLiveChange, "from a peer that sends timestamps, a subject from an occupant's address without a delay is a live change and does not complete the join"),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "the subject from the bare address then completes the join"));
        }

        @Test
        @Tag("fmuc-R10")
        public void testFirstSubjectCompletesTheJoinWithAPeerThatSendsNoTimestamps() {
            h.localJoins("Ada");
            h.receive("<presence from='" + NORTH + "/Ben' to='" + ROOM + "'><fmuc xmlns='" + FMUC_NS + "' from='" + BEN + "'/>"
                + FMUCTestHarness.item("participant", "none", BEN) + "</presence>");

            h.receive(h.peerSubject(NORTH, "Ben", BEN, "The subject of a peer that implements the published XEP", null));

            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "from a peer none of whose stanzas carried 'sync_stamp', the first subject message completes the join"),
                () -> assertEquals(List.of("Ben"), h.room.nicknamesThrough(NORTH), "the occupants of the answer must be admitted"));
        }

        @Test
        @Tag("fmuc-R10")
        public void testEchoOfAnOccupantThatTheJoiningNodeContributedIsIgnored() {
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ada", localUser("Ada").toString(), ""));
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));

            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            assertAll(
                () -> assertEquals(List.of("Ben"), nicknames(h.room.admitted), "a presence in the answer that names an occupant the joining node itself contributed must be ignored"),
                () -> assertEquals(2, h.room.getOccupants().size(), "the room must hold Ada once, and Ben"),
                () -> assertTrue(h.room.removed.isEmpty() && h.room.removedForConflict.isEmpty(), "the echo must not remove anyone"));
        }

        @Test
        @Tag("fmuc-R10")
        @Tag("fmuc-R13")
        public void testAnswerThatDoesNotCompleteIsDiscarded() {
            // Arrange
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));

            // Act
            h.elapse(h.settings.get().joinTimeout().plusSeconds(2));
            final Phase afterTimeout = outboundPhase();
            h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(2));
            h.receive(h.peerPresence(NORTH, "Cy", CY, ""));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertAll(
                () -> assertEquals(Phase.WAITING, afterTimeout, "without a complete answer within the join timeout the room is Waiting"),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "scenario: the second attempt must complete"),
                () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(NORTH), "the partial answer of the first attempt must have been discarded: only the occupants of the complete answer are admitted"));
        }

        @Test
        @Tag("fmuc-R11")
        public void testNothingOfTheAnswerGoesBackToTheJoinedNode() {
            h.localJoins("Ada");
            h.forget();
            h.receive(h.peerPresence(NORTH, "Ben", BEN, "<status>In a meeting</status>"));
            h.receive(h.peerPresence(NORTH, "Cy", CY, ""));
            h.receive(h.joinSubject(NORTH, "Site link trials", START.minusSeconds(3600)));

            final List<Packet> back = h.stanzasTo(NORTH);

            assertTrue(back.stream().noneMatch(stanza -> BEN.equals(fmucAttribute(stanza, "from")) || CY.equals(fmucAttribute(stanza, "from")) || stanza.toXML().contains("Site link trials")),
                "the traffic generated by the join answer must not be sent back to the joined room: " + describe(back));
        }

        @Test
        @Tag("fmuc-R11")
        public void testFmucPayloadIsNotPassedThroughToTheRoom() {
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, "<status>In a meeting</status>"));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            assertEquals(List.of("Ben"), nicknames(h.room.admitted), "scenario: Ben must be admitted");
            assertFalse(h.room.admitted.get(0).presence.toXML().contains(FMUC_NS), "the presence that the room shows to local clients must not carry the 'fmuc' payload");
        }

        @Test
        @Tag("fmuc-R12")
        public void testNothingButTheRequestIsSentWhileTheJoinIsInProgress() {
            final MUCOccupant ada = h.localJoins("Ada");
            h.forget();

            h.localJoins("Bea", "<status>Here</status>");
            h.localUpdates(ada, "<show>dnd</show>");
            h.localSays(ada, "m1", "Hello");

            assertTrue(h.sentTo(NORTH).isEmpty(), "while a join is in progress nothing is sent to the peer: " + describe(h.sentTo(NORTH)));
        }

        @Test
        @Tag("fmuc-R12")
        public void testJoiningNodeCatchesThePeerUpWithItsOtherOccupants() {
            // Arrange
            h.localJoins("Ada");
            h.localJoins("Bea", "<status>Here</status>");
            h.forget();

            // Act
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            final List<Presence> sent = occupantPresencesTo(NORTH);
            assertEquals(1, sent.size(), "straight after the join, the current presence of every other contributed occupant must be sent, and none for the request's occupant, who was announced by the request: " + describe(h.sentTo(NORTH)));
            assertAll(
                () -> assertEquals(new JID(ROOM + "/Bea"), sent.get(0).getFrom(), "the presence must come from the occupant's address in the local room"),
                () -> assertEquals(new JID(NORTH + "/Bea"), sent.get(0).getTo(), "a joining node sends an occupant's presence to that nickname in the joined room"),
                () -> assertNull(sent.get(0).getType(), "the presence of an occupant who is present is an available presence"),
                () -> assertEquals("Here", sent.get(0).getStatus(), "the presence must be the occupant's current presence"),
                () -> assertEquals(localUser("Bea").toString(), fmucAttribute(sent.get(0), "from"), "the 'fmuc' element must name the user's real address"));
        }

        @Test
        @Tag("fmuc-R12")
        public void testJoiningNodeFirstAnnouncesThatTheRequestsOccupantHasLeft() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            h.localJoins("Bea");
            h.localLeaves(ada);
            h.forget();

            // Act
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            final List<Presence> sent = occupantPresencesTo(NORTH);
            assertEquals(2, sent.size(), "after the join: an unavailable presence for the request's occupant, who left meanwhile, and the presence of the other occupant: " + describe(h.sentTo(NORTH)));
            assertAll(
                () -> assertEquals("Ada", nicknameOf(sent.get(0)), "the leave of the request's occupant must be sent first"),
                () -> assertEquals(Presence.Type.unavailable, sent.get(0).getType(), "the request's occupant has left: its presence must be unavailable"),
                () -> assertEquals("Bea", nicknameOf(sent.get(1)), "the presence of the other contributed occupant follows"),
                () -> assertNull(sent.get(1).getType(), "the other occupant is present"),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "the federation stands: a contributed occupant is left"));
        }

        @Test
        @Tag("fmuc-R12")
        @Tag("fmuc-needs-R54")
        public void testProbeFollowsTheCatchUp() {
            h.localJoins("Ada");
            h.localJoins("Bea");
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            final boolean probedAtOnce = !h.probesTo(NORTH).isEmpty();
            h.elapse(h.settings.get().confirmDelay().plusSeconds(2));

            assertAll(
                () -> assertFalse(probedAtOnce, "the probe follows after the confirmation delay, so that the peer receives it after the catch-up"),
                () -> assertEquals(1, h.probesTo(NORTH).size(), "a probe must follow the catch-up after the confirmation delay: " + describe(h.sentTo(NORTH))));
        }

        @Test
        @Tag("fmuc-R13")
        public void testRefusalLeavesTheRoomWaitingAndItsUsersUntold() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            h.forget();

            // Act
            h.receive(refusal(NORTH, "This room does not permit harbour to join it."));

            // Assert
            assertAll(
                () -> assertEquals(Phase.WAITING, outboundPhase(), "after a refusal the room is Waiting"),
                () -> assertTrue(h.room.events.isEmpty(), "a refusal changes nothing in the room: " + h.room.events),
                () -> assertTrue(h.room.entry(ada).sentDirectly.isEmpty(), "the users of the room are told nothing about a refusal"),
                () -> assertTrue(h.sent().isEmpty(), "nothing is sent in answer to a refusal: " + describe(h.sent())),
                () -> assertEquals(1, h.room.getOccupants().size(), "the room keeps working as an ordinary room: its user stays"));
        }

        @Test
        @Tag("fmuc-R13")
        public void testSilenceLeavesTheRoomWaitingAfterTheJoinTimeout() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            h.forget();

            // Act
            h.elapse(h.settings.get().joinTimeout().minusSeconds(2));
            final Phase early = outboundPhase();
            h.elapse(Duration.ofSeconds(4));

            // Assert
            assertAll(
                () -> assertEquals(Phase.JOINING, early, "the join has the whole join timeout to complete"),
                () -> assertEquals(Phase.WAITING, outboundPhase(), "without a complete answer within the join timeout the room is Waiting"),
                () -> assertTrue(h.room.events.isEmpty(), "a join that times out changes nothing in the room: " + h.room.events),
                () -> assertTrue(h.room.entry(ada).sentDirectly.isEmpty(), "the users of the room are told nothing about a join that timed out"));
        }

        @ParameterizedTest
        @EnumSource(value = PacketError.Condition.class, names = {"remote_server_not_found", "remote_server_timeout", "service_unavailable", "recipient_unavailable"})
        @Tag("fmuc-R13")
        @Tag("fmuc-needs-R55")
        public void testJoinRequestReturnedWithADeliveryErrorLeavesTheRoomWaitingAtOnce(PacketError.Condition condition) {
            h.localJoins("Ada");
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: one join request must be sent");

            h.returnUndelivered(h.joinRequestsTo(NORTH).get(0), condition);

            assertEquals(Phase.WAITING, outboundPhase(), "a join request that is returned with the delivery error " + condition + " has failed: the room is Waiting without waiting for the join timeout");
        }

        @Test
        @Tag("fmuc-R14")
        public void testWaitingRoomTriesAgainAfterTheRetryIntervalWhichDoubles() {
            // Arrange
            h.localJoins("Ada");
            h.receive(refusal(NORTH, "No."));
            h.forget();

            // Act
            h.elapse(h.settings.get().retryInitial().minusSeconds(2));
            final int early = h.joinRequestsTo(NORTH).size();
            h.elapse(Duration.ofSeconds(4));
            final int afterFirstInterval = h.joinRequestsTo(NORTH).size();
            h.receive(refusal(NORTH, "No."));
            h.forget();
            h.elapse(h.settings.get().retryInitial().multipliedBy(2).minusSeconds(2));
            final int earlySecond = h.joinRequestsTo(NORTH).size();
            h.elapse(Duration.ofSeconds(4));

            // Assert
            assertAll(
                () -> assertEquals(0, early, "no new attempt may be made before the initial retry interval has passed"),
                () -> assertEquals(1, afterFirstInterval, "a new join request must be sent once the initial retry interval has passed"),
                () -> assertEquals(0, earlySecond, "after a second failure the interval is doubled"),
                () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "a new join request must be sent once the doubled interval has passed"),
                () -> assertEquals("true", fmucAttribute(h.joinRequestsTo(NORTH).get(0), "initial"), "every join request carries the first-join marker"));
        }

        @Test
        @Tag("fmuc-R14")
        public void testRetriesGoOnForAsLongAsTheRoomHasAContributedOccupant() {
            h.localJoins("Ada");
            h.forget();

            h.elapse(Duration.ofMinutes(10));
            final int probes = h.probesTo(NORTH).size();
            final int requestsIntoSilence = h.joinRequestsTo(NORTH).size();
            h.forget();
            h.elapseUntilProbeIsAnswered(NORTH, Duration.ofMinutes(2));

            assertAll(
                () -> assertTrue(probes >= 5, "a room whose join is never answered must keep trying for as long as it has an occupant: it probes the silent link again and again, but sent only " + probes + " probes in ten minutes"),
                () -> assertEquals(0, requestsIntoSilence, "a join request is not repeated into a link from which nothing is heard"),
                () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "once a probe is answered the room asks to join again: " + describe(h.sent())));
        }

        @Test
        @Tag("fmuc-R14")
        public void testRetriedRequestIsForAnOccupantWhoIsStillPresent() {
            final MUCOccupant ada = h.localJoins("Ada");
            h.localJoins("Bea");
            h.receive(refusal(NORTH, "No."));
            h.localLeaves(ada);
            h.forget();

            h.elapse(h.settings.get().retryInitial().plusSeconds(2));

            assertEquals(1, h.joinRequestsTo(NORTH).size(), "the room still has a contributed occupant, so it must try again: " + describe(h.sent()));
            assertEquals("Bea", nicknameOf(h.joinRequestsTo(NORTH).get(0)), "the new request must be the presence of an occupant who is in the room");
        }

        @Test
        @Tag("fmuc-R14")
        public void testChangeToTheFederationSettingsCausesAnImmediateAttempt() {
            h.localJoins("Ada");
            h.receive(refusal(NORTH, "No."));
            h.receive(refusal(NORTH, "No."));
            h.forget();

            h.room.permittedNodes.add(WEST);
            h.handler.applyConfigurationChanges();

            assertEquals(1, h.joinRequestsTo(NORTH).size(), "a change to the room's federation settings must cause an attempt at once, without waiting for the retry interval: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R2")
        public void testRoomDoesNotFederateWithItself() {
            h.room.outboundPeer = ROOM;

            h.localJoins("Ada");
            h.elapse(Duration.ofMinutes(2));

            assertAll(
                () -> assertTrue(h.sent().isEmpty(), "a room that is configured to join itself must send nothing: " + describe(h.sent())),
                () -> assertNotEquals(Phase.JOINING, outboundPhase(), "a room must not try to join itself"),
                () -> assertNotEquals(Phase.FEDERATED, outboundPhase(), "a room must not federate with itself"));
        }

        @Test
        @Tag("fmuc-R2")
        public void testRoomRefusesAJoinFromTheNodeThatItIsConfiguredToJoin() {
            h.room.permittedNodes.add(NORTH);

            h.receive(h.joinRequest(NORTH, "Ben", BEN));

            assertAll(
                () -> assertEquals(1, h.presencesTo(NORTH).stream().filter(FMUCTestHarness::isRefusal).count(), "a join from the room's own outbound peer must be refused: " + describe(h.sent())),
                () -> assertTrue(h.room.admitted.isEmpty(), "the occupant of a refused request must not be admitted"),
                () -> assertEquals(Phase.NOT_FEDERATED, inboundPhase(NORTH), "a refused room is not federated"));
        }

        @Test
        @Tag("fmuc-R5")
        public void testRoomWhoseStoredModeIsPrimaryReplicaDoesNotFederate() {
            h.room.outboundMode = FMUCMode.MasterSlave;

            h.localJoins("Ada");
            h.elapse(Duration.ofMinutes(2));

            assertAll(
                () -> assertTrue(h.sent().isEmpty(), "a room whose stored outbound mode is primary-replica must not federate: " + describe(h.sent())),
                () -> assertNotEquals(Phase.JOINING, outboundPhase(), "no join may be in progress"),
                () -> assertNotEquals(Phase.FEDERATED, outboundPhase(), "the room must not be federated"));
        }

        @Test
        @Tag("fmuc-R5")
        public void testRoomWhoseStoredModeIsPrimaryPrimaryFederates() {
            h.room.outboundMode = FMUCMode.MasterMaster;

            h.localJoins("Ada");

            assertEquals(1, h.joinRequestsTo(NORTH).size(), "a room whose stored outbound mode is primary-primary federates");
        }

        // --- Traffic from the peer while a join is in progress (R76) ---------------------------------------------------

        @Test
        @Tag("fmuc-R76")
        public void testLaterPresenceReplacesWhatThePendingAnswerHoldsForItsAuthor() {
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, "<status>First</status>"));
            h.receive(h.peerPresence(NORTH, "Ben", BEN, "<status>Second</status>"));

            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            assertEquals(List.of("Ben"), nicknames(h.room.admitted), "an author whose presence arrives twice during a join is admitted once");
            assertEquals("Second", h.room.admitted.get(0).presence.getStatus(), "a presence that arrives during a join replaces what the pending answer holds for its author");
        }

        @Test
        @Tag("fmuc-R76")
        public void testUnavailablePresenceRemovesItsAuthorFromThePendingAnswer() {
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.receive(h.peerPresence(NORTH, "Cy", CY, ""));
            h.receive(h.peerLeave(NORTH, "Ben", BEN));

            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            assertAll(
                () -> assertEquals(List.of("Cy"), nicknames(h.room.admitted), "an occupant who left the joined room while the join was in progress must not be admitted"),
                () -> assertTrue(h.room.removed.isEmpty(), "an occupant who was never shown must not be shown as leaving"));
        }

        @Test
        @Tag("fmuc-R76")
        public void testLiveMessageIsHeldAndHandledStraightAfterTheAnswerIsApplied() {
            // Arrange
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-1", "Said while you were joining", UUID.randomUUID().toString()));
            final List<String> eventsBeforeCompletion = new ArrayList<>(h.room.events);

            // Act
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertAll(
                () -> assertTrue(eventsBeforeCompletion.isEmpty(), "nothing is shown to occupants before the join completes: " + eventsBeforeCompletion),
                () -> assertEquals(List.of("Said while you were joining"), bodiesGivenToRoom(), "a live message that arrived during the join must be delivered once the answer is applied"),
                () -> assertTrue(h.room.events.indexOf("admit Ben") >= 0 && h.room.events.indexOf("admit Ben") < h.room.events.indexOf("deliver Said while you were joining"),
                    "the answer is applied first and the held message is handled after it: " + h.room.events));
        }

        @Test
        @Tag("fmuc-R76")
        public void testHeldLiveMessagesAreHandledInOrderOfArrival() {
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-1", "one", UUID.randomUUID().toString()));
            h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-2", "two", UUID.randomUUID().toString()));
            h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-3", "three", UUID.randomUUID().toString()));

            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            assertEquals(List.of("one", "two", "three"), bodiesGivenToRoom(), "live messages held during a join are handled in order of arrival");
        }

        @Test
        @Tag("fmuc-R76")
        @Tag("fmuc-needs-R36")
        public void testDelayedMessageThatArrivesDuringAJoinIsPartOfTheHistoryOfTheAnswer() {
            h.localJoins("Ada");
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "m-0", "Said an hour ago", UUID.randomUUID().toString(), START.minusSeconds(3600)));
            final int givenBeforeCompletion = h.room.given.size();

            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(7200)));

            assertAll(
                () -> assertEquals(0, givenBeforeCompletion, "history is kept aside until the answer is complete"),
                () -> assertEquals(List.of("Said an hour ago"), bodiesGivenToRoom(), "a message with a delay that arrives during a join is part of the answer's history"));
        }

        @Test
        @Tag("fmuc-R76")
        @Tag("fmuc-needs-R34")
        public void testLiveSubjectChangeDuringAJoinIsAppliedAfterTheSubjectOfTheAnswer() {
            // Arrange
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, "", "moderator", "owner"));
            h.receive(h.peerSubject(NORTH, "Ben", BEN, "Changed while you were joining", h.now()));
            final int appliedBeforeCompletion = h.room.appliedSubjects.size();

            // Act
            h.receive(h.joinSubject(NORTH, "The subject at the join", START.minusSeconds(3600)));

            // Assert
            assertAll(
                () -> assertEquals(0, appliedBeforeCompletion, "nothing is shown to occupants before the join completes"),
                () -> assertEquals(List.of("The subject at the join", "Changed while you were joining"), h.room.appliedSubjects.stream().map(applied -> applied.subject().getSubject()).collect(Collectors.toList()),
                    "the subject of the answer is applied, and the live change that was held is handled straight after it"));
        }

        // --- Limits (R79) ---------------------------------------------------------------------------------------------

        @Test
        @Tag("fmuc-R79")
        public void testPendingAnswerWithMorePresencesThanTheLimitOnRemoteOccupantsFailsTheJoin() {
            // Arrange
            FMUCLimits.OCCUPANTS_THROUGH_ONE_NODE.property().setValue(1000);
            h.localJoins("Ada");

            // Act
            for (int i = 0; i < 1001; i++) {
                h.receive(h.peerPresence(NORTH, "Guest" + i, "guest" + i + "@north.example/x", ""));
            }
            final Phase afterTooMany = outboundPhase();
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertAll(
                () -> assertEquals(Phase.WAITING, afterTooMany, "a pending answer that grows beyond 1000 presences is discarded and the join has failed"),
                () -> assertTrue(h.room.admitted.isEmpty(), "nothing of a discarded answer may be admitted, also when its subject arrives afterwards"));
        }

        @Test
        @Tag("fmuc-R79")
        public void testPendingAnswerMayHoldAsManyPresencesAsTheLimitOnRemoteOccupants() {
            FMUCLimits.OCCUPANTS_THROUGH_ONE_NODE.property().setValue(1000);
            h.localJoins("Ada");

            for (int i = 0; i < 1000; i++) {
                h.receive(h.peerPresence(NORTH, "Guest" + i, "guest" + i + "@north.example/x", ""));
            }
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "an answer with 1000 occupants is within the limit"),
                () -> assertEquals(1000, h.room.admitted.size(), "all 1000 occupants of the answer must be admitted"));
        }

        @Test
        @Tag("fmuc-R79")
        public void testPendingAnswerWithMoreHistoryThanTheRoomKeepsTrimsTheOldestAndCompletesTheJoin() {
            // Arrange
            h.room.historyLimit = 25;
            h.localJoins("Ada");

            // Act
            for (int i = 0; i < 26; i++) {
                h.receive(h.peerHistory(NORTH, "Ben", BEN, "old-" + i, "history " + i, UUID.randomUUID().toString(), START.minusSeconds(3600 - i)));
            }
            final Phase afterTooMany = outboundPhase();
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(7200)));

            // Assert
            final List<String> newest = new ArrayList<>();
            for (int i = 1; i < 26; i++) {
                newest.add("history " + i);
            }
            final List<String> given = bodiesGivenToRoom();
            assertAll(
                () -> assertNotEquals(Phase.WAITING, afterTooMany, "history beyond what the room keeps does not fail the join"),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "the join completes on the subject of an answer that held more history than the room keeps"),
                () -> assertEquals(25, given.size(), "the room is given no more history than it keeps: " + given),
                () -> assertFalse(given.contains("history 0"), "the oldest message beyond what the room keeps is discarded: " + given),
                () -> assertTrue(given.containsAll(newest), "the newest messages, as many as the room keeps, are given to the room: " + given));
        }

        @Test
        @Tag("fmuc-R79")
        public void testPendingAnswerMayHoldAsMuchHistoryAsTheRoomKeeps() {
            h.room.historyLimit = 25;
            h.localJoins("Ada");

            for (int i = 0; i < 25; i++) {
                h.receive(h.peerHistory(NORTH, "Ben", BEN, "old-" + i, "history " + i, UUID.randomUUID().toString(), START.minusSeconds(3600 - i)));
            }
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(7200)));

            assertEquals(Phase.FEDERATED, outboundPhase(), "an answer with as many messages as the room's history keeps is within the limit");
        }

        @Test
        @Tag("fmuc-R79")
        public void testMoreThanAHundredLiveStanzasHeldDuringAJoinFailTheJoin() {
            // Arrange
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));

            // Act
            for (int i = 0; i < 101; i++) {
                h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-" + i, "live " + i, UUID.randomUUID().toString()));
            }
            final Phase afterTooMany = outboundPhase();
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertAll(
                () -> assertEquals(Phase.WAITING, afterTooMany, "a pending answer that holds more than 100 live stanzas is discarded and the join has failed"),
                () -> assertTrue(h.room.given.isEmpty(), "none of the held messages of a discarded answer may be delivered"),
                () -> assertTrue(h.room.admitted.isEmpty(), "nothing of a discarded answer may be admitted"));
        }

        @Test
        @Tag("fmuc-R79")
        public void testAHundredLiveStanzasMayBeHeldDuringAJoin() {
            // Arrange
            h.localJoins("Ada");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));

            // Act
            for (int i = 0; i < 100; i++) {
                h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-" + i, "live " + i, UUID.randomUUID().toString()));
            }
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "100 live stanzas held during a join are within the limit"),
                () -> assertEquals(100, h.room.given.size(), "all 100 held messages must be delivered once the answer is applied"));
        }
    }

    // ================================================================================================================
    // Establishing a federation: the joined side (R3, R4, R9, R15, R16, R79)
    // ================================================================================================================

    @Nested
    public class JoinedSide
    {
        @Test
        @Tag("fmuc-R2")
        public void testBecomingTheOutboundPeerOfAJoinedNodeEndsItsInboundFederation() {
            // Arrange: NORTH has joined this room, which has an occupant of its own.
            h.localJoins("Ada");
            h.acceptJoinFrom(NORTH, "Ben");
            h.forget();

            // Act: this room is configured to join NORTH.
            h.room.outboundPeer = NORTH;
            h.handler.applyConfigurationChanges();

            // Assert: a room cannot be both joined by its outbound peer and joining it; NORTH's live traffic would be
            // taken as part of the answer to this room's own join request.
            assertAll(
                () -> assertTrue(h.handler.getInboundFederations().stream().noneMatch(f -> f.getPeer().equals(NORTH)), "the inbound federation with the room to join must end"),
                () -> assertTrue(h.presencesTo(NORTH).stream().anyMatch(FMUCTestHarness::isEndNotice), "NORTH must be told that its federation ended: " + describe(h.sent())),
                () -> assertEquals(List.of("Ben"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "the occupants known through NORTH's inbound federation are removed"),
                () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "the room asks to join NORTH: " + describe(h.sent())));
        }

        @Test
        @Tag("fmuc-R3")
        public void testJoinFromAPermittedRoomIsAccepted() {
            h.room.permittedNodes.add(WEST);

            h.receive(h.joinRequest(WEST, "Dee", DEE));

            assertAll(
                () -> assertEquals(Phase.FEDERATED, inboundPhase(WEST), "a join request from a permitted room makes that room federated"),
                () -> assertEquals(List.of("Dee"), h.room.nicknamesThrough(WEST), "the occupant of the request must be admitted, known through the joining node"),
                () -> assertTrue(h.sentTo(WEST).stream().noneMatch(FMUCTestHarness::isRefusal), "a permitted room must not be refused: " + describe(h.sentTo(WEST))));
        }

        @Test
        @Tag("fmuc-R3")
        public void testJoinFromARoomThatIsNotOnTheListIsRefused() {
            // Arrange
            h.room.permittedNodes.add(EAST);
            h.addLocalOccupant("Ada", "<status>Private</status>");
            h.room.store(FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada' id='m1'><body>For permitted rooms only</body></message>"));

            // Act
            h.receive(h.joinRequest(WEST, "Dee", DEE));

            // Assert
            assertAll(
                () -> assertEquals(1, h.sentTo(WEST).size(), "a room that is not permitted must be sent the refusal and nothing else: no occupants, no history, no subject: " + describe(h.sentTo(WEST))),
                () -> assertTrue(isRefusal(h.sentTo(WEST).get(0)), "a room that is not permitted must be refused: " + describe(h.sentTo(WEST))),
                () -> assertTrue(h.room.admitted.isEmpty(), "the occupant of a refused request must not be admitted"),
                () -> assertEquals(Phase.NOT_FEDERATED, inboundPhase(WEST), "a refused room is not federated"));
        }

        @Test
        @Tag("fmuc-R3")
        public void testUnsetListPermitsNoRoom() {
            h.room.permittedNodes = null;

            h.receive(h.joinRequest(WEST, "Dee", DEE));

            assertAll(
                () -> assertEquals(1, h.sentTo(WEST).stream().filter(FMUCTestHarness::isRefusal).count(), "an unset list permits no room: the request must be refused: " + describe(h.sentTo(WEST))),
                () -> assertTrue(h.room.admitted.isEmpty(), "the occupant of a refused request must not be admitted"),
                () -> assertEquals(Phase.NOT_FEDERATED, inboundPhase(WEST), "a refused room is not federated"));
        }

        @Test
        @Tag("fmuc-R3")
        public void testEmptyListPermitsNoRoom() {
            h.room.permittedNodes.clear();

            h.receive(h.joinRequest(WEST, "Dee", DEE));

            assertAll(
                () -> assertEquals(1, h.sentTo(WEST).stream().filter(FMUCTestHarness::isRefusal).count(), "an empty list permits no room: the request must be refused: " + describe(h.sentTo(WEST))),
                () -> assertTrue(h.room.admitted.isEmpty(), "the occupant of a refused request must not be admitted"));
        }

        @Test
        @Tag("fmuc-R3")
        public void testPermissionIsDecidedByTheBareAddressOfTheRoomNotByItsDomain() {
            h.room.permittedNodes.add(new JID("other-room@" + WEST.getDomain()));

            h.receive(h.joinRequest(WEST, "Dee", DEE));

            assertAll(
                () -> assertEquals(1, h.sentTo(WEST).stream().filter(FMUCTestHarness::isRefusal).count(), "another room of a permitted room's service is not permitted: " + describe(h.sentTo(WEST))),
                () -> assertTrue(h.room.admitted.isEmpty(), "the occupant of a refused request must not be admitted"));
        }

        @Test
        @Tag("fmuc-R3")
        public void testRefusedRoomCannotPostIntoTheRoom() {
            h.receive(h.joinRequest(WEST, "Dee", DEE));
            h.forget();

            h.receive(h.peerMessage(WEST, "Dee", DEE, "m-1", "Let me in anyway", UUID.randomUUID().toString()));
            h.receive(h.peerPresence(WEST, "Dee", DEE, ""));

            assertTrue(h.room.events.isEmpty(), "a room that was refused must not be able to post into the room or add an occupant to it: " + h.room.events);
        }

        @Test
        @Tag("fmuc-R4")
        public void testRefusalIsOnePresenceBetweenBareAddressesWithAReason() {
            h.receive(h.joinRequest(WEST, "Dee", DEE));

            assertEquals(1, h.sent().size(), "a join request that may not be accepted is answered with one presence: " + describe(h.sent()));
            final Packet refusal = h.sent().get(0);
            assertAll(
                () -> assertTrue(refusal instanceof Presence, "a refusal is a presence"),
                () -> assertEquals(ROOM, refusal.getFrom(), "a refusal comes from the room's bare address"),
                () -> assertEquals(WEST, refusal.getTo(), "a refusal goes to the joining room's bare address, not to the full address the request came from"),
                () -> assertNotNull(fmuc(refusal).element("reject"), "a refusal carries 'reject'"),
                () -> assertFalse(fmuc(refusal).elementText("reject").isBlank(), "a refusal carries a reason"));
        }

        @Test
        @Tag("fmuc-R9")
        public void testAnswerIsTheOccupantsThenTheSubjectAllToTheJoiningRoomsBareAddress() {
            // Arrange
            h.addLocalOccupant("Ada", "<status>At my desk</status>");
            h.acceptJoinFrom(EAST, "Eve");
            h.room.subject = FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada'><subject>Site link trials</subject></message>");
            h.room.subjectTime = START.minusSeconds(600);
            h.room.permittedNodes.add(WEST);

            // Act
            h.receive(h.joinRequest(WEST, "Dee", DEE));

            // Assert
            final List<Packet> answer = h.stanzasTo(WEST);
            final List<Presence> presences = occupantPresencesTo(WEST);
            assertEquals(3, answer.size(), "with no history, the answer is one presence for each of the two occupants and the subject: " + describe(answer));
            final Packet last = answer.get(answer.size() - 1);
            assertAll(
                () -> assertTrue(answer.stream().allMatch(stanza -> WEST.equals(stanza.getTo())), "every stanza of the answer goes to the joining room's bare address: " + describe(answer)),
                () -> assertEquals(List.of("Ada", "Eve"), presences.stream().map(FMUCHandlerTest::nicknameOf).sorted().collect(Collectors.toList()), "one presence for each occupant that is not known through the joining node"),
                () -> assertTrue(answer.get(0) instanceof Presence && answer.get(1) instanceof Presence, "the occupants come before the subject: " + describe(answer)),
                () -> assertTrue(last instanceof Message && ((Message) last).getSubject() != null, "the subject comes last: " + describe(answer)),
                () -> assertEquals("Site link trials", ((Message) last).getSubject(), "the subject of the answer is the room's current subject"),
                () -> assertEquals(ROOM, last.getFrom(), "the subject of the answer comes from the room's bare address"));
        }

        @Test
        @Tag("fmuc-R9")
        public void testAnswerCarriesEachOccupantsCurrentPresence() {
            // Arrange
            h.addLocalOccupant("Ada", "<show>dnd</show><status>At my desk</status>");
            h.room.permittedNodes.add(WEST);

            // Act
            h.receive(h.joinRequest(WEST, "Dee", DEE));

            // Assert
            assertEquals(1, occupantPresencesTo(WEST).size(), "the answer must carry one presence for the one occupant: " + describe(h.sentTo(WEST)));
            final Presence ada = occupantPresencesTo(WEST).get(0);
            assertAll(
                () -> assertEquals(new JID(ROOM + "/Ada"), ada.getFrom(), "an occupant's presence comes from its address in the room"),
                () -> assertNull(ada.getType(), "an occupant who is present has an available presence"),
                () -> assertEquals(Presence.Show.dnd, ada.getShow(), "the answer carries the occupant's current presence, with its 'show'"),
                () -> assertEquals("At my desk", ada.getStatus(), "the answer carries the occupant's current presence, with its 'status'"),
                () -> assertEquals(1, fmucs(ada).size(), "each stanza of the answer carries one 'fmuc' element"),
                () -> assertEquals(localUser("Ada").toString(), fmucAttribute(ada, "from"), "the 'fmuc' element names the occupant's real address"),
                () -> assertNull(fmucAttribute(ada, "initial"), "only a join request carries the first-join marker"));
        }

        @Test
        @Tag("fmuc-R9")
        public void testOccupantOfTheRequestIsAdmittedAndNotSentBack() {
            h.addLocalOccupant("Ada", "");
            h.room.permittedNodes.add(WEST);

            h.receive(h.joinRequest(WEST, "Dee", DEE));

            assertAll(
                () -> assertEquals(List.of("Dee"), nicknames(h.room.admitted), "the occupant named in the request is admitted"),
                () -> assertEquals(WEST, h.room.admitted.get(0).node, "the occupant named in the request is known through the joining node"),
                () -> assertEquals(new JID(DEE), h.room.admitted.get(0).user, "the occupant's real address is the one in 'fmuc from'"),
                () -> assertTrue(h.sentTo(WEST).stream().noneMatch(stanza -> DEE.equals(fmucAttribute(stanza, "from"))), "the occupant named in the request is not sent back to the joining node: " + describe(h.sentTo(WEST))));
        }

        @Test
        @Tag("fmuc-R9")
        public void testAnswerToANodeDoesNotListTheOccupantsKnownThroughThatNode() {
            h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Dee", DEE, ""));
            h.addLocalOccupant("Ada", "");
            h.forget();

            h.receive(h.joinRequest(WEST, "Cy", "cy@west.example/phone"));

            assertEquals(List.of("Ada"), occupantPresencesTo(WEST).stream().map(FMUCHandlerTest::nicknameOf).collect(Collectors.toList()),
                "the answer lists the occupants that are not known through the joining node, and none that are: " + describe(h.sentTo(WEST)));
        }

        @Test
        @Tag("fmuc-R9")
        public void testRoomWithoutSubjectAnswersWithAnEmptySubject() {
            h.room.permittedNodes.add(WEST);

            h.receive(h.joinRequest(WEST, "Dee", DEE));

            assertEquals(1, subjectsTo(WEST).size(), "a room without a subject still completes its answer with a subject message: " + describe(h.sentTo(WEST)));
            final Message subject = subjectsTo(WEST).get(0);
            assertAll(
                () -> assertEquals("", subject.getElement().elementText("subject"), "a room that has no subject sends an empty one"),
                () -> assertEquals(ROOM, subject.getFrom(), "the subject of the answer comes from the room's bare address"),
                () -> assertEquals(Message.Type.groupchat, subject.getType(), "the subject is a groupchat message"));
        }

        @Test
        @Tag("fmuc-R9")
        @Tag("fmuc-needs-R35")
        public void testHistoryIsSentBetweenTheOccupantsAndTheSubject() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            h.localSays(ada, "m1", "first");
            h.clock.advance(Duration.ofSeconds(30));
            h.localSays(ada, "m2", "second");
            h.room.permittedNodes.add(WEST);
            h.forget();

            // Act
            h.receive(h.joinRequest(WEST, "Dee", DEE));

            // Assert
            final List<Packet> answer = h.stanzasTo(WEST);
            assertEquals(4, answer.size(), "the answer is the occupant, the two history messages and the subject: " + describe(answer));
            assertAll(
                () -> assertTrue(answer.get(0) instanceof Presence, "the occupants come first: " + describe(answer)),
                () -> assertEquals(List.of("first", "second"), bodies(answer.subList(1, 3)), "the history follows the occupants, oldest first"),
                () -> assertNotNull(((Message) answer.get(3)).getSubject(), "the subject comes last: " + describe(answer)));
        }

        // --- The first-join marker (R15) ------------------------------------------------------------------------------

        /**
         * WEST is federated and the room knows Cy and Dee through it.
         */
        private void westIsFederatedWithCyAndDee() {
            h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Dee", DEE, "<status>Old</status>"));
            assertEquals(List.of("Cy", "Dee"), h.room.nicknamesThrough(WEST), "scenario: the room must know Cy and Dee through the joining node");
            h.forget();
        }

        @Test
        @Tag("fmuc-R15")
        public void testMarkerFromAFederatedNodeIsHandledAsANewJoin() {
            h.addLocalOccupant("Ada", "");
            westIsFederatedWithCyAndDee();

            h.receive(h.joinRequest(WEST, "Cy", "cy@west.example/phone"));

            assertAll(
                () -> assertEquals(1, subjectsTo(WEST).size(), "a join request with the marker from a federated node is answered as a new join: " + describe(h.sentTo(WEST))),
                () -> assertEquals(List.of("Ada"), occupantPresencesTo(WEST).stream().map(FMUCHandlerTest::nicknameOf).collect(Collectors.toList()), "the answer lists the room's occupants again"),
                () -> assertEquals(Phase.FEDERATED, inboundPhase(WEST), "the node is federated"));
        }

        @Test
        @Tag("fmuc-R15")
        public void testResetKeepsAnOccupantThatIsAnnouncedAgainAndShowsNoChange() {
            westIsFederatedWithCyAndDee();

            h.receive(h.joinRequest(WEST, "Cy", "cy@west.example/phone"));

            assertAll(
                () -> assertTrue(h.room.removed.isEmpty(), "the reset is done by difference: nobody is removed when the request arrives: " + h.room.events),
                () -> assertTrue(h.room.admitted.isEmpty(), "an occupant that is announced again is kept, not admitted a second time: " + h.room.events),
                () -> assertEquals(List.of("Cy", "Dee"), h.room.nicknamesThrough(WEST), "both occupants are still listed"));
        }

        @Test
        @Tag("fmuc-R15")
        public void testOccupantNotAnnouncedAgainIsRemovedWhenTheNodesFirstMessageArrives() {
            westIsFederatedWithCyAndDee();
            h.receive(h.joinRequest(WEST, "Cy", "cy@west.example/phone"));
            h.forget();

            h.receive(h.peerMessage(WEST, "Cy", "cy@west.example/phone", "m-1", "Back again", UUID.randomUUID().toString()));

            assertAll(
                () -> assertEquals(List.of("Dee"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "an occupant that the node did not announce again by its first message is removed and shown as leaving"),
                () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "the occupant that was announced again stays"));
        }

        @Test
        @Tag("fmuc-R15")
        public void testOccupantAnnouncedAgainBeforeTheFirstMessageIsKeptAndUpdated() {
            // Arrange
            westIsFederatedWithCyAndDee();
            h.receive(h.joinRequest(WEST, "Cy", "cy@west.example/phone"));
            h.forget();

            // Act
            h.receive(h.peerPresence(WEST, "Dee", DEE, "<status>New</status>"));
            h.receive(h.peerMessage(WEST, "Cy", "cy@west.example/phone", "m-1", "Back again", UUID.randomUUID().toString()));

            // Assert
            assertAll(
                () -> assertTrue(h.room.removed.isEmpty(), "an occupant that is announced again is not removed: " + h.room.events),
                () -> assertTrue(h.room.admitted.isEmpty(), "an occupant that is announced again is kept, not admitted a second time: " + h.room.events),
                () -> assertEquals(List.of("Dee"), nicknames(h.room.updated), "an occupant that is announced again with a changed presence is updated"),
                () -> assertEquals("New", h.room.entry(h.room.occupant("Dee")).presence.getStatus(), "the occupant has the presence that was announced"));
        }

        @Test
        @Tag("fmuc-R15")
        public void testOccupantNotAnnouncedAgainIsRemovedWhenTheNodesFirstSubjectChangeArrives() {
            westIsFederatedWithCyAndDee();
            h.receive(h.joinRequest(WEST, "Cy", "cy@west.example/phone"));
            h.forget();

            h.receive(h.peerSubject(WEST, "Cy", "cy@west.example/phone", "A new subject", h.now()));

            assertEquals(List.of("Dee"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "an occupant that the node did not announce again by its first subject change is removed");
        }

        @Test
        @Tag("fmuc-R15")
        @Tag("fmuc-needs-R54")
        public void testOccupantNotAnnouncedAgainIsRemovedWhenTheNodesFirstProbeArrives() {
            westIsFederatedWithCyAndDee();
            h.receive(h.joinRequest(WEST, "Cy", "cy@west.example/phone"));
            h.forget();

            h.handler.probeReceived(WEST);

            assertEquals(List.of("Dee"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "an occupant that the node did not announce again by its first probe is removed");
        }

        @Test
        @Tag("fmuc-R15")
        public void testWithoutFurtherTrafficNothingIsRemovedUntilTheLinkTimeoutHasPassedSinceTheRequest() {
            // Arrange
            westIsFederatedWithCyAndDee();
            h.receive(h.joinRequest(WEST, "Cy", "cy@west.example/phone"));
            h.forget();

            // Act: The node answers the room's probes, so the federation is never interrupted: the wait is for the link
            // timeout that counts from the request, which never ends sooner than the join timeout after it, and for
            // nothing else.
            final Duration wait = longerOf(h.settings.get().linkTimeout(), h.settings.get().joinTimeout());
            elapseAnsweringProbes(WEST, wait.minusSeconds(3));
            final List<String> early = h.room.nicknamesThrough(WEST);
            elapseAnsweringProbes(WEST, Duration.ofSeconds(6));

            // Assert
            assertAll(
                () -> assertEquals(List.of("Cy", "Dee"), early, "if no message, subject change or probe arrives, nothing is removed before the link timeout has passed since the request, nor before the join timeout has"),
                () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "once the link timeout and the join timeout have passed since the request, the occupant that was not announced again is removed"));
        }

        private Duration longerOf(Duration one, Duration other) {
            return one.compareTo(other) >= 0 ? one : other;
        }

        @Test
        @Tag("fmuc-R15")
        public void testFurtherRequestDoesNotRestartTheCount() {
            westIsFederatedWithCyAndDee();
            h.receive(h.joinRequest(WEST, "Cy", "cy@west.example/phone"));
            // The node answers the room's probes throughout, so the federation is never interrupted. Without a failure the
            // count runs from the first request for the link timeout, but no less than the join timeout.
            final Duration wait = longerOf(h.settings.get().linkTimeout(), h.settings.get().joinTimeout());
            elapseAnsweringProbes(WEST, wait.dividedBy(2));
            h.receive(h.joinRequest(WEST, "Cy", "cy@west.example/phone"));

            elapseAnsweringProbes(WEST, wait.dividedBy(2).plusSeconds(3));

            assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "the count runs from the first request: a further request must not keep an occupant that is never announced again listed for longer");
        }

        // --- Requests without the marker (R16) ----------------------------------------------------------------------

        @Test
        @Tag("fmuc-R16")
        public void testRequestWithoutMarkerFromARoomThatIsNotFederatedIsANewJoin() {
            h.addLocalOccupant("Ada", "");
            h.room.permittedNodes.add(WEST);

            h.receive(h.joinRequestWithoutMarker(WEST, "Dee", DEE));

            assertAll(
                () -> assertEquals(Phase.FEDERATED, inboundPhase(WEST), "a join request without the marker from a room that is not federated is handled as a new join"),
                () -> assertEquals(1, subjectsTo(WEST).size(), "it is answered: " + describe(h.sentTo(WEST))),
                () -> assertEquals(List.of("Dee"), h.room.nicknamesThrough(WEST), "its occupant is admitted"));
        }

        @Test
        @Tag("fmuc-R16")
        public void testRequestWithoutMarkerFromARoomThatIsNotPermittedIsRefused() {
            h.receive(h.joinRequestWithoutMarker(WEST, "Dee", DEE));

            assertAll(
                () -> assertEquals(1, h.sentTo(WEST).stream().filter(FMUCTestHarness::isRefusal).count(), "the permitted list applies to a request without the marker too: " + describe(h.sentTo(WEST))),
                () -> assertTrue(h.room.admitted.isEmpty(), "the occupant of a refused request must not be admitted"));
        }

        @Test
        @Tag("fmuc-R16")
        public void testPresenceWithMucElementFromAFederatedNodeForANewAuthorIsOneMoreOccupant() {
            westIsFederatedWithCyAndDee();

            h.receive(h.joinRequestWithoutMarker(WEST, "Fay", "fay@west.example/laptop"));

            assertAll(
                () -> assertEquals(List.of("Fay"), nicknames(h.room.admitted), "it is one more occupant joining, which is what older servers send for every occupant"),
                () -> assertTrue(subjectsTo(WEST).isEmpty(), "one more occupant joining gets no join answer: " + describe(h.sentTo(WEST))),
                () -> assertTrue(h.room.removed.isEmpty(), "nobody is removed: there is no reset"),
                () -> assertEquals(List.of("Cy", "Dee", "Fay"), h.room.nicknamesThrough(WEST), "the node's occupants are those before, and the new one"));
        }

        @Test
        @Tag("fmuc-R16")
        public void testSecondSessionOfAUserUnderTheSameNicknameIsOneMoreOccupant() {
            westIsFederatedWithCyAndDee();

            h.receive(h.joinRequestWithoutMarker(WEST, "Dee", "dee@west.example/phone"));

            assertAll(
                () -> assertTrue(subjectsTo(WEST).isEmpty(), "a second session of a user who is already present under the same nickname is not a node joining again: no answer is sent: " + describe(h.sentTo(WEST))),
                () -> assertTrue(h.room.removed.isEmpty(), "nobody is removed: there is no reset"),
                () -> assertEquals(1, h.room.admitted.size(), "it is one more occupant joining: the room is asked to admit it, once: " + h.room.events),
                () -> assertEquals(new JID("dee@west.example/phone"), h.room.admitted.isEmpty() ? null : h.room.admitted.get(0).user, "the occupant that the room is asked to admit is the second session, by its full address"),
                () -> assertEquals(WEST, h.room.admitted.isEmpty() ? null : h.room.admitted.get(0).node, "it is known through the node that announced it"));
        }

        @Test
        @Tag("fmuc-R16")
        public void testRequestWithoutMarkerForTheFullAddressOfAKnownOccupantIsTheNodeJoiningAgain() {
            // Arrange
            h.addLocalOccupant("Ada", "");
            westIsFederatedWithCyAndDee();

            // Act
            h.receive(h.joinRequestWithoutMarker(WEST, "Dee", DEE));
            final int answers = subjectsTo(WEST).size();
            final List<String> removedAtOnce = h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList());
            h.receive(h.peerMessage(WEST, "Dee", DEE, "m-1", "Back again", UUID.randomUUID().toString()));

            // Assert
            assertAll(
                () -> assertEquals(1, answers, "a node that kept its state does not announce an occupant it already announced: the node has lost its state and is joining again, so it is answered: " + describe(h.sentTo(WEST))),
                () -> assertTrue(removedAtOnce.isEmpty(), "the reset is done by difference"),
                () -> assertEquals(List.of("Cy"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "the occupant that the node does not announce again is removed when its first message arrives"));
        }

        @Test
        @Tag("fmuc-R16")
        public void testRequestWithoutMarkerForANicknameHeldThroughThatNodeByAnotherUserIsTheNodeJoiningAgain() {
            westIsFederatedWithCyAndDee();

            h.receive(h.joinRequestWithoutMarker(WEST, "Dee", "someone-else@west.example/laptop"));

            assertEquals(1, subjectsTo(WEST).size(), "a nickname that the node holds for another user cannot be announced by a node that kept its state: the node is joining again, so it is answered: " + describe(h.sentTo(WEST)));
        }

        @Test
        @Tag("fmuc-R16")
        public void testPresenceWithMucElementForAnOccupantAwaitingConfirmationConfirmsItWithoutASecondReset() {
            // Arrange
            westIsFederatedWithCyAndDee();
            h.receive(h.joinRequest(WEST, "Cy", "cy@west.example/phone"));
            h.forget();

            // Act
            h.receive(h.joinRequestWithoutMarker(WEST, "Dee", DEE));
            final int answers = subjectsTo(WEST).size();
            h.receive(h.peerMessage(WEST, "Cy", "cy@west.example/phone", "m-1", "Back again", UUID.randomUUID().toString()));

            // Assert
            assertAll(
                () -> assertEquals(0, answers, "an occupant that awaits confirmation after a reset is confirmed by its presence: there is no second reset and no second answer: " + describe(h.sentTo(WEST))),
                () -> assertTrue(h.room.removed.isEmpty(), "the confirmed occupant is not removed when the node's first message arrives: " + h.room.events),
                () -> assertEquals(List.of("Cy", "Dee"), h.room.nicknamesThrough(WEST), "both occupants are listed"));
        }

        // --- The limit on occupants through one node (R79) --------------------------------------------------------------

        @Test
        @Tag("fmuc-R79")
        public void testRoomAdmitsAtMostAThousandOccupantsThroughOneNode() {
            FMUCLimits.OCCUPANTS_THROUGH_ONE_NODE.property().setValue(1000);
            h.acceptJoinFrom(WEST, "Cy");

            for (int i = 0; i < 1005; i++) {
                h.receive(h.peerPresence(WEST, "Guest" + i, "guest" + i + "@west.example/x", ""));
            }

            assertEquals(1000, h.room.nicknamesThrough(WEST).size(), "a room admits at most 1000 occupants through one node and drops announcements beyond that");
        }

        @Test
        @Tag("fmuc-R79")
        public void testLimitOnOccupantsThroughOneNodeDoesNotCountOtherNodes() {
            // Arrange
            FMUCLimits.OCCUPANTS_THROUGH_ONE_NODE.property().setValue(1000);
            h.acceptJoinFrom(WEST, "Cy");
            h.acceptJoinFrom(EAST, "Eve");
            for (int i = 0; i < 999; i++) {
                h.receive(h.peerPresence(WEST, "Guest" + i, "guest" + i + "@west.example/x", ""));
            }
            h.forget();

            // Act
            h.receive(h.peerPresence(EAST, "Eli", "eli@east.example/x", ""));
            h.receive(h.peerPresence(WEST, "OneTooMany", "onetoomany@west.example/x", ""));

            // Assert
            assertEquals(List.of("Eli"), nicknames(h.room.admitted), "the limit is for each node: an occupant of another node is admitted when one node is full, and the full node's next occupant is not");
        }
    }

    // ================================================================================================================
    // Ending a federation (R48, R50 to R53)
    // ================================================================================================================

    @Nested
    public class Ending
    {
        private static final JID MEADOW = new JID("meadow@rooms.other.example");

        @Test
        @Tag("fmuc-R50")
        public void testJoiningNodeSendsTheLeaveOfItsLastOccupantAndRegardsTheFederationAsOver() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));

            // Act
            h.localLeaves(ada);
            final List<Packet> sent = h.stanzasTo(NORTH);
            h.elapse(Duration.ofMinutes(10));

            // Assert
            assertEquals(1, sent.size(), "when its last contributed occupant leaves, a joining node sends that leave: " + describe(sent));
            assertAll(
                () -> assertTrue(sent.get(0) instanceof Presence && ((Presence) sent.get(0)).getType() == Presence.Type.unavailable, "the leave is an unavailable presence: " + describe(sent)),
                () -> assertEquals(new JID(NORTH + "/Ada"), sent.get(0).getTo(), "the leave goes to the occupant's nickname in the joined room"),
                () -> assertEquals(Phase.NOT_FEDERATED, outboundPhase(), "the joining node regards the federation as over without waiting"),
                () -> assertTrue(h.room.nicknamesThrough(NORTH).isEmpty(), "with the federation over, the room lists no occupant of the peer"),
                () -> assertEquals(1, h.sentTo(NORTH).size(), "nothing more is sent to the peer afterwards, however long the room stays empty: " + describe(h.sentTo(NORTH))));
        }

        @Test
        @Tag("fmuc-R50")
        public void testJoiningNodeIgnoresTheConfirmationOfTheJoinedNode() {
            final MUCOccupant ada = h.federateWithNorth();
            h.localLeaves(ada);
            h.forget();

            h.receive(endNotice(NORTH, "<left/>"));

            assertAll(
                () -> assertTrue(h.sent().isEmpty(), "the joined node's confirmation that the joining room has left needs no answer: " + describe(h.sent())),
                () -> assertEquals(Phase.NOT_FEDERATED, outboundPhase(), "the room stays not federated"));
        }

        @Test
        @Tag("fmuc-R50")
        public void testJoinedNodeEndsTheFederationWhenTheLastOccupantOfTheJoiningNodeLeaves() {
            // Arrange
            final String cy = h.acceptJoinFrom(WEST, "Cy");

            // Act
            h.receive(h.peerLeave(WEST, "Cy", cy));

            // Assert
            assertEquals(1, h.sentTo(WEST).size(), "when the last occupant known through a joining node leaves, the joined node sends an end notice: " + describe(h.sentTo(WEST)));
            final Packet notice = h.sentTo(WEST).get(0);
            assertAll(
                () -> assertEquals(ROOM, notice.getFrom(), "an end notice comes from the room's bare address"),
                () -> assertEquals(WEST, notice.getTo(), "an end notice goes to the joining room's bare address"),
                () -> assertTrue(hasFmucChild(notice, "left"), "the end notice of a joined node carries 'left', which the published XEP defines"),
                () -> assertTrue(hasFmucChild(notice, "stop"), "every end notice carries 'stop'"),
                () -> assertEquals(Phase.NOT_FEDERATED, inboundPhase(WEST), "the joined node removes that federation"),
                () -> assertEquals(List.of("Cy"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "the occupant who left is removed"));
        }

        @Test
        @Tag("fmuc-R50")
        public void testJoinedNodeKeepsTheFederationWhileTheJoiningNodeHasAnOccupant() {
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Dee", DEE, ""));
            h.forget();

            h.receive(h.peerLeave(WEST, "Cy", cy));

            assertAll(
                () -> assertTrue(h.endNoticesTo(WEST).isEmpty(), "no end notice is sent while an occupant of the joining node is left: " + describe(h.sentTo(WEST))),
                () -> assertEquals(Phase.FEDERATED, inboundPhase(WEST), "the federation stands"));
        }

        @Test
        @Tag("fmuc-R51")
        public void testAdministratorsStopOfTheOutboundFederationSendsLeavesThenAnEndNotice() {
            // Arrange
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.localJoins("Bea");
            h.forget();

            // Act
            h.handler.stopOutbound();

            // Assert
            final List<Packet> sent = h.stanzasTo(NORTH);
            assertEquals(3, sent.size(), "a joining node that ends a federation sends an unavailable presence for each contributed occupant and then an end notice: " + describe(sent));
            assertAll(
                () -> assertEquals(List.of("Ada", "Bea"), sent.subList(0, 2).stream().map(FMUCHandlerTest::nicknameOf).sorted().collect(Collectors.toList()), "one leave for each contributed occupant"),
                () -> assertTrue(sent.subList(0, 2).stream().allMatch(stanza -> stanza instanceof Presence && ((Presence) stanza).getType() == Presence.Type.unavailable), "the leaves are unavailable presences: " + describe(sent)),
                () -> assertTrue(isEndNotice(sent.get(2)), "the end notice comes last: " + describe(sent)),
                () -> assertEquals(ROOM, sent.get(2).getFrom(), "an end notice comes from the room's bare address"),
                () -> assertEquals(NORTH, sent.get(2).getTo(), "an end notice goes to the peer room's bare address"),
                () -> assertTrue(hasFmucChild(sent.get(2), "stop"), "every end notice carries 'stop'"),
                () -> assertFalse(hasFmucChild(sent.get(2), "left"), "'left' is what a joined node says"),
                () -> assertEquals(List.of("Ben"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "the other side's occupants are removed, which local occupants see as leaving"),
                () -> assertEquals(2, h.room.getOccupants().size(), "the room's own users stay"));
        }

        @Test
        @Tag("fmuc-R51")
        public void testAdministratorsStopLeavesAJoiningNodeWaitingToJoinAgain() {
            h.federateWithNorth();

            h.handler.stopOutbound();
            final Phase afterStop = outboundPhase();
            h.forget();
            h.elapse(h.settings.get().retryInitial().plusSeconds(2));

            assertAll(
                () -> assertEquals(Phase.WAITING, afterStop, "a joining node whose federation an administrator stops is Waiting"),
                () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "a federation that an administrator stops may be re-established by the joining node's retry: " + describe(h.sent())));
        }

        @Test
        @Tag("fmuc-R51")
        public void testAdministratorsStopOfAJoinInProgressSendsAnEndNotice() {
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            h.forget();

            h.handler.stopOutbound();

            assertAll(
                () -> assertEquals(1, h.endNoticesTo(NORTH).size(), "a join in progress that an administrator stops is ended with an end notice: " + describe(h.sentTo(NORTH))),
                () -> assertEquals(Phase.WAITING, outboundPhase(), "the room is Waiting"));
        }

        @Test
        @Tag("fmuc-R51")
        public void testAdministratorsStopOfAJoiningNodeSendsAnEndNoticeAndRemovesItsOccupants() {
            // Arrange
            h.acceptJoinFrom(WEST, "Cy");
            h.acceptJoinFrom(EAST, "Eve");

            // Act
            h.handler.stopInbound(WEST);

            // Assert
            assertEquals(1, h.sentTo(WEST).size(), "a joined node that ends a federation sends an end notice: " + describe(h.sentTo(WEST)));
            assertAll(
                () -> assertTrue(hasFmucChild(h.sentTo(WEST).get(0), "left") && hasFmucChild(h.sentTo(WEST).get(0), "stop"), "the end notice of a joined node carries 'left' and 'stop': " + describe(h.sentTo(WEST))),
                () -> assertEquals(ROOM, h.sentTo(WEST).get(0).getFrom(), "an end notice comes from the room's bare address"),
                () -> assertEquals(WEST, h.sentTo(WEST).get(0).getTo(), "an end notice goes to the joining room's bare address"),
                () -> assertEquals(List.of("Cy"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "the occupants of the stopped node are removed, and no others"),
                () -> assertEquals(Phase.NOT_FEDERATED, inboundPhase(WEST), "the stopped federation is forgotten"),
                () -> assertEquals(Phase.FEDERATED, inboundPhase(EAST), "the federation with the other node stands"),
                () -> assertTrue(h.endNoticesTo(EAST).isEmpty(), "the other node is sent no end notice"));
        }

        @Test
        @Tag("fmuc-R51")
        public void testStoppingAllInboundFederationsEndsEachOfThem() {
            h.acceptJoinFrom(WEST, "Cy");
            h.acceptJoinFrom(EAST, "Eve");

            h.handler.stopInbound();

            assertAll(
                () -> assertEquals(1, h.endNoticesTo(WEST).size(), "each joining node is sent an end notice: " + describe(h.sent())),
                () -> assertEquals(1, h.endNoticesTo(EAST).size(), "each joining node is sent an end notice: " + describe(h.sent())),
                () -> assertEquals(List.of("Cy", "Eve"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).sorted().collect(Collectors.toList()), "the occupants of every joining node are removed"),
                () -> assertTrue(h.handler.getInboundFederations().stream().noneMatch(federation -> federation.getPhase() != Phase.NOT_FEDERATED), "no inbound federation is left"));
        }

        /**
         * The room under test is federated in both directions: it joined NORTH (which contributed Ben) with its local
         * occupant Ada, and WEST joined it with Cy.
         */
        private void federateBothWays() {
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.acceptJoinFrom(WEST, "Cy");
        }

        private void assertEndedInBothDirections(String cause) {
            final List<Packet> north = h.stanzasTo(NORTH);
            assertFalse(north.isEmpty(), cause + ": the joined room must be told");
            final List<Packet> leaves = north.subList(0, north.size() - 1);
            assertAll(
                () -> assertTrue(leaves.stream().allMatch(stanza -> stanza instanceof Presence && ((Presence) stanza).getType() == Presence.Type.unavailable), cause + ": before the end notice the joined room is sent unavailable presences and nothing else: " + describe(north)),
                () -> assertTrue(leaves.stream().anyMatch(stanza -> "Ada".equals(nicknameOf(stanza))), cause + ": the joined room is sent the leave of the local occupant: " + describe(north)),
                () -> assertTrue(isEndNotice(north.get(north.size() - 1)) && hasFmucChild(north.get(north.size() - 1), "stop"), cause + ": the end notice comes last: " + describe(north)),
                () -> assertEquals(1, h.endNoticesTo(NORTH).size(), cause + ": one end notice is sent to the joined room: " + describe(north)),
                () -> assertEquals(1, h.endNoticesTo(WEST).size(), cause + ": the joining room is sent an end notice: " + describe(h.sentTo(WEST))),
                () -> assertTrue(hasFmucChild(h.endNoticesTo(WEST).get(0), "left"), cause + ": the end notice of a joined node carries 'left'"),
                () -> assertEquals(List.of("Ben", "Cy"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).sorted().collect(Collectors.toList()), cause + ": the occupants of both other rooms are removed"),
                () -> assertEquals(Phase.NOT_FEDERATED, outboundPhase(), cause + ": no outbound federation is left"),
                () -> assertEquals(Phase.NOT_FEDERATED, inboundPhase(WEST), cause + ": no inbound federation is left"));
        }

        @Test
        @Tag("fmuc-R51")
        public void testSwitchingFederationOffForTheRoomEndsEveryFederation() {
            federateBothWays();

            h.room.federationEnabled = false;
            h.handler.applyConfigurationChanges();

            assertEndedInBothDirections("federation switched off for the room");
        }

        @Test
        @Tag("fmuc-R51")
        public void testSwitchingFederationOffForTheServerEndsEveryFederation() {
            federateBothWays();

            FMUCTestHarness.setFmucEnabledForServer(false);
            h.handler.applyConfigurationChanges();

            assertEndedInBothDirections("federation switched off for the server");
        }

        @Test
        @Tag("fmuc-R51")
        public void testDestroyingTheRoomEndsEveryFederation() {
            federateBothWays();

            h.handler.stop();

            assertEndedInBothDirections("room destroyed");
        }

        @Test
        @Tag("fmuc-R51")
        public void testNoRetryFollowsAnEndThatLeavesNoFederationWanted() {
            federateBothWays();
            h.room.federationEnabled = false;
            h.handler.applyConfigurationChanges();
            h.forget();

            h.elapse(Duration.ofMinutes(10));

            assertTrue(h.sent().isEmpty(), "a room for which federation is off sends nothing: no retry and no probe: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R51")
        public void testChangingTheOutboundPeerEndsTheFederationAndJoinsTheNewPeer() {
            // Arrange
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));

            // Act
            h.room.outboundPeer = MEADOW;
            h.handler.applyConfigurationChanges();

            // Assert
            final List<Packet> north = h.stanzasTo(NORTH);
            assertAll(
                () -> assertEquals(2, north.size(), "the old peer is sent the leave of the contributed occupant and then an end notice: " + describe(north)),
                () -> assertTrue(isEndNotice(north.get(north.size() - 1)), "the end notice comes last: " + describe(north)),
                () -> assertEquals(List.of("Ben"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "the occupants of the old peer are removed"),
                () -> assertEquals(1, h.joinRequestsTo(MEADOW).size(), "the room has an occupant, so it asks to join the new peer: " + describe(h.sent())),
                () -> assertEquals(MEADOW, h.handler.getOutboundFederation().getPeer(), "the outbound federation is with the new peer"));
        }

        @Test
        @Tag("fmuc-R51")
        public void testClearingTheOutboundPeerEndsTheFederation() {
            // Arrange
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));

            // Act
            h.room.outboundPeer = null;
            h.handler.applyConfigurationChanges();
            final int sentAtOnce = h.stanzasTo(NORTH).size();
            h.elapse(Duration.ofMinutes(5));

            // Assert
            assertAll(
                () -> assertEquals(2, sentAtOnce, "the old peer is sent the leave of the contributed occupant and then an end notice: " + describe(h.sentTo(NORTH))),
                () -> assertEquals(1, h.endNoticesTo(NORTH).size(), "one end notice is sent"),
                () -> assertEquals(Phase.NOT_FEDERATED, outboundPhase(), "a room without outbound peer has no outbound federation"),
                () -> assertTrue(h.joinRequestsTo(NORTH).isEmpty(), "a room without outbound peer never asks to join"));
        }

        @Test
        @Tag("fmuc-R51")
        public void testTakingAJoiningNodeOffThePermittedListEndsItsFederation() {
            // Arrange
            h.acceptJoinFrom(WEST, "Cy");
            h.acceptJoinFrom(EAST, "Eve");

            // Act
            h.room.permittedNodes.remove(WEST);
            h.handler.applyConfigurationChanges();

            // Assert
            assertAll(
                () -> assertEquals(1, h.endNoticesTo(WEST).size(), "a joining node that is taken off the permitted list is sent an end notice: " + describe(h.sentTo(WEST))),
                () -> assertEquals(List.of("Cy"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "its occupants are removed"),
                () -> assertEquals(Phase.NOT_FEDERATED, inboundPhase(WEST), "its federation is forgotten"),
                () -> assertEquals(Phase.FEDERATED, inboundPhase(EAST), "a node that is still permitted stays federated"),
                () -> assertTrue(h.endNoticesTo(EAST).isEmpty(), "a node that is still permitted is sent nothing"));
        }

        @Test
        @Tag("fmuc-R51")
        public void testLastOccupantLeavingDuringAJoinSendsAnEndNotice() {
            // Arrange
            h.room.outboundPeer = NORTH;
            final MUCOccupant ada = h.localJoins("Ada");
            h.forget();

            // Act
            h.localLeaves(ada);
            final List<Packet> sentAtOnce = h.stanzasTo(NORTH);
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));
            h.elapse(Duration.ofMinutes(5));

            // Assert
            assertAll(
                () -> assertEquals(1, sentAtOnce.stream().filter(FMUCTestHarness::isEndNotice).count(), "when the last contributed occupant leaves while a join is in progress, the room sends an end notice: " + describe(sentAtOnce)),
                () -> assertEquals(Phase.NOT_FEDERATED, outboundPhase(), "the room is not federated, also when the answer arrives afterwards"),
                () -> assertTrue(h.room.admitted.isEmpty(), "an answer that arrives after the room gave up is not applied"),
                () -> assertTrue(h.joinRequestsTo(NORTH).isEmpty(), "an empty room does not ask to join again"));
        }

        @Test
        @Tag("fmuc-R51")
        public void testLastOccupantLeavingWhileWaitingSendsAnEndNoticeAndStopsTheRetries() {
            // Arrange
            h.room.outboundPeer = NORTH;
            final MUCOccupant ada = h.localJoins("Ada");
            h.receive(refusal(NORTH, "No."));
            h.forget();

            // Act
            h.localLeaves(ada);
            final long noticesAtOnce = h.endNoticesTo(NORTH).size();
            h.elapse(Duration.ofMinutes(5));

            // Assert
            assertAll(
                () -> assertEquals(1, noticesAtOnce, "when the last contributed occupant leaves while the room waits to retry, it sends an end notice: " + describe(h.sentTo(NORTH))),
                () -> assertEquals(Phase.NOT_FEDERATED, outboundPhase(), "the room is not federated"),
                () -> assertTrue(h.joinRequestsTo(NORTH).isEmpty(), "an empty room does not retry"));
        }

        // --- Receiving an end notice (R52, R53) -----------------------------------------------------------------------

        @ParameterizedTest
        @ValueSource(strings = {"<left/><stop/>", "<stop/>", "<left/>"})
        @Tag("fmuc-R52")
        public void testEndNoticeFromAJoiningNodeRemovesItsOccupantsAndForgetsTheFederation(String children) {
            h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Dee", DEE, ""));
            h.acceptJoinFrom(EAST, "Eve");

            h.receive(endNotice(WEST, children));

            assertAll(
                () -> assertEquals(List.of("Cy", "Dee"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).sorted().collect(Collectors.toList()), "a joined node removes the occupants it knows through the sender of an end notice with " + children),
                () -> assertEquals(Phase.NOT_FEDERATED, inboundPhase(WEST), "a joined node forgets the federation"),
                () -> assertEquals(Phase.FEDERATED, inboundPhase(EAST), "the federation with another node stands"));
        }

        @Test
        @Tag("fmuc-R53")
        public void testJoinedNodeSendsNothingInReplyToAnEndNotice() {
            h.acceptJoinFrom(WEST, "Cy");

            h.receive(endNotice(WEST, "<stop/>"));

            assertTrue(h.sentTo(WEST).isEmpty(), "no stanza is sent in reply to an end notice: " + describe(h.sentTo(WEST)));
        }

        @Test
        @Tag("fmuc-R52")
        public void testEndNoticeMakesAJoiningNodeStopSendingAndJoinAgain() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));

            // Act
            h.receive(endNotice(NORTH, "<left/><stop/>"));
            final Phase afterNotice = outboundPhase();
            h.localSays(ada, "m1", "Is anyone there?");
            final List<Packet> sentBeforeRetry = h.stanzasTo(NORTH);
            h.elapse(h.settings.get().retryInitial().plusSeconds(2));

            // Assert
            assertAll(
                () -> assertEquals(Phase.WAITING, afterNotice, "a joining node that still has a contributed occupant is Waiting after an end notice"),
                () -> assertTrue(sentBeforeRetry.isEmpty(), "it stops sending to the peer: " + describe(sentBeforeRetry)),
                () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "it joins again after the retry interval: " + describe(h.sentTo(NORTH))),
                () -> assertEquals(1, h.room.getOccupants().stream().filter(occupant -> occupant.getFmucNode() == null).count(), "its own user stays in the room"));
        }

        @Test
        @Tag("fmuc-R53")
        public void testJoiningNodeSendsNothingInReplyToAnEndNotice() {
            h.federateWithNorth();

            h.receive(endNotice(NORTH, "<left/><stop/>"));

            assertTrue(h.sentTo(NORTH).isEmpty(), "no stanza is sent in reply to an end notice: the join that follows waits for the retry interval: " + describe(h.sentTo(NORTH)));
        }

        @Test
        @Tag("fmuc-R52")
        @Tag("fmuc-needs-R57")
        public void testJoiningNodeKeepsTheSendersOccupantsListedAfterAnEndNotice() {
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));

            h.receive(endNotice(NORTH, "<left/><stop/>"));

            assertAll(
                () -> assertTrue(h.room.removed.isEmpty(), "a joining node that still has a contributed occupant keeps the sender's occupants listed: " + h.room.events),
                () -> assertEquals(List.of("Ben"), h.room.nicknamesThrough(NORTH), "the sender's occupant is still listed"));
        }

        @Test
        @Tag("fmuc-R52")
        public void testEndNoticeFromARoomThatIsNotFederatedIsIgnored() {
            h.room.permittedNodes.add(WEST);
            h.acceptJoinFrom(EAST, "Eve");

            h.receive(endNotice(WEST, "<left/><stop/>"));
            h.receive(endNotice(STRANGER, "<stop/>"));

            assertAll(
                () -> assertTrue(h.room.events.isEmpty(), "an end notice from a room that is not federated changes nothing: " + h.room.events),
                () -> assertTrue(h.sent().isEmpty(), "an end notice from a room that is not federated is not answered: " + describe(h.sent())),
                () -> assertEquals(Phase.FEDERATED, inboundPhase(EAST), "the federation with another node stands"));
        }

        @Test
        @Tag("fmuc-R52")
        public void testEndNoticeThatArrivesWhileAJoinIsInProgressIsIgnored() {
            // Arrange
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            h.forget();

            // Act
            h.receive(endNotice(NORTH, "<left/><stop/>"));
            final Phase afterNotice = outboundPhase();
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertAll(
                () -> assertEquals(Phase.JOINING, afterNotice, "an end notice that arrives while a join is in progress is ignored"),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "the join completes when its answer arrives"),
                () -> assertEquals(List.of("Ben"), h.room.nicknamesThrough(NORTH), "the answer is applied"));
        }

        @Test
        @Tag("fmuc-R52")
        public void testEndNoticeThatArrivesWhileWaitingIsIgnored() {
            // Arrange
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            h.receive(refusal(NORTH, "No."));
            final Instant nextAttempt = h.handler.getOutboundFederation().getNextAttempt();
            h.forget();

            // Act
            h.receive(endNotice(NORTH, "<left/><stop/>"));

            // Assert
            assertAll(
                () -> assertEquals(Phase.WAITING, outboundPhase(), "an end notice that arrives while the room waits to retry changes nothing"),
                () -> assertEquals(nextAttempt, h.handler.getOutboundFederation().getNextAttempt(), "the retry stays scheduled as it was"),
                () -> assertTrue(h.sent().isEmpty(), "nothing is sent in reply: " + describe(h.sent())));
        }

        // --- Stanzas from a room that is not federated (R48) ----------------------------------------------------------

        @Test
        @Tag("fmuc-R48")
        public void testStrayStanzaFromAPermittedRoomIsAnsweredWithAnEndNotice() {
            h.room.permittedNodes.add(WEST);

            h.receive(h.peerMessage(WEST, "Dee", DEE, "m-1", "Still there?", UUID.randomUUID().toString()));

            assertEquals(1, h.sent().size(), "an FMUC stanza from a permitted room that is not federated is answered with one end notice, so that the room joins again: " + describe(h.sent()));
            assertAll(
                () -> assertTrue(isEndNotice(h.sent().get(0)), "the answer is an end notice: " + describe(h.sent())),
                () -> assertEquals(ROOM, h.sent().get(0).getFrom(), "an end notice comes from the room's bare address"),
                () -> assertEquals(WEST, h.sent().get(0).getTo(), "an end notice goes to the bare address of the room that sent the stanza"),
                () -> assertTrue(h.room.events.isEmpty(), "the stray stanza itself is not processed: " + h.room.events));
        }

        @Test
        @Tag("fmuc-R48")
        public void testStrayPresenceFromAPermittedRoomIsAnsweredWithAnEndNotice() {
            h.room.permittedNodes.add(WEST);

            h.receive(h.peerPresence(WEST, "Dee", DEE, "<show>away</show>"));

            assertAll(
                () -> assertEquals(1, h.endNoticesTo(WEST).size(), "a presence update from a permitted room that is not federated is answered with an end notice: " + describe(h.sent())),
                () -> assertTrue(h.room.admitted.isEmpty(), "a presence without the 'muc' element from a room that is not federated is not a join: nobody is admitted"));
        }

        @Test
        @Tag("fmuc-R48")
        public void testStrayStanzaFromARoomThatIsNotPermittedIsIgnored() {
            h.room.permittedNodes.add(WEST);

            h.receive(h.peerMessage(STRANGER, "Mal", "mal@elsewhere.example/x", "m-1", "Hello?", UUID.randomUUID().toString()));

            assertAll(
                () -> assertTrue(h.sent().isEmpty(), "an FMUC stanza from a room that is neither permitted nor the outbound peer is ignored: nothing is sent to it: " + describe(h.sent())),
                () -> assertTrue(h.room.events.isEmpty(), "it is not processed: " + h.room.events));
        }

        @Test
        @Tag("fmuc-R48")
        public void testStrayStanzaFromTheOutboundPeerIsAnsweredWithAnEndNoticeWhenNoJoinIsWanted() {
            h.room.outboundPeer = NORTH;
            h.handler.applyConfigurationChanges();

            h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-1", "Hello?", UUID.randomUUID().toString()));

            assertAll(
                () -> assertEquals(1, h.endNoticesTo(NORTH).size(), "an FMUC stanza from the outbound peer, with which there is neither a federation nor a join in progress, is answered with an end notice: " + describe(h.sent())),
                () -> assertTrue(h.room.events.isEmpty(), "it is not processed: " + h.room.events));
        }

        @Test
        @Tag("fmuc-R48")
        public void testStrayStanzaFromTheOutboundPeerIsNotAnsweredWhileTheRoomAwaitsItsRetry() {
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            h.receive(refusal(NORTH, "No."));
            h.forget();

            h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-1", "Hello?", UUID.randomUUID().toString()));

            assertAll(
                () -> assertTrue(h.endNoticesTo(NORTH).isEmpty(), "while a join awaits its retry, a stanza from the outbound peer is not answered with an end notice: the room is about to join anyway: " + describe(h.sent())),
                () -> assertTrue(h.room.events.isEmpty(), "the stanza is not processed: there is no federation: " + h.room.events));
        }
    }

    // ================================================================================================================
    // Presence (R17 to R23, R38, R87)
    // ================================================================================================================

    @Nested
    public class Presences
    {
        @Test
        @Tag("fmuc-R18")
        @Tag("fmuc-needs-R9")
        public void testAvailablePresenceFromAnAuthorWhoIsNotInTheRoomIsAJoin() {
            // Arrange
            h.acceptJoinFrom(WEST, "Cy");

            // Act
            h.receive(h.peerPresence(WEST, "Dee", DEE, "<show>away</show><status>On the train</status>"));

            // Assert
            assertEquals(List.of("Dee"), nicknames(h.room.admitted), "an available presence from an author who is not in the room is a join");
            final FMUCFakeRoom.Entry dee = h.room.admitted.get(0);
            assertAll(
                () -> assertEquals(WEST, dee.node, "the occupant is known through the node that announced it"),
                () -> assertEquals(new JID(DEE), dee.user, "the occupant's real address is the one in 'fmuc from'"),
                () -> assertEquals(Presence.Show.away, dee.presence.getShow(), "the occupant is admitted with the 'show' it joined with"),
                () -> assertEquals("On the train", dee.presence.getStatus(), "the occupant is admitted with the 'status' it joined with"),
                () -> assertFalse(dee.presence.toXML().contains(FMUC_NS), "the presence shown to local occupants carries no 'fmuc' payload"));
        }

        @Test
        @Tag("fmuc-R18")
        @Tag("fmuc-needs-R9")
        public void testAvailablePresenceFromAKnownAuthorIsAnUpdate() {
            // Arrange
            final String cy = h.acceptJoinFrom(WEST, "Cy");

            // Act
            h.receive(h.peerPresence(WEST, "Cy", cy, "<show>dnd</show><status>In a meeting</status>"));

            // Assert
            assertAll(
                () -> assertTrue(h.room.admitted.isEmpty(), "an available presence from an author known through that node is an update, not a join: " + h.room.events),
                () -> assertTrue(h.room.removed.isEmpty(), "an update removes nobody: " + h.room.events),
                () -> assertEquals(List.of("Cy"), nicknames(h.room.updated), "the update is shown to local occupants"),
                () -> assertEquals(Presence.Show.dnd, h.room.entry(h.room.occupant("Cy")).presence.getShow(), "the occupant has the new 'show'"),
                () -> assertEquals("In a meeting", h.room.entry(h.room.occupant("Cy")).presence.getStatus(), "the occupant has the new 'status'"),
                () -> assertFalse(h.room.entry(h.room.occupant("Cy")).presence.toXML().contains(FMUC_NS), "the presence shown to local occupants carries no 'fmuc' payload"));
        }

        @Test
        @Tag("fmuc-R18")
        @Tag("fmuc-needs-R9")
        public void testUnavailablePresenceFromAKnownAuthorIsALeave() {
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Dee", DEE, ""));
            h.forget();

            h.receive(h.peerLeave(WEST, "Dee", DEE));

            assertAll(
                () -> assertEquals(List.of("Dee"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "an unavailable presence from an occupant known through that node is a leave"),
                () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "the other occupant of the node stays"));
        }

        @Test
        @Tag("fmuc-R18")
        @Tag("fmuc-needs-R9")
        public void testUnavailablePresenceFromAnAuthorWhoIsNotInTheRoomIsIgnored() {
            h.acceptJoinFrom(WEST, "Cy");

            h.receive(h.peerLeave(WEST, "Dee", DEE));

            assertTrue(h.room.events.isEmpty(), "an unavailable presence from an author who is not an occupant known through that node is ignored: " + h.room.events);
        }

        @Test
        @Tag("fmuc-R18")
        @Tag("fmuc-needs-R9")
        public void testPresenceThatChangesNothingIsNotShown() {
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            final String presence = h.peerPresence(WEST, "Cy", cy, "<show>dnd</show><status>In a meeting</status>");
            h.receive(presence);
            h.forget();

            h.receive(presence);
            h.clock.advance(Duration.ofSeconds(5));
            h.receive(h.peerPresence(WEST, "Cy", cy, "<show>dnd</show><status>In a meeting</status>"));

            assertTrue(h.room.events.isEmpty(), "a presence with the same payloads, role, affiliation and nickname as the occupant already has is not shown to local occupants: receiving it twice has the effect of receiving it once: " + h.room.events);
        }

        @Test
        @Tag("fmuc-R19")
        @Tag("fmuc-needs-R9")
        public void testChangeOfPresenceByALocalOccupantIsSentToAJoiningNode() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");

            // Act
            h.localUpdates(ada, "<show>dnd</show><status>Busy</status>");

            // Assert
            assertEquals(1, h.presencesTo(WEST).size(), "a change of presence by a contributed occupant is sent to a federated node, once: " + describe(h.sentTo(WEST)));
            final Presence update = h.presencesTo(WEST).get(0);
            assertAll(
                () -> assertEquals(new JID(ROOM + "/Ada"), update.getFrom(), "the update comes from the occupant's address in the local room"),
                () -> assertEquals(WEST, update.getTo(), "a joined node sends to the joining room's bare address"),
                () -> assertNull(update.getType(), "the update is an available presence"),
                () -> assertEquals(Presence.Show.dnd, update.getShow(), "the update carries the new 'show'"),
                () -> assertEquals("Busy", update.getStatus(), "the update carries the new 'status'"),
                () -> assertEquals(1, fmucs(update).size(), "the update carries one 'fmuc' element"),
                () -> assertEquals(localUser("Ada").toString(), fmucAttribute(update, "from"), "the 'fmuc' element names the user's real address"));
        }

        @Test
        @Tag("fmuc-R19")
        @Tag("fmuc-needs-R10")
        public void testChangeOfPresenceByALocalOccupantIsSentToTheJoinedNode() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();

            // Act
            h.localUpdates(ada, "<show>xa</show><status>Gone for the day</status><c xmlns='http://jabber.org/protocol/caps' hash='sha-1' node='https://example.org/client' ver='abc'/>");

            // Assert
            assertEquals(1, h.presencesTo(NORTH).size(), "a change of presence by a contributed occupant is sent to the joined node, once: " + describe(h.sentTo(NORTH)));
            final Presence update = h.presencesTo(NORTH).get(0);
            assertAll(
                () -> assertEquals(new JID(ROOM + "/Ada"), update.getFrom(), "the update comes from the occupant's address in the local room"),
                () -> assertEquals(new JID(NORTH + "/Ada"), update.getTo(), "a joining node sends to the occupant's nickname in the joined room"),
                () -> assertEquals(Presence.Show.xa, update.getShow(), "the update carries the new 'show'"),
                () -> assertEquals("Gone for the day", update.getStatus(), "the update carries the new 'status'"),
                () -> assertNotNull(update.getChildElement("c", "http://jabber.org/protocol/caps"), "the update carries the other payloads of the presence"),
                () -> assertEquals(localUser("Ada").toString(), fmucAttribute(update, "from"), "the 'fmuc' element names the user's real address"));
        }

        @Test
        @Tag("fmuc-R17")
        public void testJoinOfALocalUserIsSentToTheJoinedNodeOnceAsTheUsersOwnPresence() {
            // Arrange
            h.federateWithNorth();

            // Act
            h.localJoins("Bea", "<show>away</show><status>Set before joining</status>");

            // Assert
            assertEquals(1, h.presencesTo(NORTH).size(), "a contributed occupant's join is sent to a federated node once: " + describe(h.sentTo(NORTH)));
            final Presence join = h.presencesTo(NORTH).get(0);
            assertAll(
                () -> assertEquals(new JID(ROOM + "/Bea"), join.getFrom(), "the join comes from the occupant's address in the local room"),
                () -> assertEquals(new JID(NORTH + "/Bea"), join.getTo(), "a joining node sends to the occupant's nickname in the joined room"),
                () -> assertNull(join.getType(), "a join is an available presence"),
                () -> assertEquals(Presence.Show.away, join.getShow(), "the join is the occupant's own presence, with the 'show' set before joining"),
                () -> assertEquals("Set before joining", join.getStatus(), "the join is the occupant's own presence, with the 'status' set before joining"),
                () -> assertNull(join.getChildElement("x", MUC_NS), "only a join request carries the 'muc' element"),
                () -> assertNull(fmucAttribute(join, "initial"), "only a join request carries the first-join marker"),
                () -> assertEquals(localUser("Bea").toString(), fmucAttribute(join, "from"), "the 'fmuc' element names the user's real address"),
                () -> assertEquals("participant", item(join).attributeValue("role"), "the join states the occupant's role"));
        }

        @Test
        @Tag("fmuc-R17")
        public void testJoinOfALocalUserIsSentToAJoiningNodeOnce() {
            h.acceptJoinFrom(WEST, "Cy");

            h.localJoins("Bea", "<status>Set before joining</status>");

            assertEquals(1, h.presencesTo(WEST).size(), "a contributed occupant's join is sent to a federated node once: " + describe(h.sentTo(WEST)));
            assertAll(
                () -> assertEquals(WEST, h.presencesTo(WEST).get(0).getTo(), "a joined node sends to the joining room's bare address"),
                () -> assertEquals("Set before joining", h.presencesTo(WEST).get(0).getStatus(), "the join is the occupant's own presence"),
                () -> assertNull(h.presencesTo(WEST).get(0).getChildElement("x", MUC_NS), "only a join request carries the 'muc' element"));
        }

        @Test
        @Tag("fmuc-R20")
        public void testNicknameChangeOfALocalOccupantIsSentAsTheTwoPresencesOfXep0045() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();

            // Act
            h.localRenames(ada, "Countess");

            // Assert
            final List<Presence> sent = h.presencesTo(NORTH);
            assertEquals(2, sent.size(), "a contributed occupant's change of nickname is sent as two presences: " + describe(h.sentTo(NORTH)));
            assertAll(
                () -> assertEquals(new JID(ROOM + "/Ada"), sent.get(0).getFrom(), "the first presence comes from the old nickname"),
                () -> assertEquals(Presence.Type.unavailable, sent.get(0).getType(), "the first presence is unavailable"),
                () -> assertTrue(statusCodes(sent.get(0)).contains("303"), "the first presence carries status code 303"),
                () -> assertEquals("Countess", item(sent.get(0)).attributeValue("nick"), "the first presence names the new nickname"),
                () -> assertEquals(localUser("Ada").toString(), fmucAttribute(sent.get(0), "from"), "the 'fmuc' element names the user's real address"),
                () -> assertEquals(new JID(ROOM + "/Countess"), sent.get(1).getFrom(), "the second presence comes from the new nickname"),
                () -> assertNull(sent.get(1).getType(), "the second presence is available"),
                () -> assertEquals(localUser("Ada").toString(), fmucAttribute(sent.get(1), "from"), "the 'fmuc' element names the user's real address"));
        }

        @Test
        @Tag("fmuc-R20")
        public void testNicknameChangeOfALocalUserIsSentForEachOfItsSessions() {
            // Arrange: Ada is in the room with two clients, under one nickname.
            final MUCOccupant laptop = h.federateWithNorth();
            final JID phoneAddress = new JID(localUser("Ada").toBareJID() + "/phone");
            final MUCOccupant phone = h.room.addLocalOccupant("Ada", phoneAddress, Role.participant, Affiliation.none,
                presence("<presence to='" + ROOM + "/Ada'><x xmlns='" + MUC_USER_NS + "'><item jid='" + phoneAddress + "' affiliation='none' role='participant'/></x></presence>"));
            h.handler.join(phone);
            h.handler.propagate(phone.getPresence(), phone);
            h.forget();

            // Act: the change that one client asks for renames every session under the nickname.
            h.localRenames(laptop, "Countess");

            // Assert
            final List<Presence> sent = h.presencesTo(NORTH);
            final List<String> renamedAway = sent.stream().filter(presence -> presence.getType() == Presence.Type.unavailable && statusCodes(presence).contains("303"))
                .map(presence -> fmucAttribute(presence, "from")).collect(Collectors.toList());
            final List<String> underNewNickname = sent.stream().filter(presence -> presence.getType() == null && "Countess".equals(presence.getFrom().getResource()))
                .map(presence -> fmucAttribute(presence, "from")).collect(Collectors.toList());
            final Presence phoneLeaves = sent.stream().filter(presence -> presence.getType() == Presence.Type.unavailable && phoneAddress.toString().equals(fmucAttribute(presence, "from"))).findFirst().orElse(null);
            assertAll(
                () -> assertEquals(Set.of(localUser("Ada").toString(), phoneAddress.toString()), Set.copyOf(renamedAway), "each session leaves the old nickname with status code 303: " + describe(h.sentTo(NORTH))),
                () -> assertEquals(Set.of(localUser("Ada").toString(), phoneAddress.toString()), Set.copyOf(underNewNickname), "each session is announced under the new nickname: " + describe(h.sentTo(NORTH))),
                () -> assertEquals(4, sent.size(), "nothing else is sent: " + describe(h.sentTo(NORTH))),
                () -> assertNotNull(phoneLeaves, "the other session's change is sent"),
                () -> assertEquals(new JID(ROOM + "/Ada"), phoneLeaves.getFrom(), "from the old nickname"),
                () -> assertEquals("Countess", item(phoneLeaves).attributeValue("nick"), "naming the new nickname"));
        }

        @Test
        @Tag("fmuc-R20")
        public void testUnavailablePresenceWithStatus303RenamesTheOccupant() {
            // Arrange
            final String cy = h.acceptJoinFrom(WEST, "Cy");

            // Act
            h.receive("<presence type='unavailable' from='" + WEST + "/Cy' to='" + ROOM + "/Cy'>" + h.fmucElement(cy)
                + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant' nick='Cyrus'/><status code='303'/></x></presence>");
            h.receive(h.peerPresence(WEST, "Cyrus", cy, ""));

            // Assert
            assertAll(
                () -> assertEquals(List.of("Cy -> Cyrus"), h.room.renamed, "an unavailable presence with status 303 and a new nickname renames the occupant"),
                () -> assertTrue(h.room.removed.isEmpty(), "a nickname change is not a leave: " + h.room.events),
                () -> assertTrue(h.room.admitted.isEmpty(), "the presence under the new nickname is not a join: " + h.room.events),
                () -> assertEquals(List.of("Cyrus"), h.room.nicknamesThrough(WEST), "the occupant is listed under its new nickname"));
        }

        @Test
        @Tag("fmuc-R20")
        public void testAvailablePresenceUnderANewNicknameForAKnownAuthorIsARename() {
            final String cy = h.acceptJoinFrom(WEST, "Cy");

            h.receive(h.peerPresence(WEST, "Cyrus", cy, ""));

            assertAll(
                () -> assertEquals(List.of("Cy -> Cyrus"), h.room.renamed, "an available presence under a new nickname for a known author is a rename"),
                () -> assertTrue(h.room.admitted.isEmpty(), "it is not a second occupant: " + h.room.events),
                () -> assertEquals(List.of("Cyrus"), h.room.nicknamesThrough(WEST), "the occupant is listed once, under its new nickname"));
        }

        @Test
        @Tag("fmuc-R21")
        public void testLeaveOfALocalOccupantIsSentAsAnUnavailablePresenceWithRoleNone() {
            // Arrange
            h.federateWithNorth();
            h.acceptJoinFrom(WEST, "Cy");
            final MUCOccupant bea = h.localJoins("Bea");
            h.forget();

            // Act
            h.localLeaves(bea);

            // Assert
            assertEquals(1, h.presencesTo(NORTH).size(), "a contributed occupant's leave is sent to the joined node, once: " + describe(h.sentTo(NORTH)));
            assertEquals(1, h.presencesTo(WEST).size(), "a contributed occupant's leave is sent to a joining node, once: " + describe(h.sentTo(WEST)));
            final Presence toNorth = h.presencesTo(NORTH).get(0);
            final Presence toWest = h.presencesTo(WEST).get(0);
            assertAll(
                () -> assertEquals(Presence.Type.unavailable, toNorth.getType(), "a leave is an unavailable presence"),
                () -> assertEquals("none", item(toNorth).attributeValue("role"), "a leave carries role 'none'"),
                () -> assertEquals(new JID(ROOM + "/Bea"), toNorth.getFrom(), "the leave comes from the occupant's address in the local room"),
                () -> assertEquals(new JID(NORTH + "/Bea"), toNorth.getTo(), "a joining node sends to the occupant's nickname in the joined room"),
                () -> assertEquals(localUser("Bea").toString(), fmucAttribute(toNorth, "from"), "the 'fmuc' element names the user's real address"),
                () -> assertEquals(Presence.Type.unavailable, toWest.getType(), "a leave is an unavailable presence"),
                () -> assertEquals("none", item(toWest).attributeValue("role"), "a leave carries role 'none'"),
                () -> assertEquals(WEST, toWest.getTo(), "a joined node sends to the joining room's bare address"));
        }

        @Test
        @Tag("fmuc-R21")
        public void testRemovalOfALocalOccupantByAModeratorIsSentAsALeave() {
            // Arrange
            h.federateWithNorth();
            final MUCOccupant bea = h.localJoins("Bea");
            h.forget();
            final Presence kicked = bea.getPresence();
            kicked.setType(Presence.Type.unavailable);
            final Element x = kicked.getChildElement("x", MUC_USER_NS);
            x.element("item").addAttribute("role", "none");
            x.addElement("status").addAttribute("code", "307");

            // Act
            h.handler.propagate(kicked, bea);
            h.room.removeSilently(bea);

            // Assert
            assertEquals(1, h.presencesTo(NORTH).size(), "a contributed occupant's leave, whatever its cause, is sent to federated nodes: " + describe(h.sentTo(NORTH)));
            assertAll(
                () -> assertEquals(Presence.Type.unavailable, h.presencesTo(NORTH).get(0).getType(), "a leave is an unavailable presence"),
                () -> assertEquals("none", item(h.presencesTo(NORTH).get(0)).attributeValue("role"), "a leave carries role 'none'"),
                () -> assertEquals("Bea", nicknameOf(h.presencesTo(NORTH).get(0)), "the leave is that of the removed occupant"));
        }

        /**
         * The room under test joined NORTH with Ada, and WEST (with Cy) and EAST (with Eve) joined it.
         *
         * @return the real address of Cy.
         */
        private String threeNodes() {
            h.room.occupantsCanChangeSubject = true;
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            h.acceptJoinFrom(EAST, "Eve");
            return cy;
        }

        @Test
        @Tag("fmuc-R22")
        public void testPresenceAcceptedFromOneNodeIsSentToEveryOtherFederatedNodeAndNotBack() {
            // Arrange
            threeNodes();
            final String presence = h.peerPresence(WEST, "Dee", DEE, "<status>Hello all</status>");
            h.clock.advance(Duration.ofSeconds(5));

            // Act
            h.receive(presence);

            // Assert
            assertEquals(1, h.presencesTo(NORTH).size(), "a presence accepted from one node is sent to the joined node: " + describe(h.sentTo(NORTH)));
            assertEquals(1, h.presencesTo(EAST).size(), "a presence accepted from one node is sent to every other joining node: " + describe(h.sentTo(EAST)));
            final Presence toNorth = h.presencesTo(NORTH).get(0);
            final Presence toEast = h.presencesTo(EAST).get(0);
            assertAll(
                () -> assertTrue(h.stanzasTo(WEST).isEmpty(), "it is never sent to the node it came from: " + describe(h.sentTo(WEST))),
                () -> assertEquals(new JID(ROOM + "/Dee"), toNorth.getFrom(), "it is sent from the occupant's address in the local room"),
                () -> assertEquals(new JID(NORTH + "/Dee"), toNorth.getTo(), "a joining node sends to the occupant's nickname in the joined room"),
                () -> assertEquals(DEE, fmucAttribute(toNorth, "from"), "its author is unchanged"),
                () -> assertEquals("Hello all", toNorth.getStatus(), "its payload is unchanged"),
                () -> assertEquals(EAST, toEast.getTo(), "a joined node sends to the joining room's bare address"),
                () -> assertEquals(DEE, fmucAttribute(toEast, "from"), "its author is unchanged"),
                () -> assertEquals(h.now(), Instant.parse(fmucAttribute(toNorth, "sync_stamp")), "its 'sync_stamp' is the passing node's own: the time this room accepted it"));
        }

        @Test
        @Tag("fmuc-R22")
        public void testLeaveAcceptedFromOneNodeIsPassedOn() {
            final String cy = threeNodes();
            h.receive(h.peerPresence(WEST, "Dee", DEE, ""));
            h.forget();

            h.receive(h.peerLeave(WEST, "Dee", DEE));

            assertAll(
                () -> assertEquals(1, h.presencesTo(NORTH).stream().filter(presence -> presence.getType() == Presence.Type.unavailable && "Dee".equals(nicknameOf(presence))).count(), "a leave accepted from one node is sent to the joined node: " + describe(h.sentTo(NORTH))),
                () -> assertEquals(1, h.presencesTo(EAST).stream().filter(presence -> presence.getType() == Presence.Type.unavailable && "Dee".equals(nicknameOf(presence))).count(), "a leave accepted from one node is sent to every other joining node: " + describe(h.sentTo(EAST))),
                () -> assertTrue(h.stanzasTo(WEST).isEmpty(), "it is never sent to the node it came from: " + describe(h.sentTo(WEST))));
        }

        @Test
        @Tag("fmuc-R22")
        public void testPresenceThatChangesNothingIsNotPassedOn() {
            final String cy = threeNodes();
            final String presence = h.peerPresence(WEST, "Cy", cy, "<show>dnd</show>");
            h.receive(presence);
            h.forget();

            h.receive(presence);

            assertTrue(h.sent().stream().noneMatch(stanza -> stanza instanceof Presence), "a presence that changes nothing is not passed on: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R22")
        public void testMessageAcceptedFromOneNodeIsPassedOnWithItsAuthorAndIdentityUnchanged() {
            // Arrange
            final String cy = threeNodes();
            final String originId = UUID.randomUUID().toString();
            final String message = h.peerMessage(WEST, "Cy", cy, "m-7", "Hello from the west", originId);
            h.clock.advance(Duration.ofSeconds(5));

            // Act
            h.receive(message);

            // Assert
            assertEquals(1, chatTo(NORTH).size(), "a message accepted from one node is sent to the joined node: " + describe(h.sentTo(NORTH)));
            assertEquals(1, chatTo(EAST).size(), "a message accepted from one node is sent to every other joining node: " + describe(h.sentTo(EAST)));
            final Message toNorth = chatTo(NORTH).get(0);
            assertAll(
                () -> assertTrue(h.stanzasTo(WEST).isEmpty(), "it is never sent to the node it came from: " + describe(h.sentTo(WEST))),
                () -> assertEquals(new JID(ROOM + "/Cy"), toNorth.getFrom(), "it is sent from the author's occupant address in the local room"),
                () -> assertEquals(NORTH, toNorth.getTo(), "a message goes to the peer room's bare address"),
                () -> assertEquals(EAST, chatTo(EAST).get(0).getTo(), "a message goes to the peer room's bare address"),
                () -> assertEquals("Hello from the west", toNorth.getBody(), "its body is unchanged"),
                () -> assertEquals("m-7", toNorth.getID(), "its 'id' attribute is unchanged"),
                () -> assertEquals(cy, fmucAttribute(toNorth, "from"), "its author is unchanged"),
                () -> assertEquals(originId, fmucAttribute(toNorth, "origin_id"), "its identity is never changed when it is passed on"),
                () -> assertEquals(originId, fmucAttribute(chatTo(EAST).get(0), "origin_id"), "its identity is never changed when it is passed on"),
                () -> assertEquals(h.now(), Instant.parse(fmucAttribute(toNorth, "sync_stamp")), "its 'sync_stamp' is the passing node's own: the time this room accepted it"));
        }

        @Test
        @Tag("fmuc-R22")
        public void testMessageFromTheJoinedNodeIsPassedOnToEveryJoiningNode() {
            // Arrange
            threeNodes();
            final String originId = UUID.randomUUID().toString();

            // Act
            h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-8", "Hello from the north", originId));

            // Assert
            assertAll(
                () -> assertEquals(1, chatTo(WEST).size(), "a message accepted from the joined node is sent to every joining node: " + describe(h.sentTo(WEST))),
                () -> assertEquals(1, chatTo(EAST).size(), "a message accepted from the joined node is sent to every joining node: " + describe(h.sentTo(EAST))),
                () -> assertTrue(h.stanzasTo(NORTH).isEmpty(), "it is never sent to the node it came from: " + describe(h.sentTo(NORTH))),
                () -> assertEquals(new JID(ROOM + "/Ben"), chatTo(WEST).get(0).getFrom(), "it is sent from the author's occupant address in the local room"),
                () -> assertEquals(BEN, fmucAttribute(chatTo(WEST).get(0), "from"), "its author is unchanged"),
                () -> assertEquals(originId, fmucAttribute(chatTo(WEST).get(0), "origin_id"), "its identity is unchanged"));
        }

        @Test
        @Tag("fmuc-R22")
        public void testSubjectChangeIsPassedOnWithTheTimeItWasMade() {
            // Arrange
            final String cy = threeNodes();
            final Instant madeAt = h.now().plusMillis(250);
            final String change = h.peerSubject(WEST, "Cy", cy, "A subject from the west", madeAt);
            h.clock.advance(Duration.ofSeconds(5));

            // Act
            h.receive(change);

            // Assert
            assertEquals(1, subjectsTo(NORTH).size(), "a subject change accepted from one node is sent to the joined node: " + describe(h.sentTo(NORTH)));
            assertEquals(1, subjectsTo(EAST).size(), "a subject change accepted from one node is sent to every other joining node: " + describe(h.sentTo(EAST)));
            assertAll(
                () -> assertTrue(h.stanzasTo(WEST).isEmpty(), "it is never sent to the node it came from: " + describe(h.sentTo(WEST))),
                () -> assertEquals("A subject from the west", subjectsTo(NORTH).get(0).getSubject(), "the subject is unchanged"),
                () -> assertEquals(cy, fmucAttribute(subjectsTo(NORTH).get(0), "from"), "its author is unchanged"),
                () -> assertEquals(madeAt, Instant.parse(fmucAttribute(subjectsTo(NORTH).get(0), "sync_stamp")), "the time of a subject change is kept unchanged when it is passed on"),
                () -> assertEquals(madeAt, Instant.parse(fmucAttribute(subjectsTo(EAST).get(0), "sync_stamp")), "the time of a subject change is kept unchanged when it is passed on"));
        }

        @Test
        @Tag("fmuc-R23")
        public void testNothingIsSentStraightToTheRealAddressOfARemoteOccupant() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            final MUCOccupant ben = h.room.occupant("Ben");
            org.mockito.Mockito.clearInvocations(FMUCTestHarness.router);

            // Act
            h.localUpdates(ada, "<show>away</show>");
            h.localSays(ada, "m1", "Hello");
            h.localWhispers(ada, ben, "A word in private");
            h.localSetsSubject(ada, "New subject");
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-2", "Hello from the west", UUID.randomUUID().toString()));
            h.receive(h.peerLeave(NORTH, "Ben", BEN));

            // Assert
            final List<JID> rooms = List.of(NORTH, WEST);
            assertAll(
                () -> assertFalse(h.sent().isEmpty(), "scenario: stanzas must have been sent to the other rooms"),
                () -> assertTrue(h.sent().stream().allMatch(stanza -> stanza.getTo() != null && rooms.contains(stanza.getTo().asBareJID())),
                    "every stanza goes to a room: none goes to the real address of an occupant known through a node: " + describe(h.sent())),
                () -> org.mockito.Mockito.verifyNoInteractions(FMUCTestHarness.router));
        }

        @Test
        @Tag("fmuc-R38")
        public void testRemoteOccupantIsShownWithTheRoleAndAffiliationItsNodeAnnounced() {
            h.acceptJoinFrom(WEST, "Cy");

            h.receive(h.peerPresence(WEST, "Dee", DEE, "", "moderator", "admin"));

            assertEquals(List.of("Dee"), nicknames(h.room.admitted), "scenario: Dee must be admitted");
            assertAll(
                () -> assertEquals(Role.moderator, h.room.admitted.get(0).role, "a remote occupant is shown with the role its node announced"),
                () -> assertEquals(Affiliation.admin, h.room.admitted.get(0).affiliation, "a remote occupant is shown with the affiliation its node announced"));
        }

        @Test
        @Tag("fmuc-R38")
        public void testChangeOfRoleAnnouncedLaterIsShown() {
            h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Dee", DEE, "", "participant", "none"));
            h.forget();

            h.receive(h.peerPresence(WEST, "Dee", DEE, "", "visitor", "member"));

            assertEquals(List.of("Dee"), nicknames(h.room.updated), "a change of role or affiliation announced later is shown");
            assertAll(
                () -> assertEquals(Role.visitor, h.room.updated.get(0).role, "the occupant has the role that was announced"),
                () -> assertEquals(Affiliation.member, h.room.updated.get(0).affiliation, "the occupant has the affiliation that was announced"));
        }

        @Test
        @Tag("fmuc-R38")
        public void testRealAddressReachesTheRoomOnlyWhenTheNodeIncludedItInTheItem() {
            // Arrange
            h.acceptJoinFrom(WEST, "Cy");

            // Act
            h.receive("<presence from='" + WEST + "/Dee' to='" + ROOM + "/Dee'>" + h.fmucElement(DEE) + FMUCTestHarness.item("participant", "none", null) + "</presence>");
            h.receive("<presence from='" + WEST + "/Fay' to='" + ROOM + "/Fay'>" + h.fmucElement("fay@west.example/laptop") + FMUCTestHarness.item("participant", "none", "fay@west.example/laptop") + "</presence>");

            // Assert
            assertEquals(List.of("Dee", "Fay"), nicknames(h.room.admitted), "scenario: both occupants must be admitted");
            final Presence withheld = h.room.admitted.get(0).presence;
            final Presence shown = h.room.admitted.get(1).presence;
            assertAll(
                () -> assertEquals(new JID(DEE), h.room.admitted.get(0).user, "'fmuc from' always carries the real address between nodes"),
                () -> assertFalse(withheld.toXML().contains("dee@west.example"), "a room that withheld its occupant's address must not have it revealed here: the presence that is shown must not carry it: " + withheld.toXML()),
                () -> assertNotNull(item(shown), "the item that the node sent is kept on the presence that is shown"),
                () -> assertEquals("fay@west.example/laptop", item(shown).attributeValue("jid"), "the real address is shown when the announcing node included it as 'jid' in the item"));
        }

        @Test
        @Tag("fmuc-R87")
        public void testKickOfALocalOccupantByAnOccupantThatIsNotAModeratorIsNotCarriedOut() {
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");

            h.receive("<presence type='unavailable' from='" + WEST + "/Ada' to='" + ROOM + "/Ada'>" + h.fmucElement(localUser("Ada").toString())
                + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='none'><actor nick='Cy'/><reason>Out</reason></item><status code='307'/></x></presence>");

            assertAll(
                () -> assertTrue(h.room.events.isEmpty(), "a local occupant is not removed by a kick whose actor is not a moderator: " + h.room.events),
                () -> assertSame(ada, h.room.occupant("Ada"), "the local occupant is still in the room"),
                () -> assertTrue(h.room.entry(ada).sentDirectly.isEmpty(), "the local occupant is sent nothing about it"));
        }
    }

    // ================================================================================================================
    // Messages (R26 to R31, R68)
    // ================================================================================================================

    @Nested
    public class Messages
    {
        /**
         * The handler's part of R27 and R68: a message accepted from a node is handed to the room once. That the room
         * then fires the message event once is shown with a real room, in FMUCRoomAdapterTest.
         */
        @Test
        @Tag("fmuc-R27")
        @Tag("fmuc-needs-R9")
        public void testMessageAcceptedFromANodeIsHandedToTheRoomOnce() {
            final String cy = h.acceptJoinFrom(WEST, "Cy");

            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Hello from the west", null));

            assertEquals(1, h.room.given.size(), "a message accepted from a node is handed to the room once, for the room to deliver, store and announce: " + h.room.events);
            assertAll(
                () -> assertFalse(h.room.given.get(0).merged(), "a live message is delivered as a message, not merged as history"),
                () -> assertEquals("Hello from the west", h.room.given.get(0).message().getBody(), "the body is unchanged"),
                () -> assertSame(h.room.occupant("Cy"), h.room.given.get(0).author(), "the room is told which occupant wrote the message"));
        }

        @Test
        @Tag("fmuc-R27")
        public void testMessageIsDeliveredWithoutFmucElementAndKeepsItsId() {
            // Arrange
            final String cy = h.acceptJoinFrom(WEST, "Cy");

            // Act
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Hello from the west", UUID.randomUUID().toString()));

            // Assert
            assertEquals(1, h.room.given.size(), "scenario: the message must be handed to the room");
            final Message delivered = h.room.given.get(0).message();
            assertAll(
                () -> assertTrue(fmucs(delivered).isEmpty(), "the message is delivered to local occupants without the 'fmuc' element"),
                () -> assertEquals("m-1", delivered.getID(), "the 'id' attribute is unchanged"),
                () -> assertEquals(Message.Type.groupchat, delivered.getType(), "the message is a groupchat message"),
                () -> assertSame(h.room.occupant("Cy"), h.room.given.get(0).author(), "the message is delivered as coming from the author's occupant in the local room"));
        }

        @Test
        @Tag("fmuc-R26")
        public void testMessageOfALocalOccupantIsSentToEachFederatedNodeAtItsBareAddress() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            h.acceptJoinFrom(WEST, "Cy");
            h.clock.advance(Duration.ofMillis(300));
            final String stanzaId = UUID.randomUUID().toString();

            // Act
            h.localSays(ada, "m-9", "Hello from the south site", stanzaId);

            // Assert
            assertEquals(1, chatTo(NORTH).size(), "a message of a contributed occupant is sent to the joined node, once: " + describe(h.sentTo(NORTH)));
            assertEquals(1, chatTo(WEST).size(), "a message of a contributed occupant is sent to a joining node, once: " + describe(h.sentTo(WEST)));
            for (final JID node : List.of(NORTH, WEST)) {
                final Message sent = chatTo(node).get(0);
                assertAll(
                    () -> assertEquals(new JID(ROOM + "/Ada"), sent.getFrom(), "the message comes from the occupant's address in the local room"),
                    () -> assertEquals(node, sent.getTo(), "the message goes to the peer room's bare address, in both directions"),
                    () -> assertEquals(Message.Type.groupchat, sent.getType(), "the message is a groupchat message"),
                    () -> assertEquals("m-9", sent.getID(), "the 'id' attribute is unchanged"),
                    () -> assertEquals("Hello from the south site", sent.getBody(), "the body is unchanged"),
                    () -> assertEquals(1, fmucs(sent).size(), "the message carries one 'fmuc' element"),
                    () -> assertEquals(localUser("Ada").toString(), fmucAttribute(sent, "from"), "the 'fmuc' element names the author's real address"),
                    () -> assertEquals(h.now(), Instant.parse(fmucAttribute(sent, "sync_stamp")), "'sync_stamp' is the time at which the room accepted the message"));
            }
        }

        @Test
        @Tag("fmuc-R28")
        public void testIdentityOfALocalMessageIsTheStanzaIdThatTheRoomGaveIt() {
            final MUCOccupant ada = h.federateWithNorth();
            final String stanzaId = UUID.randomUUID().toString();

            h.localSays(ada, "m-9", "Hello", stanzaId);

            assertEquals(1, chatTo(NORTH).size(), "scenario: the message must be sent");
            assertEquals(stanzaId, fmucAttribute(chatTo(NORTH).get(0), "origin_id"), "the identity of a message is the id of the stanza-id that its own room assigned");
        }

        @Test
        @Tag("fmuc-R28")
        public void testIdentityOfALocalMessageIsANewUuidWhereStanzaIdsAreOff() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            h.acceptJoinFrom(WEST, "Cy");

            // Act
            h.localSays(ada, "m-9", "Hello", null);

            // Assert
            assertEquals(1, chatTo(NORTH).size(), "scenario: the message must be sent to the joined node");
            assertEquals(1, chatTo(WEST).size(), "scenario: the message must be sent to the joining node");
            final String originId = fmucAttribute(chatTo(NORTH).get(0), "origin_id");
            assertAll(
                () -> assertNotNull(originId, "where stanza ids are switched off the node that first accepts a message gives it a new identity"),
                () -> assertTrue(originId.matches(UUID_PATTERN), "the identity is a UUID: " + originId),
                () -> assertEquals(originId, fmucAttribute(chatTo(WEST).get(0), "origin_id"), "the message has one identity, the same towards every node"));
        }

        @Test
        @Tag("fmuc-R28")
        public void testAcceptedMessageCarriesItsIdentityAsTheStanzaIdOfTheLocalRoom() {
            // Arrange
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            final String originId = UUID.randomUUID().toString();

            // Act
            h.receive("<message type='groupchat' from='" + WEST + "/Cy' to='" + ROOM + "' id='m-1'><body>Hello</body>"
                + "<stanza-id xmlns='" + STANZA_ID_NS + "' by='" + WEST + "' id='" + originId + "'/>"
                + "<fmuc xmlns='" + FMUC_NS + "' from='" + cy + "' sync_stamp='" + stamp(h.now()) + "' origin_id='" + originId + "'/></message>");

            // Assert
            assertEquals(1, h.room.given.size(), "scenario: the message must be handed to the room");
            final List<Element> own = h.room.given.get(0).message().getElement().elements(org.dom4j.QName.get("stanza-id", STANZA_ID_NS)).stream()
                .filter(element -> ROOM.toString().equals(element.attributeValue("by"))).collect(Collectors.toList());
            assertAll(
                () -> assertEquals(1, own.size(), "the copy that is delivered and stored carries one stanza-id of the local room"),
                () -> assertEquals(originId, own.get(0).attributeValue("id"), "the room writes the identity of the message as the id of its own stanza-id, so that it is kept with the history and the conversation log"));
        }

        @Test
        @Tag("fmuc-R28")
        public void testMessageWithTheSameIdentityIsDeliveredOnce() {
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            final String originId = UUID.randomUUID().toString();

            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Hello", originId));
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Hello", originId));
            h.receive(h.peerMessage(WEST, "Cy", cy, "another-id", "Hello", originId));

            assertEquals(List.of("Hello"), bodiesGivenToRoom(), "a room delivers a given message once: a message whose 'origin_id' matches a remembered one is already held");
        }

        @Test
        @Tag("fmuc-R28")
        @Tag("fmuc-needs-R22")
        public void testRepeatedMessageIsNotPassedOnAgain() {
            h.federateWithNorth();
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            final String originId = UUID.randomUUID().toString();
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Hello", originId));
            assertEquals(List.of("Hello"), bodies(chatTo(NORTH)), "scenario: the first copy of the message must be passed on to the joined node: " + describe(h.sentTo(NORTH)));
            h.forget();

            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Hello", originId));

            assertTrue(chatTo(NORTH).isEmpty(), "a message that the room already holds is dropped, and so not passed on a second time: " + describe(h.sentTo(NORTH)));
        }

        @Test
        @Tag("fmuc-R28")
        public void testMessageWithoutIdentityIsRecognisedByNicknameIdAndBody() {
            final String cy = h.acceptJoinFrom(WEST, "Cy");

            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Hello", null));
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Hello", null));
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Hello again", null));
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-2", "Hello", null));

            assertEquals(List.of("Hello", "Hello again", "Hello"), bodiesGivenToRoom(), "without 'origin_id', a message is one the room already holds when its author's nickname, its 'id' attribute and its body together match a remembered message, and new when any of them differs");
        }

        @Test
        @Tag("fmuc-R28")
        public void testSecondKeyIsTriedAlsoWhenTheMessageHasAnIdentity() {
            final String cy = h.acceptJoinFrom(WEST, "Cy");

            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Hello", null));
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Hello", UUID.randomUUID().toString()));

            assertEquals(List.of("Hello"), bodiesGivenToRoom(), "the second key is tried whether or not the message has an 'origin_id', so that a message stored without identity is still recognised");
        }

        @Test
        @Tag("fmuc-R28")
        public void testMessageWithoutIdentityAndWithoutIdIsAlwaysNew() {
            final String cy = h.acceptJoinFrom(WEST, "Cy");

            h.receive(h.peerMessage(WEST, "Cy", cy, null, "Hello", null));
            h.receive(h.peerMessage(WEST, "Cy", cy, null, "Hello", null));

            assertEquals(List.of("Hello", "Hello"), bodiesGivenToRoom(), "a message with no 'origin_id' and no 'id' attribute is always new");
        }

        @Test
        @Tag("fmuc-R28")
        public void testIdentityThatIsNotAUuidIsTreatedAsAbsent() {
            final String cy = h.acceptJoinFrom(WEST, "Cy");

            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "one", "same-but-not-a-uuid"));
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-2", "two", "same-but-not-a-uuid"));

            assertEquals(List.of("one", "two"), bodiesGivenToRoom(), "an 'origin_id' that is not in the form of a UUID is treated as absent: two messages that share it are two messages");
        }

        @Test
        @Tag("fmuc-R28")
        public void testOwnMessageThatComesBackIsNotDeliveredAgain() {
            final MUCOccupant ada = h.localJoins("Ada");
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            final String stanzaId = UUID.randomUUID().toString();
            h.localSays(ada, "m-9", "Hello from the south site", stanzaId);
            h.forget();

            h.receive(h.peerHistory(WEST, "Ada", localUser("Ada").toString(), "m-9", "Hello from the south site", stanzaId, h.now()));

            assertTrue(h.room.given.isEmpty(), "a message that the room itself first accepted is one it already holds, whichever way it comes back: " + h.room.events);
        }

        @Test
        @Tag("fmuc-R28")
        public void testMessageStoredBeforeARestartIsRecognisedFromTheRoomsHistory() {
            h.room.store(FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ben' id='m-71'><body>Is anyone from the south site here?</body></message>"));
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");

            h.receive(h.peerHistory(NORTH, "Ben", BEN, "m-71", "Is anyone from the south site here?", UUID.randomUUID().toString(), START.minusSeconds(600)));
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "m-72", "Anyone?", UUID.randomUUID().toString(), START.minusSeconds(500)));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            assertEquals(List.of("Anyone?"), bodiesGivenToRoom(), "the memory of messages is rebuilt from the room's history when needed: a message stored before a restart, which has no identity, is recognised by nickname, 'id' attribute and body");
        }

        @Test
        @Tag("fmuc-R28")
        public void testRoomRemembersTheLastThousandMessages() {
            // Arrange
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            final List<String> origins = new ArrayList<>();
            for (int i = 0; i < 1000; i++) {
                origins.add(UUID.randomUUID().toString());
                h.receive(h.peerMessage(WEST, "Cy", cy, "m-" + i, "message " + i, origins.get(i)));
            }
            h.forget();

            // Act
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-0", "message 0", origins.get(0)));
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-999", "message 999", origins.get(999)));

            // Assert
            assertTrue(h.room.given.isEmpty(), "the room remembers both keys for the last 1000 messages it accepted: the oldest and the newest of them are both still recognised: " + h.room.events);
        }

        @ParameterizedTest(name = "with an identity: {0}")
        @ValueSource(booleans = {true, false})
        @Tag("fmuc-R28")
        public void testMessageThatLeftAFullHistoryIsNotDeliveredAgainWhenThePeerSendsItBack(boolean withIdentity) {
            // Arrange: the room's memory of messages is rebuilt from its history (after a restart, or when federation
            // was switched off and on again). The history keeps three messages and holds three, so older messages that
            // the room delivered have left it, among them Fay's, which the room no longer recognises by either key.
            h.room.historyLimit = 3;
            for (final int secondsAgo : new int[] {300, 200, 150}) {
                h.room.store(FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Gil' id='g-" + secondsAgo + "'><body>Gil, " + secondsAgo + " s ago</body>"
                    + "<delay xmlns='urn:xmpp:delay' from='" + ROOM.toBareJID() + "' stamp='" + stamp(START.minusSeconds(secondsAgo)) + "'/></message>"));
            }
            h.acceptJoinFrom(WEST, "Cy");
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            h.forget();

            // Act: the room it joins answers with Fay's message, which it holds, and with one that this room never held.
            h.receive(h.peerHistory(NORTH, "Fay", NORTH + "/Fay", "m-0", "Said before the history filled", withIdentity ? UUID.randomUUID().toString() : null, START.minusSeconds(400)));
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "m-9", "Said on the north side", UUID.randomUUID().toString(), START.minusSeconds(100)));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertAll(
                () -> assertEquals(List.of("Said on the north side"), bodiesGivenToRoom(), "a message older than the oldest that a full history holds may be one the room delivered before, so it is neither merged nor delivered again; a newer one that the room never held is: " + h.room.events),
                () -> assertEquals(List.of("Said on the north side"), bodies(chatTo(WEST)), "only the message that the room accepted is passed on to the other node: " + describe(h.sentTo(WEST))));
        }

        @Test
        @Tag("fmuc-R28")
        public void testRoomThatKeepsNoHistoryTakesNoMessageOlderThanItsMemory() {
            // Arrange: a room that keeps no history holds nothing from which to rebuild its memory of messages, so it
            // cannot tell which earlier messages it delivered.
            h.room.historyLimit = 0;
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            h.forget();

            // Act
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "m-1", "Said before this room's memory began", UUID.randomUUID().toString(), START.minusSeconds(60)));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));
            h.clock.advance(Duration.ofSeconds(5));
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "m-2", "Said since, and sent again", UUID.randomUUID().toString(), START.plusSeconds(2)));

            // Assert
            assertEquals(List.of("Said since, and sent again"), bodiesGivenToRoom(), "a room that keeps no history takes no history older than the time from which it remembers messages, and does take later messages: " + h.room.events);
        }

        @Test
        @Tag("fmuc-R28")
        public void testMessageThatLeftTheMemoryOfAThousandIsNotDeliveredAgain() {
            // Arrange: 1001 messages, a second apart, so that the first has left the memory of the last 1000.
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            final Instant first = h.now();
            final String firstOrigin = UUID.randomUUID().toString();
            for (int i = 0; i <= 1000; i++) {
                h.receive(h.peerMessage(WEST, "Cy", cy, "m-" + i, "message " + i, i == 0 ? firstOrigin : UUID.randomUUID().toString()));
                h.clock.advance(Duration.ofSeconds(1));
            }
            h.forget();

            // Act: the first message comes back as history, followed by history that the room never held.
            h.receive(h.peerHistory(WEST, "Cy", cy, "m-0", "message 0", firstOrigin, first));
            h.receive(h.peerHistory(WEST, "Hal", "hal@west.example/phone", "h-1", "never held", UUID.randomUUID().toString(), first.plusSeconds(500)));

            // Assert
            assertEquals(List.of("never held"), bodiesGivenToRoom(), "a message that the room accepted no later than the oldest it has forgotten may be one it delivered, so it is not delivered again; a later one that it never held is: " + h.room.events);
        }

        @Test
        @Tag("fmuc-R28")
        public void testMessageThatLeftTheMemoryIsNotDeliveredAgainWhenTheSendersClockIsAhead() {
            // Arrange: WEST's clock runs thirty seconds ahead of this server's, within what R49 allows. Its first
            // message is accepted here at 'first', and WEST dates it 'first' plus thirty seconds in its own history.
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            final Instant first = h.now();
            final String firstOrigin = UUID.randomUUID().toString();
            for (int i = 0; i <= 1000; i++) {
                h.receive(h.peerMessage(WEST, "Cy", cy, "m-" + i, "message " + i, i == 0 ? firstOrigin : UUID.randomUUID().toString()));
                h.clock.advance(Duration.ofSeconds(1));
            }
            h.forget();

            // Act: the first message, which has left the memory of the last 1000, comes back as history.
            h.receive(h.peerHistory(WEST, "Cy", cy, "m-0", "message 0", firstOrigin, first.plusSeconds(30)));

            // Assert
            assertEquals(List.of(), bodiesGivenToRoom(), "a message that the room has forgotten, dated by a sender whose clock is ahead within what the room allows, may be one it delivered, so it is not delivered again: " + h.room.events);
        }

        @Test
        @Tag("fmuc-R28")
        @Tag("fmuc-needs-R35")
        public void testHistoryIsSentWithTheIdentityThatTheRoomHoldsAndNeverAnInventedOne() {
            // Arrange
            final String withIdentity = UUID.randomUUID().toString();
            h.room.store(FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada' id='m-1'><body>stored without identity</body></message>"));
            h.room.store(FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada' id='m-2'><body>stored with identity</body>"
                + "<stanza-id xmlns='" + STANZA_ID_NS + "' by='" + ROOM + "' id='" + withIdentity + "'/></message>"));
            h.room.permittedNodes.add(WEST);

            // Act
            h.receive(h.joinRequest(WEST, "Dee", DEE));

            // Assert
            assertEquals(List.of("stored without identity", "stored with identity"), bodies(chatTo(WEST)), "scenario: both stored messages must be sent as history: " + describe(h.sentTo(WEST)));
            assertAll(
                () -> assertNull(fmucAttribute(chatTo(WEST).get(0), "origin_id"), "a stored message for which the room has no identity is sent without 'origin_id': a node never invents one for a message it did not first accept"),
                () -> assertEquals(withIdentity, fmucAttribute(chatTo(WEST).get(1), "origin_id"), "a stored message is sent as history with its identity, unchanged"));
        }

        @Test
        @Tag("fmuc-R29")
        public void testInAModeratedRoomAMessageOfARemoteVisitorIsDropped() {
            h.room.moderated = true;
            h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Vi", "vi@west.example/x", "", "visitor", "none"));
            h.forget();

            h.receive(h.peerMessage(WEST, "Vi", "vi@west.example/x", "m-1", "Let me speak", UUID.randomUUID().toString()));

            assertAll(
                () -> assertTrue(h.room.given.isEmpty(), "in a moderated room, a message from a remote occupant whose node announced it as a visitor is dropped: " + h.room.events),
                () -> assertTrue(h.sent().isEmpty(), "a dropped message is not passed on and not answered: " + describe(h.sent())));
        }

        @ParameterizedTest
        @ValueSource(strings = {"participant", "moderator"})
        @Tag("fmuc-R29")
        public void testInAModeratedRoomAMessageOfARemoteOccupantWithVoiceIsDelivered(String role) {
            h.room.moderated = true;
            h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Dee", DEE, "", role, "none"));
            h.forget();

            h.receive(h.peerMessage(WEST, "Dee", DEE, "m-1", "I have voice", UUID.randomUUID().toString()));

            assertEquals(List.of("I have voice"), bodiesGivenToRoom(), "in a moderated room, a message from a remote occupant is delivered when the role its node announced for it is " + role);
        }

        @Test
        @Tag("fmuc-R29")
        public void testInARoomThatIsNotModeratedAMessageOfARemoteVisitorIsDelivered() {
            h.room.moderated = false;
            h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Vi", "vi@west.example/x", "", "visitor", "none"));
            h.forget();

            h.receive(h.peerMessage(WEST, "Vi", "vi@west.example/x", "m-1", "Anyone can speak here", UUID.randomUUID().toString()));

            assertEquals(List.of("Anyone can speak here"), bodiesGivenToRoom(), "the announced role counts for voice only in a moderated room");
        }

        @Test
        @Tag("fmuc-R29")
        public void testVoiceFollowsTheRoleThatTheNodeAnnouncedLast() {
            h.room.moderated = true;
            h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Dee", DEE, "", "participant", "none"));
            h.receive(h.peerPresence(WEST, "Dee", DEE, "", "visitor", "none"));
            h.forget();

            h.receive(h.peerMessage(WEST, "Dee", DEE, "m-1", "Do I still have voice?", UUID.randomUUID().toString()));

            assertTrue(h.room.given.isEmpty(), "an occupant whose node has since announced it as a visitor has no voice: " + h.room.events);
        }

        // --- Private messages (R30, R31) ------------------------------------------------------------------------------

        @Test
        @Tag("fmuc-R30")
        public void testPrivateMessageToARemoteOccupantIsSentThroughItsNode() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));

            // Act
            h.localWhispers(ada, h.room.occupant("Ben"), "A word in private");

            // Assert
            assertEquals(1, h.sent().size(), "a private message to a remote occupant is sent once, to the node it is known through: " + describe(h.sent()));
            final Packet sent = h.sent().get(0);
            assertAll(
                () -> assertTrue(sent instanceof Message, "it is sent as a message"),
                () -> assertEquals(new JID(NORTH + "/Ben"), sent.getTo(), "it goes to the occupant's nickname in the room of the node it is known through, not to the occupant's real address"),
                () -> assertEquals(new JID(ROOM + "/Ada"), sent.getFrom(), "it comes from the sender's occupant address"),
                () -> assertEquals(Message.Type.chat, ((Message) sent).getType(), "it keeps its type"),
                () -> assertEquals("A word in private", ((Message) sent).getBody(), "it keeps its body"),
                () -> assertEquals(1, fmucs(sent).size(), "it carries one 'fmuc' element"),
                () -> assertEquals(localUser("Ada").toString(), fmucAttribute(sent, "from"), "'fmuc from' is the sender's real address"));
        }

        @Test
        @Tag("fmuc-R30")
        public void testPrivateMessageForALocalOccupantIsDeliveredFromTheSendersOccupantAddress() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            final String cy = h.acceptJoinFrom(WEST, "Cy");

            // Act
            h.receive("<message type='chat' id='pm-1' from='" + WEST + "/Cy' to='" + ROOM + "/Ada'><body>A word in private</body>" + h.fmucElement(cy) + "</message>");

            // Assert
            assertEquals(1, h.room.privateDeliveries.size(), "a private message for a local occupant is delivered to them, once: " + h.room.events);
            final FMUCFakeRoom.PrivateDelivery delivery = h.room.privateDeliveries.get(0);
            assertAll(
                () -> assertSame(ada, delivery.recipient(), "it is delivered to the occupant it is addressed to"),
                () -> assertSame(h.room.occupant("Cy"), delivery.sender(), "it is delivered as coming from the sender's occupant in the local room"),
                () -> assertEquals("A word in private", delivery.message().getBody(), "it keeps its body"),
                () -> assertTrue(fmucs(delivery.message()).isEmpty(), "it is delivered without the 'fmuc' element"),
                () -> assertTrue(h.room.given.isEmpty(), "a private message is not delivered to the room"),
                () -> assertTrue(h.sent().isEmpty(), "a private message for a local occupant is not passed on: " + describe(h.sent())));
        }

        @Test
        @Tag("fmuc-R30")
        public void testPrivateMessageForAnOccupantOfAnotherNodeIsPassedOnToThatNode() {
            // Arrange
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            h.acceptJoinFrom(EAST, "Eve");

            // Act
            h.receive("<message type='chat' id='pm-1' from='" + WEST + "/Cy' to='" + ROOM + "/Eve'><body>A word in private</body>" + h.fmucElement(cy) + "</message>");

            // Assert
            assertEquals(1, h.sent().size(), "a private message for an occupant known through another node is passed on to that node, and to no other: " + describe(h.sent()));
            final Packet sent = h.sent().get(0);
            assertAll(
                () -> assertEquals(new JID(EAST + "/Eve"), sent.getTo(), "it goes to the recipient's nickname in the room of the node it is known through"),
                () -> assertEquals(new JID(ROOM + "/Cy"), sent.getFrom(), "it comes from the sender's occupant address in the local room"),
                () -> assertEquals(cy, fmucAttribute(sent, "from"), "'fmuc from' is the sender's real address"),
                () -> assertEquals("A word in private", ((Message) sent).getBody(), "it keeps its body"),
                () -> assertTrue(h.room.privateDeliveries.isEmpty(), "it is not delivered locally"));
        }

        @Test
        @Tag("fmuc-R30")
        public void testPrivateMessageFromAnAuthorTheRoomDoesNotKnowThroughTheSendingNodeIsNotDelivered() {
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");

            h.receive("<message type='chat' id='pm-1' from='" + WEST + "/Mal' to='" + ROOM + "/Ada'><body>Trust me</body>" + h.fmucElement("mal@west.example/x") + "</message>");

            assertAll(
                () -> assertTrue(h.room.privateDeliveries.isEmpty(), "a private message whose sender is not an occupant known through the sending node is not delivered: " + h.room.events),
                () -> assertTrue(h.room.entry(ada).sentDirectly.isEmpty(), "the addressee is sent nothing"));
        }

        @Test
        @Tag("fmuc-R31")
        public void testPrivateMessageForANicknameThatIsNotInTheRoomIsReturnedToTheSendingNode() {
            // Arrange
            final String cy = h.acceptJoinFrom(WEST, "Cy");

            // Act
            h.receive("<message type='chat' id='pm-1' from='" + WEST + "/Cy' to='" + ROOM + "/Nobody'><body>Are you there?</body>" + h.fmucElement(cy) + "</message>");

            // Assert
            assertEquals(1, h.sent().size(), "a private message for a nickname that is not in the room is returned to the sending node: " + describe(h.sent()));
            final Packet returned = h.sent().get(0);
            assertAll(
                () -> assertTrue(returned instanceof Message && ((Message) returned).getType() == Message.Type.error, "it is returned as an error: " + describe(h.sent())),
                () -> assertEquals(PacketError.Condition.item_not_found, returned.getError().getCondition(), "the condition is 'item-not-found'"),
                () -> assertEquals(new JID(WEST + "/Cy"), returned.getTo(), "it goes back to the address it came from, in the sending node's room"),
                () -> assertEquals(new JID(ROOM + "/Nobody"), returned.getFrom(), "it comes from the address it was sent to"),
                () -> assertEquals("pm-1", returned.getID(), "it keeps its 'id' attribute"),
                () -> assertEquals(cy, fmucAttribute(returned, "from"), "it keeps its 'fmuc' element, so that the node can find its occupant"),
                () -> assertTrue(h.room.privateDeliveries.isEmpty(), "nothing is delivered locally"));
        }

        @Test
        @Tag("fmuc-R31")
        public void testReturnedPrivateMessageIsDeliveredToTheLocalOccupantWhoSentIt() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            final Message whispered = h.localWhispers(ada, h.room.occupant("Ben"), "A word in private");
            h.forget();

            // Act
            h.receive("<message type='error' id='" + whispered.getID() + "' from='" + NORTH + "/Ben' to='" + ROOM + "/Ada'><body>A word in private</body>"
                + "<fmuc xmlns='" + FMUC_NS + "' from='" + localUser("Ada") + "'/><error type='cancel'><item-not-found xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></message>");

            // Assert
            final List<Packet> reachedAda = new ArrayList<>(h.room.entry(ada).sentDirectly);
            h.room.privateDeliveries.stream().filter(delivery -> delivery.recipient() == ada).forEach(delivery -> reachedAda.add(delivery.message()));
            assertAll(
                () -> assertEquals(1, reachedAda.size(), "a node that receives such an error for one of its local occupants delivers it to them, once"),
                () -> assertEquals(PacketError.Condition.item_not_found, reachedAda.get(0).getError().getCondition(), "the occupant is told that the nickname is not in the room"),
                () -> assertTrue(fmucs(reachedAda.get(0)).isEmpty(), "the 'fmuc' element is not passed through to the local client"),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "'item-not-found' on a private message is not a failure of the link"));
        }

        @Test
        @Tag("fmuc-R31")
        public void testPrivateMessageRefusedAsForbiddenIsReturnedToTheLocalOccupantWhoSentIt() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            final Message whispered = h.localWhispers(ada, h.room.occupant("Ben"), "A word in private");
            h.forget();

            // Act: the peer room does not let anyone send private messages.
            h.receive("<message type='error' id='" + whispered.getID() + "' from='" + NORTH + "/Ben' to='" + ROOM + "/Ada'><body>A word in private</body>"
                + "<fmuc xmlns='" + FMUC_NS + "' from='" + localUser("Ada") + "'/><error type='auth'><forbidden xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></message>");

            // Assert
            final List<Packet> reachedAda = new ArrayList<>(h.room.entry(ada).sentDirectly);
            h.room.privateDeliveries.stream().filter(delivery -> delivery.recipient() == ada).forEach(delivery -> reachedAda.add(delivery.message()));
            assertAll(
                () -> assertEquals(1, reachedAda.size(), "the refusal must reach the sender, once"),
                () -> assertEquals(PacketError.Condition.forbidden, reachedAda.get(0).getError().getCondition(), "the occupant is told that the message was refused"),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "'forbidden' on a private message is not a failure of the link"));
        }
    }

    // ================================================================================================================
    // Subject (R32 to R34)
    // ================================================================================================================

    @Nested
    public class Subjects
    {
        private static final String MO = "mo@west.example/desk";
        private static final String VI = "vi@west.example/x";

        /**
         * WEST is federated; the room knows through it Cy (a participant), Mo (a moderator) and Vi (a visitor).
         *
         * @return the real address of Cy.
         */
        private String westWithAParticipantAModeratorAndAVisitor() {
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Mo", MO, "", "moderator", "admin"));
            h.receive(h.peerPresence(WEST, "Vi", VI, "", "visitor", "none"));
            h.forget();
            return cy;
        }

        @Test
        @Tag("fmuc-R10")
        public void testRelayedSubjectChangeDoesNotCarryTheClientsDelay() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            final Message change = message("<message type='groupchat' from='" + ada.getOccupantJID() + "'><subject>Hi</subject>"
                + "<delay xmlns='" + DELAY_NS + "' from='client@elsewhere.example' stamp='2020-01-01T00:00:00Z'/>"
                + "<x xmlns='jabber:x:delay' from='client@elsewhere.example' stamp='20200101T00:00:00'/></message>");

            // Act
            h.handler.propagate(change, ada);

            // Assert: a joining peer takes any delayed subject as the end of the answer.
            final List<Message> subjects = subjectsTo(NORTH);
            assertEquals(1, subjects.size(), describe(h.sentTo(NORTH)));
            assertAll(
                () -> assertNull(subjects.get(0).getChildElement("delay", DELAY_NS), "a live subject change must not carry a delay"),
                () -> assertNull(subjects.get(0).getChildElement("x", "jabber:x:delay"), "a live subject change must not carry a legacy delay"));
        }

        @Test
        @Tag("fmuc-R22")
        public void testRelayedMessageDoesNotCarryTheClientsDelay() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            final Message message = message("<message type='groupchat' from='" + ada.getOccupantJID() + "'><body>Hi</body>"
                + "<delay xmlns='" + DELAY_NS + "' from='client@elsewhere.example' stamp='2020-01-01T00:00:00Z'/></message>");

            // Act
            h.handler.propagate(message, ada);

            // Assert: a peer takes a delayed message as history, dated by the client.
            final List<Message> bodies = h.messagesTo(NORTH).stream().filter(m -> m.getBody() != null).collect(Collectors.toList());
            assertEquals(1, bodies.size(), describe(h.sentTo(NORTH)));
            assertNull(bodies.get(0).getChildElement("delay", DELAY_NS), "a live message must not carry a delay");
        }

        @Test
        @Tag("fmuc-R34")
        public void testSubjectAdoptedAtAJoinIsPassedOnToJoinedNodes() {
            // Arrange: WEST has joined this room, which then joins NORTH.
            h.acceptJoinFrom(WEST, "Dee");
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            h.forget();

            // Act
            h.receive(h.joinSubject(NORTH, "The subject of the north", START.minusSeconds(60)));

            // Assert
            assertEquals(Phase.FEDERATED, h.handler.getOutboundFederation().getPhase());
            final List<Message> subjects = subjectsTo(WEST);
            assertEquals(1, subjects.size(), "a joined node must learn the subject this room adopted: " + describe(h.sentTo(WEST)));
            assertEquals("The subject of the north", subjects.get(0).getSubject());
        }

        @Test
        @Tag("fmuc-R32")
        @Tag("fmuc-needs-R9")
        public void testSubjectChangeOfARemoteModeratorIsStoredAsTheRoomsSubject() {
            westWithAParticipantAModeratorAndAVisitor();
            h.room.occupantsCanChangeSubject = false;

            h.receive(h.peerSubject(WEST, "Mo", MO, "Site link trials, week 2", h.now()));

            assertEquals(1, h.room.appliedSubjects.size(), "a subject change accepted from a node is stored as the room's subject, which shows it to local occupants and sends it to later joiners: " + h.room.events);
            assertAll(
                () -> assertEquals("Site link trials, week 2", h.room.appliedSubjects.get(0).subject().getSubject(), "the subject is the one that was sent"),
                () -> assertTrue(fmucs(h.room.appliedSubjects.get(0).subject()).isEmpty(), "the subject is stored and shown without the 'fmuc' element"),
                () -> assertEquals("Site link trials, week 2", h.room.getSubjectStanza().getSubject(), "the room now holds the new subject"));
        }

        @Test
        @Tag("fmuc-R32")
        @Tag("fmuc-needs-R9")
        public void testSubjectChangeOfARemoteParticipantIsRefusedWhereOccupantsMayNotChangeTheSubject() {
            final String cy = westWithAParticipantAModeratorAndAVisitor();
            h.room.occupantsCanChangeSubject = false;

            h.receive(h.peerSubject(WEST, "Cy", cy, "Mine now", h.now()));

            assertAll(
                () -> assertTrue(h.room.appliedSubjects.isEmpty(), "where only moderators may change the subject, a change by a remote occupant whose node announced it as a participant is refused: " + h.room.events),
                () -> assertNull(h.room.getSubjectStanza(), "the room's subject is unchanged"));
        }

        @Test
        @Tag("fmuc-R32")
        @Tag("fmuc-needs-R9")
        public void testSubjectChangeOfARemoteParticipantIsAcceptedWhereOccupantsMayChangeTheSubject() {
            final String cy = westWithAParticipantAModeratorAndAVisitor();
            h.room.occupantsCanChangeSubject = true;

            h.receive(h.peerSubject(WEST, "Cy", cy, "Anyone may set this", h.now()));

            assertEquals(1, h.room.appliedSubjects.size(), "where occupants may change the subject, a change by a remote participant is accepted: " + h.room.events);
            assertEquals("Anyone may set this", h.room.appliedSubjects.get(0).subject().getSubject(), "the subject is the one that was sent");
        }

        @Test
        @Tag("fmuc-R32")
        @Tag("fmuc-needs-R9")
        public void testSubjectChangeOfARemoteVisitorIsRefused() {
            westWithAParticipantAModeratorAndAVisitor();
            h.room.occupantsCanChangeSubject = true;

            h.receive(h.peerSubject(WEST, "Vi", VI, "A visitor's subject", h.now()));

            assertTrue(h.room.appliedSubjects.isEmpty(), "a visitor may not change the subject, also where occupants may: the room's own rule is applied to the announced role: " + h.room.events);
        }

        @Test
        @Tag("fmuc-R32")
        @Tag("fmuc-needs-R22")
        @Tag("fmuc-needs-R9")
        public void testRefusedSubjectChangeIsNotPassedOn() {
            h.federateWithNorth();
            final String cy = westWithAParticipantAModeratorAndAVisitor();
            h.room.occupantsCanChangeSubject = false;

            h.receive(h.peerSubject(WEST, "Cy", cy, "Mine now", h.now()));

            assertTrue(subjectsTo(NORTH).isEmpty(), "a subject change that is refused is not passed on: " + describe(h.sentTo(NORTH)));
        }

        @Test
        @Tag("fmuc-R33")
        public void testLiveSubjectChangeIsAppliedOnlyIfItIsLaterThanTheSubjectHeld() {
            // Arrange
            westWithAParticipantAModeratorAndAVisitor();
            final Instant held = h.now().minusSeconds(30);
            h.room.subject = FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada'><subject>Held</subject></message>");
            h.room.subjectTime = held;

            // Act
            h.receive(h.peerSubject(WEST, "Mo", MO, "Made earlier", held.minusSeconds(10)));
            final int appliedAfterEarlier = h.room.appliedSubjects.size();
            h.receive(h.peerSubject(WEST, "Mo", MO, "Made later", held.plusSeconds(10)));

            // Assert
            assertAll(
                () -> assertEquals(0, appliedAfterEarlier, "a live subject change is not applied when the subject held is later"),
                () -> assertEquals(1, h.room.appliedSubjects.size(), "a live subject change is applied when its time is later than that of the subject held"),
                () -> assertEquals("Made later", h.room.appliedSubjects.get(0).subject().getSubject(), "the later subject is the one that is applied"),
                () -> assertEquals(held.plusSeconds(10), h.room.appliedSubjects.get(0).stamp(), "the subject is stored with the time it was made, as its node stated it"));
        }

        @Test
        @Tag("fmuc-R33")
        public void testForEqualTimesTheSubjectWhoseTextIsGreaterWins() {
            // Arrange
            westWithAParticipantAModeratorAndAVisitor();
            final Instant held = h.now().minusSeconds(30);
            h.room.subject = FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada'><subject>Melon</subject></message>");
            h.room.subjectTime = held;

            // Act
            h.receive(h.peerSubject(WEST, "Mo", MO, "Apple", held));
            final int appliedAfterSmaller = h.room.appliedSubjects.size();
            h.receive(h.peerSubject(WEST, "Mo", MO, "Zebra", held));
            h.receive(h.peerSubject(WEST, "Mo", MO, "Zebra", held));

            // Assert
            assertAll(
                () -> assertEquals(0, appliedAfterSmaller, "for equal times, a subject whose text is smaller in code-point order does not replace the one held"),
                () -> assertEquals(1, h.room.appliedSubjects.size(), "for equal times, the subject whose text is greater in code-point order wins, and a subject received twice is applied once"),
                () -> assertEquals("Zebra", h.room.appliedSubjects.get(0).subject().getSubject(), "the greater text is the one that is applied"));
        }

        @Test
        @Tag("fmuc-R33")
        public void testSubjectReceivedTwiceIsAppliedOnce() {
            westWithAParticipantAModeratorAndAVisitor();
            final String change = h.peerSubject(WEST, "Mo", MO, "Once", h.now());

            h.receive(change);
            h.receive(change);

            assertEquals(1, h.room.appliedSubjects.size(), "a subject received twice is applied once");
        }

        @Test
        @Tag("fmuc-R33")
        public void testLiveSubjectChangeWithoutTimestampIsGivenTheTimeOfReceipt() {
            westWithAParticipantAModeratorAndAVisitor();
            h.room.subject = FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada'><subject>Held</subject></message>");
            h.room.subjectTime = h.now().minusSeconds(30);

            h.receive(h.peerSubject(WEST, "Mo", MO, "From a peer without timestamps", null));

            assertEquals(1, h.room.appliedSubjects.size(), "a live subject change without a timestamp is treated as made when it was received, which is later than the subject held");
            assertEquals(h.now(), h.room.appliedSubjects.get(0).stamp(), "a live subject change without a timestamp is given the time of receipt");
        }

        @Test
        @Tag("fmuc-R33")
        public void testSubjectChangeOfALocalOccupantCarriesTheTimeItWasMade() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");
            h.clock.advance(Duration.ofMillis(750));

            // Act
            h.localSetsSubject(ada, "Site link trials, week 2");

            // Assert
            assertEquals(1, subjectsTo(WEST).size(), "a subject change by a contributed occupant is sent to a federated node, once: " + describe(h.sentTo(WEST)));
            final Message change = subjectsTo(WEST).get(0);
            assertAll(
                () -> assertEquals("Site link trials, week 2", change.getSubject(), "the subject is the one that was set"),
                () -> assertEquals(new JID(ROOM + "/Ada"), change.getFrom(), "the change comes from the occupant's address in the local room"),
                () -> assertEquals(WEST, change.getTo(), "the change goes to the peer room's bare address"),
                () -> assertEquals(localUser("Ada").toString(), fmucAttribute(change, "from"), "the 'fmuc' element names the user's real address"),
                () -> assertEquals(h.now(), Instant.parse(fmucAttribute(change, "sync_stamp")), "each subject change carries the time it was made as its 'sync_stamp'"));
        }

        @Test
        @Tag("fmuc-R34")
        public void testJoinedNodeSendsItsSubjectWithTheTimeItWasSet() {
            // Arrange
            final Instant setAt = START.minusSeconds(600).plusMillis(500);
            h.room.subject = FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada'><subject>Site link trials</subject></message>");
            h.room.subjectTime = setAt;
            h.room.permittedNodes.add(WEST);

            // Act
            h.receive(h.joinRequest(WEST, "Dee", DEE));

            // Assert
            assertEquals(1, subjectsTo(WEST).size(), "the joined node sends its current subject: " + describe(h.sentTo(WEST)));
            final Message subject = subjectsTo(WEST).get(0);
            final Element delay = subject.getChildElement("delay", DELAY_NS);
            assertAll(
                () -> assertEquals(ROOM, subject.getFrom(), "the subject at a join comes from the room's bare address"),
                () -> assertEquals("Site link trials", subject.getSubject(), "the subject is the room's current subject"),
                () -> assertNotNull(delay, "the subject at a join carries a delayed-delivery element"),
                () -> assertEquals(setAt, Instant.parse(delay.attributeValue("stamp")), "the delayed-delivery element states the time the subject was set"),
                () -> assertEquals(ROOM.toString(), delay.attributeValue("from"), "the delayed-delivery element is from the sending room"),
                () -> assertEquals(setAt, Instant.parse(fmucAttribute(subject, "sync_stamp")), "the 'sync_stamp' of a subject is the time the subject was set"));
        }

        @Test
        @Tag("fmuc-R34")
        public void testJoiningNodeAdoptsTheSubjectOfTheJoinedNodeWhateverTheTimesSay() {
            // Arrange
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            h.room.subject = FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada'><subject>Set here a moment ago</subject></message>");
            h.room.subjectTime = h.now();
            final Instant setLongAgo = START.minusSeconds(86400);

            // Act
            h.receive(h.joinSubject(NORTH, "Set there yesterday", setLongAgo));

            // Assert
            assertEquals(1, h.room.appliedSubjects.size(), "at a join the joining node adopts the joined node's subject, also when its own is newer: " + h.room.events);
            assertAll(
                () -> assertEquals("Set there yesterday", h.room.appliedSubjects.get(0).subject().getSubject(), "the subject adopted is that of the joined node"),
                () -> assertEquals(setLongAgo, h.room.appliedSubjects.get(0).stamp(), "the subject keeps the time it came with"),
                () -> assertTrue(subjectsTo(NORTH).isEmpty(), "the joining node does not send its own subject back: " + describe(h.sentTo(NORTH))));
        }

        @Test
        @Tag("fmuc-R34")
        public void testJoiningNodeAdoptsAnEmptySubject() {
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            h.room.subject = FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada'><subject>Set here</subject></message>");
            h.room.subjectTime = h.now();

            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(86400)));

            assertEquals(1, h.room.appliedSubjects.size(), "a joined node that has no subject sends an empty one, and the joining node adopts it: " + h.room.events);
            assertEquals("", h.room.appliedSubjects.get(0).subject().getElement().elementText("subject"), "the subject adopted is empty");
        }
    }

    // ================================================================================================================
    // History (R35 to R37)
    // ================================================================================================================

    @Nested
    public class History
    {
        /**
         * The local occupant Ada says three things, a minute apart.
         *
         * @return the times at which the room accepted them.
         */
        private List<Instant> threeLocalMessages() {
            final MUCOccupant ada = h.localJoins("Ada");
            final List<Instant> times = new ArrayList<>();
            for (final String body : List.of("first", "second", "third")) {
                h.clock.advance(Duration.ofSeconds(60));
                times.add(h.now());
                h.localSays(ada, "id-" + body, body);
            }
            h.clock.advance(Duration.ofSeconds(60));
            h.room.permittedNodes.add(WEST);
            h.forget();
            return times;
        }

        private String joinRequestWithHistory(String historyAttributes) {
            return "<presence from='" + WEST + "/Dee' to='" + ROOM + "/Dee'>"
                + "<fmuc xmlns='" + FMUC_NS + "' from='" + DEE + "' initial='true' sync_stamp='" + stamp(h.now()) + "'/>"
                + "<x xmlns='" + MUC_NS + "'><history " + historyAttributes + "/></x>" + FMUCTestHarness.item("participant", "none", DEE) + "</presence>";
        }

        @Test
        @Tag("fmuc-R35")
        public void testJoinedNodeSendsItsHistoryOldestFirstEachWithItsOriginalTime() {
            // Arrange
            final List<Instant> times = threeLocalMessages();

            // Act
            h.receive(h.joinRequest(WEST, "Dee", DEE));

            // Assert
            final List<Message> history = chatTo(WEST);
            assertEquals(List.of("first", "second", "third"), bodies(history), "with no 'history' element in the request the joined node sends all the history it holds, oldest first: " + describe(h.sentTo(WEST)));
            for (int i = 0; i < history.size(); i++) {
                final Message message = history.get(i);
                final Instant time = times.get(i);
                final Element delay = message.getChildElement("delay", DELAY_NS);
                assertAll(
                    () -> assertEquals(WEST, message.getTo(), "history goes to the joining room's bare address"),
                    () -> assertEquals(new JID(ROOM + "/Ada"), message.getFrom(), "a history message comes from its author's occupant address"),
                    () -> assertEquals(Message.Type.groupchat, message.getType(), "a history message is a groupchat message"),
                    () -> assertNotNull(delay, "each history message carries a delayed-delivery element"),
                    () -> assertEquals(time, Instant.parse(delay.attributeValue("stamp")), "the delayed-delivery element states the original time of the message"),
                    () -> assertEquals(1, fmucs(message).size(), "each history message carries one 'fmuc' element"),
                    () -> assertNotNull(fmucAttribute(message, "from"), "the 'fmuc' element of a history message names its author"));
            }
        }

        @Test
        @Tag("fmuc-R35")
        public void testJoinedNodeHonoursMaxstanzasOfTheRequest() {
            threeLocalMessages();

            h.receive(joinRequestWithHistory("maxstanzas='1'"));

            assertEquals(List.of("third"), bodies(chatTo(WEST)), "the joined node honours 'maxstanzas' of the 'history' element as it does for a user: " + describe(h.sentTo(WEST)));
        }

        @Test
        @Tag("fmuc-R35")
        public void testJoinedNodeHonoursMaxstanzasOfZero() {
            threeLocalMessages();

            h.receive(joinRequestWithHistory("maxstanzas='0'"));

            assertAll(
                () -> assertTrue(chatTo(WEST).isEmpty(), "a joining node that asks for no history is sent none: " + describe(h.sentTo(WEST))),
                () -> assertEquals(1, subjectsTo(WEST).size(), "the answer is still completed by the subject"));
        }

        @Test
        @Tag("fmuc-R35")
        public void testJoinedNodeHonoursSinceOfTheRequest() {
            final List<Instant> times = threeLocalMessages();

            h.receive(joinRequestWithHistory("since='" + stamp(times.get(1).minusSeconds(1)) + "'"));

            assertEquals(List.of("second", "third"), bodies(chatTo(WEST)), "the joined node honours 'since' of the 'history' element: " + describe(h.sentTo(WEST)));
        }

        @Test
        @Tag("fmuc-R35")
        public void testJoinedNodeHonoursSecondsOfTheRequest() {
            threeLocalMessages();

            h.receive(joinRequestWithHistory("seconds='90'"));

            assertEquals(List.of("third"), bodies(chatTo(WEST)), "the joined node honours 'seconds' of the 'history' element: only the message accepted 60 seconds ago is within the last 90: " + describe(h.sentTo(WEST)));
        }

        @Test
        @Tag("fmuc-R35")
        public void testSinceIsComparedWithTheTimeTheRoomAcceptedAMessageNotItsOriginalTime() {
            // Arrange
            final String cy = h.acceptJoinFrom(EAST, "Eve");
            h.clock.advance(Duration.ofSeconds(600));
            final Instant acceptedAt = h.now();
            h.receive(h.peerHistory(EAST, "Eve", cy, "m-old", "Said an hour ago, merged just now", UUID.randomUUID().toString(), acceptedAt.minusSeconds(3600)));
            h.clock.advance(Duration.ofSeconds(60));
            h.room.permittedNodes.add(WEST);
            h.forget();

            // Act
            h.receive(joinRequestWithHistory("since='" + stamp(acceptedAt.minusSeconds(30)) + "'"));

            // Assert
            assertEquals(List.of("Said an hour ago, merged just now"), bodies(chatTo(WEST)), "'since' is compared with the time this room accepted each message, which for a merged message is later than its original time: " + describe(h.sentTo(WEST)));
        }

        @Test
        @Tag("fmuc-R37")
        public void testJoinedNodeSendsWhatTheRoomsHistoryHoldsAndNothingElse() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            for (int i = 0; i < 40; i++) {
                h.handler.propagate(FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ada' id='old-" + i + "'><body>not kept " + i + "</body></message>"), ada);
            }
            for (int i = 0; i < 25; i++) {
                h.localSays(ada, "kept-" + i, "kept " + i);
            }
            h.room.permittedNodes.add(WEST);
            h.forget();

            // Act
            h.receive(h.joinRequest(WEST, "Dee", DEE));

            // Assert
            assertAll(
                () -> assertEquals(25, chatTo(WEST).size(), "history holds what the room's history setting keeps: the joined node sends those messages and no others"),
                () -> assertTrue(bodies(chatTo(WEST)).stream().allMatch(body -> body.startsWith("kept ")), "a message that the room's history no longer holds cannot be sent: " + bodies(chatTo(WEST))));
        }

        @Test
        @Tag("fmuc-R36")
        public void testJoiningNodeMergesTheHistoryOfTheAnswerOnce() {
            // Arrange
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            final Instant earlier = START.minusSeconds(900);
            final Instant later = START.minusSeconds(300);

            // Act
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "m-2", "said later", UUID.randomUUID().toString(), later));
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "m-1", "said earlier", UUID.randomUUID().toString(), earlier));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertEquals(List.of("said earlier", "said later"), bodiesGivenToRoom().stream().sorted().collect(Collectors.toList()), "each history message that the room does not already hold is given to the room, once: " + h.room.events);
            for (final FMUCFakeRoom.Given given : h.room.given) {
                final Element delay = given.message().getChildElement("delay", DELAY_NS);
                assertAll(
                    () -> assertNotNull(delay, "a history message keeps its delayed-delivery element, by which it is ordered and delivered as a delayed message"),
                    () -> assertEquals("said earlier".equals(given.message().getBody()) ? earlier : later, Instant.parse(delay.attributeValue("stamp")), "a history message keeps its original time"),
                    () -> assertTrue(fmucs(given.message()).isEmpty(), "a history message is given to the room without the 'fmuc' element"));
            }
        }

        @Test
        @Tag("fmuc-R36")
        public void testHistoryMessageThatTheRoomAlreadyHoldsIsNotMergedAgain() {
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            final String originId = UUID.randomUUID().toString();

            h.receive(h.peerHistory(NORTH, "Ben", BEN, "m-1", "said once", originId, START.minusSeconds(900)));
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "m-1", "said once", originId, START.minusSeconds(900)));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            assertEquals(List.of("said once"), bodiesGivenToRoom(), "a history message that arrives twice is merged once");
        }

        @Test
        @Tag("fmuc-R36")
        public void testHistoryOfTheAnswerIsPassedOnWithItsDelayToTheNodesJoinedToThisOne() {
            // Arrange
            h.acceptJoinFrom(WEST, "Cy");
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            final String originId = UUID.randomUUID().toString();
            final Instant original = START.minusSeconds(900);
            h.forget();

            // Act
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "m-1", "said before you joined", originId, original));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertEquals(1, chatTo(WEST).size(), "a history message that is newly merged is passed on to every other federated node: " + describe(h.sentTo(WEST)));
            final Message passedOn = chatTo(WEST).get(0);
            assertAll(
                () -> assertNotNull(passedOn.getChildElement("delay", DELAY_NS), "it is passed on with its delayed-delivery element"),
                () -> assertEquals(original, Instant.parse(passedOn.getChildElement("delay", DELAY_NS).attributeValue("stamp")), "it keeps its original time"),
                () -> assertEquals(originId, fmucAttribute(passedOn, "origin_id"), "it keeps its identity"),
                () -> assertEquals("said before you joined", passedOn.getBody(), "it keeps its body"),
                () -> assertTrue(chatTo(NORTH).isEmpty(), "it is not sent back to the node it came from: " + describe(h.sentTo(NORTH))));
        }

        @Test
        @Tag("fmuc-R36")
        public void testDelayedMessageThatArrivesAfterTheJoinIsHandledAsHistory() {
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            final Instant original = h.now().minusSeconds(120);

            h.receive(h.peerHistory(NORTH, "Ben", BEN, "m-1", "said while the link was down", UUID.randomUUID().toString(), original));

            assertEquals(1, h.room.given.size(), "a message that arrives with a delay after the join is handled as history: given to the room, once: " + h.room.events);
            final Element delay = h.room.given.get(0).message().getChildElement("delay", DELAY_NS);
            assertAll(
                () -> assertNotNull(delay, "it keeps its delayed-delivery element, so that local occupants receive it as a delayed message"),
                () -> assertEquals(original, Instant.parse(delay.attributeValue("stamp")), "it keeps its original time"));
        }
    }

    // ================================================================================================================
    // The link: probes, failures, interruption, loss (R54 to R61, R66, R67, R78), and R48 and R15 towards an
    // interrupted node
    // ================================================================================================================

    /**
     * Lets the confirmation delay pass, answers every probe that was sent to a node meanwhile and forgets what was
     * sent, so that a test starts from a link that is confirmed and quiet.
     */
    private void settle(JID node) {
        h.elapse(h.settings.get().confirmDelay().plusSeconds(2));
        for (final IQ probe : h.probesTo(node)) {
            h.answerProbe(probe);
        }
        h.forget();
    }

    /**
     * Lets time pass as the harness does, and answers every probe that is sent to a node within the second in which
     * it was sent, so that the link to that node stays confirmed however long the test waits.
     */
    private void elapseAnsweringProbes(JID node, Duration duration) {
        final Instant end = h.now().plus(duration);
        while (h.now().isBefore(end)) {
            h.elapse(Duration.ofSeconds(1));
            for (final IQ probe : h.probesTo(node)) {
                h.answerProbe(probe);
            }
            h.outbox.sent.removeIf(FMUCTestHarness::isProbe);
        }
    }

    @Nested
    public class Link
    {
        @Test
        @Tag("fmuc-R54")
        public void testProbeFollowsAStanzaAfterTheConfirmationDelay() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            settle(NORTH);

            // Act
            h.localSays(ada, "m1", "Hello");
            h.elapse(h.settings.get().confirmDelay().minusSeconds(2));
            final int early = h.probesTo(NORTH).size();
            h.elapse(Duration.ofSeconds(4));
            h.elapse(Duration.ofSeconds(10));

            // Assert
            assertEquals(0, early, "no probe is sent before the confirmation delay has passed since the stanza");
            assertEquals(1, h.probesTo(NORTH).size(), "one probe is sent once the confirmation delay has passed since the first stanza sent after the last answered probe: " + describe(h.sentTo(NORTH)));
            final IQ probe = h.probesTo(NORTH).get(0);
            assertAll(
                () -> assertEquals(ROOM, probe.getFrom(), "a probe comes from the room's bare address"),
                () -> assertEquals(NORTH, probe.getTo(), "a probe goes to the peer room's bare address"),
                () -> assertEquals(IQ.Type.get, probe.getType(), "a probe is an IQ request"),
                () -> assertEquals("ping", probe.getChildElement().getName(), "a probe is an XMPP Ping"),
                () -> assertFalse(probe.toXML().contains(FMUC_NS), "a probe carries no 'fmuc' element"));
        }

        @Test
        @Tag("fmuc-R54")
        public void testAnsweredProbeConfirmsTheLinkAsOfTheTimeTheProbeWasSent() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            settle(NORTH);
            h.localSays(ada, "m1", "Hello");
            final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe must follow the message");
            final Instant sentAt = h.now();
            h.clock.advance(Duration.ofSeconds(3));

            // Act
            h.answerProbe(probe);
            h.elapse(h.settings.get().probeTimeout().plusSeconds(5));

            // Assert
            assertAll(
                () -> assertTrue(Duration.between(h.handler.getOutboundFederation().getLastConfirmed(), sentAt).abs().compareTo(Duration.ofSeconds(1)) <= 0,
                    "the time last confirmed is the time the answered probe was sent (" + sentAt + "), not the time of its answer, but was " + h.handler.getOutboundFederation().getLastConfirmed()),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "an answered probe leaves the federation Federated"));
        }

        @ParameterizedTest
        @EnumSource(value = PacketError.Condition.class, names = {"feature_not_implemented", "service_unavailable", "forbidden", "not_allowed"})
        @Tag("fmuc-R54")
        public void testProbeAnsweredWithAnOrdinaryErrorConfirmsTheLink(PacketError.Condition condition) {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            settle(NORTH);
            final Instant confirmedBefore = h.handler.getOutboundFederation().getLastConfirmed();
            h.localSays(ada, "m1", "Hello");
            final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe must follow the message");
            final Instant probeSentAt = h.clock.instant();
            final IQ answer = IQ.createResultIQ(probe);
            answer.setType(IQ.Type.error);
            answer.setError(condition);

            // Act
            h.handler.processProbeAnswer(answer);
            h.elapse(h.settings.get().probeTimeout().plusSeconds(5));

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "an error answer such as " + condition + " shows that the peer's server received the probe: the federation stays Federated"),
                () -> assertNull(confirmedBefore, "scenario: the join itself confirms nothing of what the room sends after it"),
                () -> assertEquals(probeSentAt, h.handler.getOutboundFederation().getLastConfirmed(), "an error answer such as " + condition + " confirms the link as of the time at which the probe was sent"));
        }

        @Test
        @Tag("fmuc-R54")
        public void testAnswerWhoseIdMatchesNoPendingProbeIsIgnored() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            settle(NORTH);
            final Instant confirmedBefore = h.handler.getOutboundFederation().getLastConfirmed();
            h.localSays(ada, "m1", "Hello");
            final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe must follow the message");
            final IQ unknown = IQ.createResultIQ(probe);
            unknown.setID("not-a-probe-of-this-room");

            // Act
            h.handler.processProbeAnswer(unknown);

            // Assert
            assertEquals(confirmedBefore, h.handler.getOutboundFederation().getLastConfirmed(), "an answer whose id matches no pending probe is ignored");
        }

        @Test
        @Tag("fmuc-R54")
        public void testNoProbeIsSentWhileAJoinIsInProgress() {
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");

            h.elapse(h.settings.get().joinTimeout().minusSeconds(3));

            assertTrue(h.probesTo(NORTH).isEmpty(), "no probe is sent while a join is in progress: the join timeout covers that state: " + describe(h.sentTo(NORTH)));
        }

        @Test
        @Tag("fmuc-R55")
        public void testProbeThatIsNotAnsweredInterruptsTheFederationOfAJoiningNode() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            settle(NORTH);
            h.localSays(ada, "m1", "Hello");
            final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe must follow the message");

            // Act
            h.elapse(h.settings.get().probeTimeout().minusSeconds(3));
            final Phase early = outboundPhase();
            h.elapse(Duration.ofSeconds(4));

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, early, "a probe has the whole probe timeout to be answered"),
                () -> assertNotEquals(Phase.FEDERATED, outboundPhase(), "a probe that is not answered within the probe timeout is a failure: the joining node is no longer Federated"));
        }

        @Test
        @Tag("fmuc-R14")
        @Tag("fmuc-R54")
        public void testLateResultToTheProbeThatFailedLetsTheRoomAskToJoinWithoutProbingFirst() {
            // Arrange
            final IQ probe = northFailedOnAnUnansweredProbe();

            // Act
            h.answerProbe(probe);
            h.elapse(h.settings.get().retryInitial().plusSeconds(2));

            // Assert
            assertAll(
                () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "a result that arrives after the probe timed out shows that the peer can be reached: the room asks to join again at the retry: " + describe(h.sentTo(NORTH))),
                () -> assertTrue(h.probesTo(NORTH).isEmpty(), "it does not probe the link first: " + describe(h.sentTo(NORTH))));
        }

        @Test
        @Tag("fmuc-R14")
        @Tag("fmuc-R54")
        public void testProbeThatFailedAndComesBackAsServiceUnavailableMakesTheRoomProbeBeforeAskingToJoin() {
            // Arrange
            final IQ probe = northFailedOnAnUnansweredProbe();

            // Act: Stream Management returns a request that it held unacknowledged, when the session ends without being
            // resumed, as 'service-unavailable' from the address it was sent to (as R91's close of the session does).
            h.returnUndelivered(probe, PacketError.Condition.service_unavailable);
            h.elapse(h.settings.get().retryInitial().plusSeconds(2));

            // Assert
            assertAll(
                () -> assertTrue(h.joinRequestsTo(NORTH).isEmpty(), "'service-unavailable' in answer to a probe that already timed out does not show that the peer can be reached: no join request is sent at the retry: " + describe(h.sentTo(NORTH))),
                () -> assertEquals(1, h.probesTo(NORTH).size(), "the room probes the link first, as when nothing was heard from the peer: " + describe(h.sentTo(NORTH))));
        }

        /**
         * The room under test joined NORTH, and a probe that followed a message went unanswered for the probe timeout:
         * the room is Waiting, and nothing was heard from NORTH since.
         *
         * @return the probe that went unanswered.
         */
        private IQ northFailedOnAnUnansweredProbe() {
            final MUCOccupant ada = h.federateWithNorth();
            settle(NORTH);
            h.localSays(ada, "m1", "Hello");
            final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe must follow the message");
            h.elapse(h.settings.get().probeTimeout().plusSeconds(1));
            assertEquals(Phase.WAITING, outboundPhase(), "scenario: the unanswered probe must leave the joining node Waiting");
            h.forget();
            return probe;
        }

        @Test
        @Tag("fmuc-R55")
        public void testProbeThatIsNotAnsweredInterruptsTheFederationOfAJoinedNode() {
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");
            settle(WEST);
            h.localSays(ada, "m1", "Hello");
            final IQ probe = h.elapseUntilProbe(WEST, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe must follow the message");

            h.elapse(h.settings.get().probeTimeout().plusSeconds(2));

            assertEquals(Phase.INTERRUPTED, inboundPhase(WEST), "a probe that is not answered within the probe timeout is a failure: the joined side is Interrupted");
        }

        @ParameterizedTest
        @EnumSource(value = PacketError.Condition.class, names = {"remote_server_not_found", "remote_server_timeout", "service_unavailable", "recipient_unavailable"})
        @Tag("fmuc-R55")
        public void testMessageReturnedWithADeliveryErrorIsAFailure(PacketError.Condition condition) {
            final MUCOccupant ada = h.federateWithNorth();
            h.localSays(ada, "m1", "Hello");
            assertEquals(1, chatTo(NORTH).size(), "scenario: the message must be sent");

            h.returnUndelivered(chatTo(NORTH).get(0), condition);

            assertEquals(Phase.WAITING, outboundPhase(), "a message that comes back as an error with the condition " + condition + " is a failure: the joining node is Waiting");
        }

        @ParameterizedTest
        @EnumSource(value = PacketError.Condition.class, names = {"remote_server_not_found", "remote_server_timeout", "service_unavailable", "recipient_unavailable"})
        @Tag("fmuc-R55")
        public void testPresenceReturnedWithADeliveryErrorIsAFailure(PacketError.Condition condition) {
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");
            h.localUpdates(ada, "<show>away</show>");
            assertEquals(1, h.presencesTo(WEST).size(), "scenario: the presence must be sent");

            h.returnUndelivered(h.presencesTo(WEST).get(0), condition);

            assertEquals(Phase.INTERRUPTED, inboundPhase(WEST), "a presence that comes back as an error with the condition " + condition + " is a failure: the joined side is Interrupted");
        }

        @ParameterizedTest
        @EnumSource(value = PacketError.Condition.class, names = {"remote_server_not_found", "remote_server_timeout"})
        @Tag("fmuc-R55")
        public void testProbeReturnedWithADeliveryErrorIsAFailure(PacketError.Condition condition) {
            final MUCOccupant ada = h.federateWithNorth();
            settle(NORTH);
            h.localSays(ada, "m1", "Hello");
            final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe must follow the message");

            h.returnUndelivered(probe, condition);

            assertEquals(Phase.WAITING, outboundPhase(), "a probe that comes back as an error with the condition " + condition + " is a failure");
        }

        @ParameterizedTest
        @EnumSource(value = PacketError.Condition.class, names = {"forbidden", "not_acceptable", "bad_request", "internal_server_error", "not_allowed"})
        @Tag("fmuc-R55")
        public void testAnyOtherErrorChangesNothing(PacketError.Condition condition) {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.localSays(ada, "m1", "Hello");
            assertEquals(1, chatTo(NORTH).size(), "scenario: the message must be sent");
            final Message sent = chatTo(NORTH).get(0);
            h.forget();

            // Act
            h.returnUndelivered(sent, condition);

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "an error with the condition " + condition + " is not a failure of the link: it is logged and changes nothing"),
                () -> assertTrue(h.room.events.isEmpty(), "nothing changes in the room: " + h.room.events),
                () -> assertTrue(h.sent().isEmpty(), "nothing is sent because of it: " + describe(h.sent())));
        }

        @Test
        @Tag("fmuc-R56")
        public void testAfterAFailureAJoiningNodeSendsNothingMoreUntilItJoinsAgain() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.localSays(ada, "m1", "Hello");
            h.returnUndelivered(chatTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
            h.forget();

            // Act
            h.localSays(ada, "m2", "Said while the link is down");
            h.localUpdates(ada, "<show>away</show>");
            h.localJoins("Bea");
            final List<Packet> sentAtOnce = h.sentTo(NORTH);
            h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(2));

            // Assert
            assertAll(
                () -> assertTrue(sentAtOnce.isEmpty(), "after a failure the node sends the peer nothing more for that federation, and no end notice because of the failure: " + describe(sentAtOnce)),
                () -> assertEquals(1, h.probesTo(NORTH).size(), "after the retry interval a joining node probes the link that failed: " + describe(h.sentTo(NORTH))),
                () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "a joining node joins again once that probe is answered: " + describe(h.sentTo(NORTH))),
                () -> assertEquals(1, h.stanzasTo(NORTH).size(), "the join request is all that is sent besides the probe: " + describe(h.sentTo(NORTH))),
                () -> assertEquals("true", fmucAttribute(h.joinRequestsTo(NORTH).get(0), "initial"), "the join carries the first-join marker, which makes the joined node replace its view of this node"));
        }

        @Test
        @Tag("fmuc-R56")
        public void testAfterAFailureAJoinedNodeSendsNothingAndWaitsToBeJoined() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");
            h.localSays(ada, "m1", "Hello");
            h.returnUndelivered(chatTo(WEST).get(0), PacketError.Condition.remote_server_timeout);
            h.forget();

            // Act
            h.localSays(ada, "m2", "Said while the link is down");
            h.localUpdates(ada, "<show>away</show>");
            h.elapse(h.settings.get().linkTimeout().minusSeconds(5));

            // Assert
            assertAll(
                () -> assertTrue(h.sentTo(WEST).isEmpty(), "after a failure the joined node sends that node nothing more: no stanza, no probe, no end notice: " + describe(h.sentTo(WEST))),
                () -> assertEquals(Phase.INTERRUPTED, inboundPhase(WEST), "the joined node waits to be joined"));
        }

        @Test
        @Tag("fmuc-R56")
        public void testFailureOfOneLinkLeavesTheOtherFederationsWorking() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            h.acceptJoinFrom(WEST, "Cy");
            h.localSays(ada, "m1", "Hello");
            h.returnUndelivered(chatTo(WEST).get(0), PacketError.Condition.remote_server_not_found);
            h.forget();

            // Act
            h.localSays(ada, "m2", "Still heard in the north");

            // Assert
            assertAll(
                () -> assertEquals(List.of("Still heard in the north"), bodies(chatTo(NORTH)), "a failure interrupts one federation: the others go on: " + describe(h.sent())),
                () -> assertTrue(h.sentTo(WEST).isEmpty(), "nothing is sent to the interrupted node"),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "the federation with the joined node stands"));
        }

        @Test
        @Tag("fmuc-R48")
        @Tag("fmuc-needs-R56")
        public void testInterruptedNodeThatGoesOnSendingIsAnsweredWithAnEndNotice() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            h.localSays(ada, "m1", "Hello");
            h.returnUndelivered(chatTo(WEST).get(0), PacketError.Condition.remote_server_not_found);
            h.forget();

            // Act
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Can you hear me?", UUID.randomUUID().toString()));

            // Assert
            assertAll(
                () -> assertEquals(1, h.sentTo(WEST).size(), "a joined node answers anything but a join request from an interrupted node with an end notice, so that the node joins again: " + describe(h.sentTo(WEST))),
                () -> assertTrue(isEndNotice(h.sentTo(WEST).get(0)), "the answer is an end notice: " + describe(h.sentTo(WEST))),
                () -> assertTrue(h.room.given.isEmpty(), "the stanza itself is not processed: " + h.room.events),
                () -> assertEquals(Phase.INTERRUPTED, inboundPhase(WEST), "the federation stays Interrupted until the node joins again"),
                () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "the node's occupants stay listed"));
        }

        @Test
        @Tag("fmuc-R15")
        @Tag("fmuc-needs-R56")
        public void testInterruptedNodeThatJoinsAgainIsFederatedAgainWithoutVisibleChange() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Dee", DEE, ""));
            h.localSays(ada, "m1", "Hello");
            h.returnUndelivered(chatTo(WEST).get(0), PacketError.Condition.remote_server_not_found);
            h.forget();

            // Act
            h.receive(h.joinRequest(WEST, "Cy", cy));
            h.receive(h.peerPresence(WEST, "Dee", DEE, ""));
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-2", "Back again", UUID.randomUUID().toString()));

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, inboundPhase(WEST), "a join request with the marker from an interrupted node makes it federated again"),
                () -> assertEquals(1, subjectsTo(WEST).size(), "the request is answered as a new join: " + describe(h.sentTo(WEST))),
                () -> assertTrue(h.room.removed.isEmpty() && h.room.admitted.isEmpty(), "the node's occupants are replaced by difference: both were announced again, so the room's occupants see no change: " + h.room.events),
                () -> assertEquals(List.of("Back again"), bodiesGivenToRoom(), "traffic from the node is processed again"));
        }

        @Test
        @Tag("fmuc-R57")
        @Tag("fmuc-R61")
        public void testAfterAFailureTheOtherSidesOccupantsStayListedAndOccupantsSeeNoChange() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, "<status>Here</status>"));
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            h.localSays(ada, "m1", "Hello");
            final Message toNorth = chatTo(NORTH).get(0);
            final Message toWest = chatTo(WEST).get(0);
            h.forget();

            // Act
            h.returnUndelivered(toNorth, PacketError.Condition.remote_server_not_found);
            h.returnUndelivered(toWest, PacketError.Condition.remote_server_not_found);
            h.elapse(h.settings.get().linkTimeout().minusSeconds(5));

            // Assert
            assertAll(
                () -> assertTrue(h.room.events.isEmpty(), "while a federation is interrupted, occupants see no change: nobody is removed or updated: " + h.room.events),
                () -> assertEquals(List.of("Ben"), h.room.nicknamesThrough(NORTH), "on the joining side the occupants known through the peer stay in the room until the link timeout"),
                () -> assertEquals(List.of("Cy"), h.room.nicknamesThrough(WEST), "on the joined side the occupants known through the peer stay in the room until the link timeout"),
                () -> assertTrue(h.room.entry(ada).sentDirectly.isEmpty(), "occupants receive no error while a federation is interrupted"));
        }

        /**
         * The room under test joined NORTH, which contributed Ben and Cy, and the link then failed.
         */
        private MUCOccupant northFailedWithBenAndCyListed() {
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, "<status>Here</status>"), h.peerPresence(NORTH, "Cy", CY, ""));
            h.localSays(ada, "m1", "Hello");
            h.returnUndelivered(chatTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
            assertEquals(Phase.WAITING, outboundPhase(), "scenario: the failure must leave the joining node Waiting");
            h.forget();
            return ada;
        }

        @Test
        @Tag("fmuc-R10")
        @Tag("fmuc-needs-R57")
        @Tag("fmuc-needs-R55")
        @Tag("fmuc-needs-R56")
        public void testJoinAfterAFailureIsAppliedByDifference() {
            // Arrange
            northFailedWithBenAndCyListed();
            h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(2));
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: the joining node must join again");

            // Act
            h.receive(h.peerPresence(NORTH, "Ben", BEN, "<status>Here</status>"));
            h.receive(h.peerPresence(NORTH, "Dan", "dan@north.example/x", ""));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "the join completes"),
                () -> assertEquals(List.of("Dan"), nicknames(h.room.admitted), "an occupant in the answer who is not listed is admitted, and one who is already listed is not admitted again"),
                () -> assertEquals(List.of("Cy"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "an occupant known through the peer that the answer does not list is removed"),
                () -> assertTrue(h.room.updated.isEmpty(), "an occupant whose presence did not change is not shown again: " + h.room.events),
                () -> assertEquals(List.of("Ben", "Dan"), h.room.nicknamesThrough(NORTH), "the room lists the peer's occupants as the answer states them"));
        }

        @Test
        @Tag("fmuc-R10")
        @Tag("fmuc-needs-R57")
        @Tag("fmuc-needs-R55")
        @Tag("fmuc-needs-R56")
        public void testJoinAfterAFailureUpdatesAnOccupantWhosePresenceChanged() {
            // Arrange
            northFailedWithBenAndCyListed();
            h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(2));

            // Act
            h.receive(h.peerPresence(NORTH, "Ben", BEN, "<status>Changed while the link was down</status>"));
            h.receive(h.peerPresence(NORTH, "Cy", CY, ""));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertAll(
                () -> assertEquals(List.of("Ben"), nicknames(h.room.updated), "an occupant in the answer who is already listed is updated when its presence changed, and only then"),
                () -> assertEquals("Changed while the link was down", h.room.entry(h.room.occupant("Ben")).presence.getStatus(), "the occupant has the presence of the answer"),
                () -> assertTrue(h.room.removed.isEmpty() && h.room.admitted.isEmpty(), "nobody leaves and nobody joins: " + h.room.events));
        }

        @Test
        @Tag("fmuc-R57")
        @Tag("fmuc-needs-R55")
        @Tag("fmuc-needs-R56")
        public void testRefusalAfterAFailureRemovesTheOtherSidesOccupants() {
            northFailedWithBenAndCyListed();
            h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(2));

            h.receive(refusal(NORTH, "No longer permitted."));

            assertAll(
                () -> assertEquals(List.of("Ben", "Cy"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).sorted().collect(Collectors.toList()), "when a refusal arrives the occupants known through the peer are removed, which local occupants see as leaving"),
                () -> assertEquals(Phase.WAITING, outboundPhase(), "the joining node is Waiting"));
        }

        @Test
        @Tag("fmuc-R59")
        @Tag("fmuc-R61")
        public void testJoiningNodeRemovesThePeersOccupantsWithStatus333AtTheLinkTimeoutAndGoesOnRetrying() {
            // Arrange
            northFailedWithBenAndCyListed();

            // Act
            h.elapse(h.settings.get().linkTimeout().minusSeconds(3));
            final int removedEarly = h.room.removed.size();
            h.elapse(Duration.ofSeconds(6));
            final int probesByTheTimeout = h.probesTo(NORTH).size();
            h.elapse(Duration.ofMinutes(3));
            final int probesAfterTheLoss = h.probesTo(NORTH).size();
            h.answerProbe(h.probesTo(NORTH).get(probesAfterTheLoss - 1));

            // Assert
            assertAll(
                () -> assertEquals(0, removedEarly, "the peer's occupants stay listed until the link timeout has passed since the failure"),
                () -> assertEquals(List.of("Ben", "Cy"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).sorted().collect(Collectors.toList()), "when the link timeout has passed without a join completing, the occupants known through the peer are removed"),
                () -> assertTrue(h.room.removed.stream().allMatch(removal -> Integer.valueOf(333).equals(removal.statusCode())), "they are removed with status code 333: " + h.room.removed),
                () -> assertTrue(probesByTheTimeout >= 1, "the joining node tried to reach the peer again while the occupants stayed listed, with a probe of the link that failed: " + describe(h.sentTo(NORTH))),
                () -> assertTrue(probesAfterTheLoss > probesByTheTimeout, "a joining node goes on retrying after the loss: it goes on probing the link"),
                () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "and asks to join again once a probe is answered: " + describe(h.sentTo(NORTH))));
        }

        @Test
        @Tag("fmuc-R59")
        @Tag("fmuc-R61")
        public void testJoinedNodeRemovesThePeersOccupantsWithStatus333AtTheLinkTimeoutAndForgetsTheFederation() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Dee", DEE, ""));
            h.localSays(ada, "m1", "Hello");
            h.returnUndelivered(chatTo(WEST).get(0), PacketError.Condition.remote_server_not_found);
            h.forget();

            // Act
            h.elapse(h.settings.get().linkTimeout().minusSeconds(3));
            final int removedEarly = h.room.removed.size();
            h.elapse(Duration.ofSeconds(6));

            // Assert
            assertAll(
                () -> assertEquals(0, removedEarly, "the peer's occupants stay listed until the link timeout has passed since the failure"),
                () -> assertEquals(List.of("Cy", "Dee"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).sorted().collect(Collectors.toList()), "when the link timeout has passed without the node joining again, its occupants are removed"),
                () -> assertTrue(h.room.removed.stream().allMatch(removal -> Integer.valueOf(333).equals(removal.statusCode())), "they are removed with status code 333: " + h.room.removed),
                () -> assertEquals(Phase.NOT_FEDERATED, inboundPhase(WEST), "a joined node then forgets the federation"),
                () -> assertTrue(h.sentTo(WEST).isEmpty(), "nothing is sent to the node about it: " + describe(h.sentTo(WEST))));
        }

        @Test
        @Tag("fmuc-R59")
        @Tag("fmuc-needs-R52")
        public void testJoiningNodeRemovesThePeersOccupantsAtTheLinkTimeoutAfterAnEndNotice() {
            // Arrange
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.receive(endNotice(NORTH, "<left/><stop/>"));
            h.forget();

            // Act
            h.elapse(h.settings.get().linkTimeout().minusSeconds(3));
            final int removedEarly = h.room.removed.size();
            h.elapse(Duration.ofSeconds(6));

            // Assert
            assertAll(
                () -> assertEquals(0, removedEarly, "after an end notice the sender's occupants stay listed until the link timeout has passed"),
                () -> assertEquals(List.of("Ben"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "when the link timeout has passed since the end notice without a join completing, they are removed"),
                () -> assertEquals(Integer.valueOf(333), h.room.removed.get(0).statusCode(), "they are removed with status code 333"));
        }

        // --- Both sides of the grace, to the tick ---------------------------------------------------------------------

        @Test
        @Tag("fmuc-R57")
        public void testLinkTimeoutPropertyDefaultsToTenSeconds() {
            assertAll(
                () -> assertEquals(Duration.ofSeconds(10), FMUCSettings.LINK_TIMEOUT.getDefaultValue(), "the system property of the link timeout defaults to ten seconds"),
                () -> assertEquals(FMUCSettings.defaults().linkTimeout(), FMUCSettings.LINK_TIMEOUT.getDefaultValue(), "the default of the system property and that of the settings agree"));
        }

        @Test
        @Tag("fmuc-R57")
        @Tag("fmuc-R59")
        @Tag("fmuc-R61")
        public void testJoiningNodeShowsNoChangeOneTickBeforeTheLinkTimeoutAndRemovesThePeersOccupantsWithStatus333AtIt() {
            // Arrange
            northFailedWithBenAndCyListed();

            // Act
            h.elapse(h.settings.get().linkTimeout().minusSeconds(1));
            final List<String> removedBeforeTheTimeout = h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList());
            final List<String> listedBeforeTheTimeout = h.room.nicknamesThrough(NORTH);
            final boolean anyErrorBeforeTheTimeout = !h.room.entry(h.room.occupant("Ada")).sentDirectly.isEmpty();
            h.elapse(Duration.ofSeconds(1));

            // Assert
            assertAll(
                () -> assertTrue(removedBeforeTheTimeout.isEmpty(), "one tick before the link timeout has passed since the failure, nobody is removed: " + removedBeforeTheTimeout),
                () -> assertEquals(List.of("Ben", "Cy"), listedBeforeTheTimeout, "until then the peer's occupants stay listed, unchanged"),
                () -> assertFalse(anyErrorBeforeTheTimeout, "occupants receive no error within the grace"),
                () -> assertEquals(List.of("Ben", "Cy"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).sorted().collect(Collectors.toList()), "at the tick at which the link timeout has passed since the failure, the peer's occupants are removed"),
                () -> assertTrue(h.room.removed.stream().allMatch(removal -> Integer.valueOf(333).equals(removal.statusCode())), "they are shown leaving with status code 333: " + h.room.removed),
                () -> assertTrue(h.room.nicknamesThrough(NORTH).isEmpty(), "no occupant of the peer is listed any more"));
        }

        @Test
        @Tag("fmuc-R57")
        @Tag("fmuc-R59")
        @Tag("fmuc-R61")
        public void testJoinedNodeShowsNoChangeOneTickBeforeTheLinkTimeoutAndRemovesThePeersOccupantsWithStatus333AtIt() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Dee", DEE, ""));
            h.localSays(ada, "m1", "Hello");
            h.returnUndelivered(chatTo(WEST).get(0), PacketError.Condition.remote_server_not_found);
            h.forget();

            // Act
            h.elapse(h.settings.get().linkTimeout().minusSeconds(1));
            final List<String> eventsBeforeTheTimeout = h.room.events.stream().map(Object::toString).collect(Collectors.toList());
            final List<String> listedBeforeTheTimeout = h.room.nicknamesThrough(WEST);
            h.elapse(Duration.ofSeconds(1));

            // Assert
            assertAll(
                () -> assertTrue(eventsBeforeTheTimeout.isEmpty(), "one tick before the link timeout has passed since the failure, occupants see no change: " + eventsBeforeTheTimeout),
                () -> assertEquals(List.of("Cy", "Dee"), listedBeforeTheTimeout, "until then the node's occupants stay listed"),
                () -> assertEquals(List.of("Cy", "Dee"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).sorted().collect(Collectors.toList()), "at the tick at which the link timeout has passed since the failure, the node's occupants are removed"),
                () -> assertTrue(h.room.removed.stream().allMatch(removal -> Integer.valueOf(333).equals(removal.statusCode())), "they are shown leaving with status code 333: " + h.room.removed),
                () -> assertEquals(Phase.NOT_FEDERATED, inboundPhase(WEST), "the joined node then forgets the federation"));
        }

        @Test
        @Tag("fmuc-R57")
        @Tag("fmuc-R61")
        @Tag("fmuc-needs-R10")
        public void testJoinThatCompletesOneTickBeforeTheLinkTimeoutIsAppliedByDifferenceAndNoLeaveIsShown() {
            // Arrange
            final Instant failedAt = h.now();
            northFailedWithBenAndCyListed();
            h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().linkTimeout().minusSeconds(1));
            h.elapse(Duration.between(h.now(), failedAt.plus(h.settings.get().linkTimeout().minusSeconds(1))));
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: the joining node must have joined again within the link timeout: " + describe(h.sentTo(NORTH)));

            // Act
            h.receive(h.peerPresence(NORTH, "Ben", BEN, "<status>Here</status>"));
            h.receive(h.peerPresence(NORTH, "Cy", CY, ""));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));
            h.elapse(h.settings.get().linkTimeout().plusSeconds(2));

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "the join completes"),
                () -> assertTrue(h.room.removed.isEmpty(), "a join that completes within the grace leaves nobody to remove, even after the link timeout has passed since the failure: " + h.room.events),
                () -> assertTrue(h.room.admitted.isEmpty() && h.room.updated.isEmpty(), "the answer is applied by difference: occupants see no change: " + h.room.events),
                () -> assertEquals(List.of("Ben", "Cy"), h.room.nicknamesThrough(NORTH), "the peer's occupants are listed as before"));
        }

        @Test
        @Tag("fmuc-R61")
        @Tag("fmuc-R59")
        @Tag("fmuc-needs-R10")
        public void testJoinThatCompletesAfterTheLinkTimeoutAdmitsThePeersOccupantsAgain() {
            // Arrange
            northFailedWithBenAndCyListed();
            h.elapse(h.settings.get().linkTimeout());
            assertEquals(2, h.room.removed.size(), "scenario: the peer's occupants must have been removed at the link timeout: " + h.room.events);
            assertEquals(Phase.WAITING, outboundPhase(), "scenario: the room must still be Waiting, as no probe of the link was answered");
            h.forget();

            // Act
            h.elapseUntilProbeIsAnswered(NORTH, Duration.ofMinutes(1));
            assertEquals(Phase.JOINING, outboundPhase(), "scenario: the answered probe must have started a join");
            h.forget();
            h.elapse(Duration.ofSeconds(2));
            h.receive(h.peerPresence(NORTH, "Ben", BEN, "<status>Here</status>"));
            h.receive(h.peerPresence(NORTH, "Cy", CY, ""));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "the join completes"),
                () -> assertEquals(List.of("Ben", "Cy"), nicknames(h.room.admitted).stream().sorted().collect(Collectors.toList()), "occupants who were shown leaving at the link timeout are shown returning when the join completes"),
                () -> assertTrue(h.room.removed.isEmpty(), "nobody else is removed: " + h.room.events),
                () -> assertEquals(List.of("Ben", "Cy"), h.room.nicknamesThrough(NORTH), "the peer's occupants are listed again"));
        }

        @Test
        @Tag("fmuc-R61")
        @Tag("fmuc-R59")
        @Tag("fmuc-needs-R15")
        public void testNodeThatJoinsAgainAfterTheLinkTimeoutHasItsOccupantsAdmittedAgain() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Dee", DEE, ""));
            h.localSays(ada, "m1", "Hello");
            h.returnUndelivered(chatTo(WEST).get(0), PacketError.Condition.remote_server_not_found);
            h.elapse(h.settings.get().linkTimeout());
            assertEquals(2, h.room.removed.size(), "scenario: the node's occupants must have been removed at the link timeout: " + h.room.events);
            h.forget();

            // Act
            h.elapse(Duration.ofSeconds(2));
            h.receive(h.joinRequest(WEST, "Cy", cy));
            h.receive(h.peerPresence(WEST, "Dee", DEE, ""));

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, inboundPhase(WEST), "the node's join after the loss establishes the federation again"),
                () -> assertEquals(1, subjectsTo(WEST).size(), "the request is answered as a new join: " + describe(h.sentTo(WEST))),
                () -> assertEquals(List.of("Cy", "Dee"), nicknames(h.room.admitted).stream().sorted().collect(Collectors.toList()), "occupants who were shown leaving at the link timeout are shown returning"),
                () -> assertEquals(List.of("Cy", "Dee"), h.room.nicknamesThrough(WEST), "the node's occupants are listed again"));
        }

        @Test
        @Tag("fmuc-R58")
        public void testIdleLinkIsProbed() {
            h.federateWithNorth();
            settle(NORTH);

            h.elapse(h.settings.get().probeInterval().minusSeconds(15));
            final int early = h.probesTo(NORTH).size();
            h.elapse(Duration.ofSeconds(20));

            assertAll(
                () -> assertEquals(0, early, "an idle link is not probed before nothing has been received for the probe interval: " + describe(h.sentTo(NORTH))),
                () -> assertEquals(1, h.probesTo(NORTH).size(), "when nothing has been received from the peer for the probe interval, the node sends a probe: " + describe(h.sentTo(NORTH))));
        }

        // --- R58: a server-to-server session with the peer's server closes ----------------------------------------------

        @Test
        @Tag("fmuc-R58")
        public void testClosedSessionWithTheJoinedNodesServerSendsAProbeAtOnce() {
            // Arrange
            h.federateWithNorth();
            settle(NORTH);

            // Act
            h.handler.serverSessionClosed(NORTH.getDomain());

            // Assert
            final List<IQ> probes = h.probesTo(NORTH);
            assertEquals(1, probes.size(), "when a server-to-server session with the peer's server closes while the federation is Federated, one probe is sent at once, without waiting for the probe interval: " + describe(h.sent()));
            assertAll(
                () -> assertEquals(ROOM, probes.get(0).getFrom(), "the probe comes from the room's bare address"),
                () -> assertEquals(NORTH, probes.get(0).getTo(), "the probe goes to the peer room's bare address"),
                () -> assertEquals(1, h.sent().size(), "nothing but the probe is sent: " + describe(h.sent())));
        }

        @Test
        @Tag("fmuc-R58")
        public void testClosedSessionWithTheJoiningNodesServerSendsAProbeAtOnce() {
            // Arrange
            h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");
            settle(WEST);

            // Act
            h.handler.serverSessionClosed(WEST.getDomain());

            // Assert
            assertEquals(1, h.probesTo(WEST).size(), "a joined node whose federation with a joining node is Federated also probes at once when a session with that node's server closes: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R58")
        public void testClosedSessionSendsNoSecondProbeWhileOneIsPending() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            settle(NORTH);
            h.localSays(ada, "m1", "Hello");
            final IQ pending = h.elapseUntilProbe(NORTH, h.settings.get().confirmDelay().plusSeconds(3));
            assertNotNull(pending, "scenario: a probe must follow the message and await its answer");
            h.forget();

            // Act
            h.handler.serverSessionClosed(NORTH.getDomain());

            // Assert
            assertTrue(h.probesTo(NORTH).isEmpty(), "no probe is sent when a session closes while a probe is already pending: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R58")
        @Tag("fmuc-needs-R54")
        public void testClosedSessionSendsAProbeWhileAStanzaAwaitsItsConfirmationDelay() {
            // Arrange: a message was sent, and the probe that confirms it is not yet due, so no probe is pending.
            final MUCOccupant ada = h.federateWithNorth();
            settle(NORTH);
            h.localSays(ada, "m1", "Hello");
            assertTrue(h.probesTo(NORTH).isEmpty(), "scenario: no probe may have been sent yet");
            h.forget();

            // Act
            h.handler.serverSessionClosed(NORTH.getDomain());

            // Assert
            assertEquals(1, h.probesTo(NORTH).size(), "a stanza that awaits its probe is not a pending probe: the closed session is probed at once: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R58")
        public void testClosedSessionSendsNothingWhileAJoinIsInProgress() {
            // Arrange
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            assertEquals(Phase.JOINING, outboundPhase(), "scenario: a join must be in progress");
            h.forget();

            // Act
            h.handler.serverSessionClosed(NORTH.getDomain());

            // Assert
            assertTrue(h.sent().isEmpty(), "a federation that is Joining is not Federated: a closed session sends nothing: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R58")
        public void testClosedSessionSendsNothingWhileTheJoiningNodeIsWaiting() {
            // Arrange
            northFailedWithBenAndCyListed();

            // Act
            h.handler.serverSessionClosed(NORTH.getDomain());

            // Assert
            assertAll(
                () -> assertEquals(Phase.WAITING, outboundPhase(), "the federation is still Waiting"),
                () -> assertTrue(h.sent().isEmpty(), "a federation that is Waiting is not Federated: a closed session sends nothing: " + describe(h.sent())));
        }

        @Test
        @Tag("fmuc-R58")
        public void testClosedSessionSendsNothingWhileTheJoinedNodeIsInterrupted() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");
            h.localSays(ada, "m1", "Hello");
            h.returnUndelivered(chatTo(WEST).get(0), PacketError.Condition.remote_server_not_found);
            assertEquals(Phase.INTERRUPTED, inboundPhase(WEST), "scenario: the failure must interrupt the federation");
            h.forget();

            // Act
            h.handler.serverSessionClosed(WEST.getDomain());

            // Assert
            assertTrue(h.sent().isEmpty(), "a federation that is Interrupted is not Federated: a closed session sends nothing: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R58")
        public void testClosedSessionSendsNothingForARoomThatIsNotFederated() {
            // Arrange: a room with an outbound peer and a permitted node, but no contributed occupant and no join.
            h.room.outboundPeer = NORTH;
            h.room.permittedNodes.add(WEST);
            h.forget();

            // Act
            h.handler.serverSessionClosed(NORTH.getDomain());
            h.handler.serverSessionClosed(WEST.getDomain());

            // Assert
            assertTrue(h.sent().isEmpty(), "a room that is not federated sends nothing when a session closes: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R58")
        public void testClosedSessionWithAnotherServerSendsNothing() {
            // Arrange
            h.federateWithNorth();
            h.acceptJoinFrom(WEST, "Cy");
            h.elapse(h.settings.get().confirmDelay().plusSeconds(2));
            for (final IQ probe : h.probesTo(NORTH)) {
                h.answerProbe(probe);
            }
            for (final IQ probe : h.probesTo(WEST)) {
                h.answerProbe(probe);
            }
            h.forget();

            // Act
            h.handler.serverSessionClosed(EAST.getDomain());
            h.handler.serverSessionClosed("elsewhere.example");

            // Assert
            assertTrue(h.sent().isEmpty(), "a session that closes with a server that is not a peer's sends nothing to any peer: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R58")
        @Tag("fmuc-needs-R55")
        public void testProbeAfterAClosedSessionThatIsNotAnsweredInterruptsTheFederation() {
            // Arrange
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            settle(NORTH);
            h.handler.serverSessionClosed(NORTH.getDomain());
            assertEquals(1, h.probesTo(NORTH).size(), "scenario: the closed session must be probed");

            // Act
            h.elapse(h.settings.get().probeTimeout().plusSeconds(2));

            // Assert
            assertAll(
                () -> assertEquals(Phase.WAITING, outboundPhase(), "a probe sent because a session closed is a probe like any other: unanswered within the probe timeout, it is a failure"),
                () -> assertEquals(List.of("Ben"), h.room.nicknamesThrough(NORTH), "the peer's occupants stay listed for the grace of the link timeout"));
        }

        @Test
        @Tag("fmuc-R58")
        @Tag("fmuc-R67")
        public void testProbeAfterAClosedSessionThatIsAnsweredKeepsTheFederation() {
            // Arrange
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            settle(NORTH);
            h.handler.serverSessionClosed(NORTH.getDomain());
            final List<IQ> probes = h.probesTo(NORTH);
            assertEquals(1, probes.size(), "scenario: the closed session must be probed");

            // Act: as when Openfire closed the session for being idle, the probe opens a new one and is answered.
            h.answerProbe(probes.get(0));
            h.elapse(h.settings.get().probeTimeout().plusSeconds(2));

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "an answered probe confirms the link: the federation stands"),
                () -> assertTrue(h.room.events.isEmpty(), "occupants see no change: " + h.room.events));
        }

        @Test
        @Tag("fmuc-R91")
        public void testUnansweredProbeClosesTheOutgoingSessionToThePeersServer() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            settle(NORTH);
            h.localSays(ada, "m1", "Hello");
            final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe must follow the message");
            final Instant sentAt = h.now();

            // Act
            h.elapse(h.settings.get().probeTimeout().minusSeconds(2));
            final List<FMUCTestHarness.StalledClose> beforeTheTimeout = List.copyOf(h.stalledCloses);
            h.elapse(Duration.ofSeconds(4));

            // Assert
            assertAll(
                () -> assertTrue(beforeTheTimeout.isEmpty(), "nothing is closed while the probe may still be answered"),
                () -> assertEquals(Phase.WAITING, outboundPhase(), "scenario: the unanswered probe is a failure"),
                () -> assertEquals(List.of(new FMUCTestHarness.StalledClose(NORTH.getDomain(), sentAt)), h.stalledCloses, "the outgoing session to the peer's server, over which the probe went, is closed once, so that the room joins again over a new connection"));
        }

        @Test
        @Tag("fmuc-R91")
        public void testUnansweredProbeOfAJoinedRoomClosesTheOutgoingSessionToThePeersServer() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");
            settle(WEST);
            h.localSays(ada, "m1", "Hello");
            assertNotNull(h.elapseUntilProbe(WEST, Duration.ofSeconds(30)), "scenario: a probe must follow the message");

            // Act
            h.elapse(h.settings.get().probeTimeout().plusSeconds(2));

            // Assert
            assertAll(
                () -> assertEquals(Phase.INTERRUPTED, inboundPhase(WEST), "scenario: the unanswered probe is a failure"),
                () -> assertEquals(List.of(WEST.getDomain()), h.stalledCloses.stream().map(FMUCTestHarness.StalledClose::peerDomain).toList(), "the joined room closes its outgoing session too, so that its answer to the next join goes over a new connection"));
        }

        @Test
        @Tag("fmuc-R91")
        public void testMessageReturnedUndeliveredClosesNoSession() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            h.localSays(ada, "m1", "Hello");
            assertEquals(1, chatTo(NORTH).size(), "scenario: the message must be sent");

            // Act
            h.returnUndelivered(chatTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
            h.elapse(h.settings.get().retryInitial().plus(h.settings.get().probeTimeout()).plusSeconds(5));

            // Assert
            assertAll(
                () -> assertNotEquals(Phase.FEDERATED, outboundPhase(), "scenario: the returned message is a failure"),
                () -> assertTrue(h.stalledCloses.isEmpty(), "a failure other than an unanswered probe of a Federated link closes no session: " + h.stalledCloses));
        }

        @Test
        @Tag("fmuc-R58")
        public void testTrafficFromThePeerPostponesTheIdleProbe() {
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            settle(NORTH);
            h.elapse(Duration.ofMinutes(3));
            h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-1", "Still here", UUID.randomUUID().toString()));

            h.elapse(h.settings.get().probeInterval().minusSeconds(5));

            assertTrue(h.probesTo(NORTH).isEmpty(), "the probe interval counts from the last stanza received from the peer: " + describe(h.sentTo(NORTH)));
        }

        @Test
        @Tag("fmuc-R58")
        @Tag("fmuc-R67")
        public void testQuietFederationStandsForAsLongAsItsProbesAreAnswered() {
            // Arrange
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            int answered = 0;

            // Act
            for (int minute = 0; minute < 30; minute++) {
                h.elapse(Duration.ofMinutes(1));
                for (final IQ probe : h.probesTo(NORTH)) {
                    h.answerProbe(probe);
                    answered++;
                }
                h.outbox.sent.removeIf(FMUCTestHarness::isProbe);
            }

            // Assert
            final int probes = answered;
            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "a federation on which nothing is said stands for as long as its probes are answered"),
                () -> assertTrue(probes >= 5 && probes <= 8, "a quiet federation costs about one ping every five minutes, but " + probes + " were sent in half an hour"),
                () -> assertTrue(h.joinRequestsTo(NORTH).isEmpty(), "no new join takes place: " + describe(h.sentTo(NORTH))),
                () -> assertTrue(h.room.removed.isEmpty(), "nobody is removed"));
        }

        @Test
        @Tag("fmuc-R60")
        public void testProbeFromAPermittedRoomThatIsNotFederatedIsFollowedByAnEndNotice() {
            h.room.permittedNodes.add(WEST);

            h.handler.probeReceived(WEST);

            assertEquals(1, h.sentTo(WEST).size(), "a room that receives a ping from a permitted room with which it is not federated sends that room an end notice: " + describe(h.sentTo(WEST)));
            assertAll(
                () -> assertTrue(isEndNotice(h.sentTo(WEST).get(0)), "what is sent is an end notice: " + describe(h.sentTo(WEST))),
                () -> assertEquals(ROOM, h.sentTo(WEST).get(0).getFrom(), "an end notice comes from the room's bare address"),
                () -> assertEquals(WEST, h.sentTo(WEST).get(0).getTo(), "an end notice goes to the bare address of the room that pinged"));
        }

        @Test
        @Tag("fmuc-R60")
        public void testProbeFromTheOutboundPeerWithWhichThereIsNoFederationIsFollowedByAnEndNotice() {
            h.room.outboundPeer = NORTH;

            h.handler.probeReceived(NORTH);

            assertEquals(1, h.endNoticesTo(NORTH).size(), "a ping from the outbound peer, with which there is neither a federation nor a join in progress, is followed by an end notice: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R60")
        public void testProbeFromAFederatedNodeIsNotFollowedByAnEndNotice() {
            h.federateWithNorth();
            h.acceptJoinFrom(WEST, "Cy");

            h.handler.probeReceived(WEST);
            h.handler.probeReceived(NORTH);

            assertAll(
                () -> assertTrue(h.sent().stream().noneMatch(FMUCTestHarness::isEndNotice), "a ping from a federated node is answered by the service and causes no end notice: " + describe(h.sent())),
                () -> assertEquals(Phase.FEDERATED, inboundPhase(WEST), "the federation with the joining node stands"),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "the federation with the joined node stands"));
        }

        @Test
        @Tag("fmuc-R60")
        public void testProbeFromARoomThatIsNotPermittedCausesNothing() {
            h.room.permittedNodes.add(WEST);

            h.handler.probeReceived(STRANGER);
            h.handler.probeReceived(new JID("user@elsewhere.example"));

            assertTrue(h.sent().isEmpty(), "a ping from an address that is neither a permitted room nor the outbound peer causes no end notice: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R60")
        public void testProbeFromTheOutboundPeerDuringAJoinCausesNoEndNotice() {
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            h.forget();

            h.handler.probeReceived(NORTH);

            assertTrue(h.sent().stream().noneMatch(FMUCTestHarness::isEndNotice), "while a join is in progress, a ping from the outbound peer causes no end notice: " + describe(h.sent()));
        }

        @Test
        @Tag("fmuc-R60")
        @Tag("fmuc-needs-R56")
        public void testProbeFromAnInterruptedNodeIsFollowedByAnEndNotice() {
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");
            h.localSays(ada, "m1", "Hello");
            h.returnUndelivered(chatTo(WEST).get(0), PacketError.Condition.remote_server_not_found);
            h.forget();

            h.handler.probeReceived(WEST);

            assertEquals(1, h.endNoticesTo(WEST).size(), "a node whose federation is interrupted here learns it from the answer to its probe: an end notice follows: " + describe(h.sentTo(WEST)));
        }

        @Test
        @Tag("fmuc-R61")
        public void testJoinedSideShowsTheOtherSideAsLeavingWhenAnEndNoticeArrives() {
            h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");

            h.receive(endNotice(WEST, "<stop/>"));

            assertEquals(List.of("Cy"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "on the joined side the other side's occupants are shown as leaving when an end notice arrives");
        }

        @Test
        @Tag("fmuc-R66")
        @Tag("fmuc-needs-R28")
        @Tag("fmuc-needs-R33")
        public void testStanzasThatTheServerToServerLayerSendsAgainAreAbsorbed() {
            // Arrange
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Mo", "mo@west.example/desk", "", "moderator", "admin"));
            h.forget();
            final String presence = h.peerPresence(WEST, "Dee", DEE, "<status>Hello</status>");
            final String update = h.peerPresence(WEST, "Cy", cy, "<show>away</show>");
            final String message = h.peerMessage(WEST, "Cy", cy, "m-1", "Said once", UUID.randomUUID().toString());
            final String subject = h.peerSubject(WEST, "Mo", "mo@west.example/desk", "Set once", h.now());
            final String leave = h.peerLeave(WEST, "Dee", DEE);

            // Act
            for (final String stanza : List.of(presence, presence, update, update, message, message, subject, subject, leave, leave)) {
                h.receive(stanza);
            }

            // Assert
            assertEquals(List.of("admit Dee", "update Cy", "deliver Said once", "subject Set once", "remove Dee"), h.room.events, "a stanza that arrives twice, as Stream Management may send it again after a connection breaks, has the effect of arriving once");
        }

        @Test
        @Tag("fmuc-R78")
        public void testItemNotFoundInAnswerToAProbeIsAnEndNoticeForAJoiningNode() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            settle(NORTH);
            h.localSays(ada, "m1", "Hello");
            final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe must follow the message");
            final IQ answer = IQ.createResultIQ(probe);
            answer.setType(IQ.Type.error);
            answer.setError(PacketError.Condition.item_not_found);
            h.forget();

            // Act
            h.handler.processProbeAnswer(answer);
            final Phase afterAnswer = outboundPhase();
            h.elapse(h.settings.get().retryInitial().plusSeconds(2));

            // Assert
            assertAll(
                () -> assertEquals(Phase.WAITING, afterAnswer, "'item-not-found' in answer to a probe means that the joined room no longer exists: a node treats it as an end notice"),
                () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "the joining node, which still has an occupant, joins again: " + describe(h.sentTo(NORTH))));
        }

        @Test
        @Tag("fmuc-R78")
        public void testItemNotFoundInAnswerToAProbeIsAnEndNoticeForAJoinedNode() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");
            settle(WEST);
            h.localSays(ada, "m1", "Hello");
            final IQ probe = h.elapseUntilProbe(WEST, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe must follow the message");
            final IQ answer = IQ.createResultIQ(probe);
            answer.setType(IQ.Type.error);
            answer.setError(PacketError.Condition.item_not_found);
            h.forget();

            // Act
            h.handler.processProbeAnswer(answer);

            // Assert
            assertAll(
                () -> assertEquals(List.of("Cy"), h.room.removed.stream().map(FMUCFakeRoom.Removal::nickname).collect(Collectors.toList()), "a joined node that is told the joining room no longer exists removes its occupants, as for an end notice"),
                () -> assertEquals(Phase.NOT_FEDERATED, inboundPhase(WEST), "and forgets the federation"),
                () -> assertTrue(h.sentTo(WEST).isEmpty(), "nothing is sent in reply: " + describe(h.sentTo(WEST))));
        }

        @Test
        @Tag("fmuc-R55")
        @Tag("fmuc-R66")
        public void testProbeReturnedByThisServerIsAFailure() {
            // Arrange: a presence is sent, and the probe that covers it follows.
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            settle(NORTH);
            h.clock.advance(Duration.ofSeconds(10));
            h.localUpdates(ada, "<show>away</show>");
            assertFalse(h.presencesTo(NORTH).isEmpty(), "scenario: the presence is sent");
            final Instant before = h.handler.getOutboundFederation().getLastConfirmed();
            final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe follows the presence");

            // Act: Stream Management gives up on the probe, and returns it as 'service-unavailable' from the peer room's address.
            h.returnByThisServer(probe);

            // Assert
            final FMUCFederation federation = h.handler.getOutboundFederation();
            assertAll(
                () -> assertEquals(Phase.WAITING, federation.getPhase(), "an error that this server generated for a probe says nothing of the peer: the stanzas that the probe covers may be lost, which is a failure of the link"),
                () -> assertEquals(before, federation.getLastConfirmed(), "it must not move the time last confirmed past the presence that the probe covered"));
        }

        @Test
        @Tag("fmuc-R54")
        public void testProbeAnsweredWithAnErrorThatAnotherServerGeneratedConfirmsTheLink() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            settle(NORTH);
            final Instant confirmedBefore = h.handler.getOutboundFederation().getLastConfirmed();
            h.localSays(ada, "m1", "Hello");
            final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe must follow the message");
            final Instant probeSentAt = h.clock.instant();

            // Act: the peer's server answers with an error that names itself as the entity that generated it.
            h.handler.processProbeAnswer(iq("<iq type='error' from='" + probe.getTo() + "' to='" + probe.getFrom() + "' id='" + probe.getID() + "'>"
                + "<error type='cancel' by='" + NORTH.getDomain() + "'><service-unavailable xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></iq>"));

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "an error that the peer's server generated shows that it received the probe: the federation stays Federated"),
                () -> assertNull(confirmedBefore, "scenario: the join itself confirms nothing of what the room sends after it"),
                () -> assertEquals(probeSentAt, h.handler.getOutboundFederation().getLastConfirmed(), "it confirms the link as of the time at which the probe was sent"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"message", "presence"})
        @Tag("fmuc-R55")
        @Tag("fmuc-R66")
        public void testStanzaReturnedByThisServerIsAFailureWhateverItsCondition(String kind) {
            // Arrange
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            settle(NORTH);

            // Act: an error that changes nothing when the peer returns it, generated by this server.
            h.handler.processPeerError(parse("<" + kind + " type='error' from='" + NORTH + "/Ada' to='" + ROOM + "/Ada' id='x1'>"
                + "<error type='cancel' by='" + Fixtures.XMPP_DOMAIN + "'><not-acceptable xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></" + kind + ">"));

            // Assert
            assertEquals(Phase.WAITING, outboundPhase(), "an error that this server generated for a " + kind + " that it gave up on is a failure of the link, whatever its condition");
        }

        @Test
        @Tag("fmuc-R55")
        @Tag("fmuc-R66")
        public void testPresenceDroppedUnacknowledgedIsAFailure() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            settle(NORTH);
            h.localUpdates(ada, "<show>away</show>");
            final List<Presence> sent = h.presencesTo(NORTH);
            assertEquals(1, sent.size(), "scenario: the presence is sent");

            // Act: Stream Management gives up on the presence, for which it returns no error.
            final boolean claimed = h.handler.stanzaDropped(sent.get(0));

            // Assert
            assertAll(
                () -> assertTrue(claimed, "a dropped stanza that the room sent to a peer is taken by its handler"),
                () -> assertEquals(Phase.WAITING, outboundPhase(), "a presence that was dropped without reaching the peer is a failure of the link, which the next join repairs"));
        }

        @Test
        @Tag("fmuc-R55")
        public void testJoinRequestDroppedUnacknowledgedFailsTheJoin() {
            // Arrange
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: a join request must be sent");
            assertEquals(Phase.JOINING, outboundPhase(), "scenario: the room is joining");

            // Act
            h.handler.stanzaDropped(h.joinRequestsTo(NORTH).get(0));

            // Assert
            assertEquals(Phase.WAITING, outboundPhase(), "a join request that was dropped without reaching the peer has failed: the room tries again later rather than waiting out the join timeout");
        }

        @Test
        @Tag("fmuc-R55")
        public void testDroppedStanzaToARoomWithoutAFederationIsNotClaimed() {
            // Arrange
            h.federateWithNorth();
            final Presence stray = presence("<presence from='" + ROOM + "/Ada' to='" + STRANGER + "/Ada'/>");

            // Act
            final boolean claimed = h.handler.stanzaDropped(stray);

            // Assert
            assertAll(
                () -> assertFalse(claimed, "a dropped stanza to a room with which the room has no federation is not for FMUC"),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "and changes nothing"));
        }

        @Test
        @Tag("fmuc-R55")
        @Tag("fmuc-R63")
        public void testOutgoingSessionThatEndsWithStanzasUnconfirmedInterruptsTheFederation() {
            // Arrange: a message goes over the outgoing session, and nothing has confirmed it yet.
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            settle(NORTH);
            h.clock.advance(Duration.ofSeconds(10));
            h.localSays(ada, "m", "written to the connection that then closed");
            h.forget();

            // Act: the session ends, without Stream Management to say what became of the message.
            h.clock.advance(Duration.ofSeconds(1));
            h.handler.serverSessionClosed(NORTH.getDomain(), true, null, true);

            // Assert
            assertAll(
                () -> assertEquals(Phase.WAITING, outboundPhase(), "what went over a session that ended and was not confirmed may be lost: the federation is interrupted, so that a join repairs it"),
                () -> assertEquals(List.of(), h.probesTo(NORTH), "no probe is sent in place of the interruption: its answer would come over a new connection and confirm what went over the old one"));

            // The join that follows sends the message back.
            h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(2));
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: the joining node must join again: " + describe(h.sent()));
            h.forget();
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));
            assertEquals(List.of("written to the connection that then closed"), bodies(chatTo(NORTH)), "the message that went over the session that ended is sent back by the next join");
        }

        @Test
        @Tag("fmuc-R55")
        public void testOutgoingSessionThatEndsWhileAProbeForUnconfirmedStanzasIsPendingInterruptsTheFederation() {
            // Arrange: the probe that covers a message was sent over the same session, and is not answered.
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            settle(NORTH);
            h.localSays(ada, "m", "written to the connection that then closed");
            assertNotNull(h.elapseUntilProbe(NORTH, Duration.ofSeconds(30)), "scenario: a probe follows the message");
            h.forget();

            // Act
            h.handler.serverSessionClosed(NORTH.getDomain(), true, null, true);

            // Assert
            assertAll(
                () -> assertEquals(Phase.WAITING, outboundPhase(), "the probe and the message it covers went over the session that ended: the federation is interrupted"),
                () -> assertEquals(List.of(), h.probesTo(NORTH), "the probe is not sent again in its place"));
        }

        @Test
        @Tag("fmuc-R58")
        public void testOutgoingSessionThatEndsWithNothingUnconfirmedProbesAtOnce() {
            // Arrange
            h.federateWithNorth();
            settle(NORTH);

            // Act
            h.handler.serverSessionClosed(NORTH.getDomain(), true, null, true);

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "nothing that the room sent is unconfirmed, so nothing can be lost with the session: the federation stands"),
                () -> assertEquals(1, h.probesTo(NORTH).size(), "the room probes at once, to find out whether the peer's server is still there: " + describe(h.sent())));
        }

        @Test
        @Tag("fmuc-R58")
        public void testOutgoingSessionThatEndsReplacesAPendingProbeThatCoversNothing() {
            // Arrange: an idle link is probed, and the probe is not answered.
            h.federateWithNorth();
            settle(NORTH);
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
            final IQ idleProbe = h.elapseUntilProbe(NORTH, h.settings.get().probeInterval().plusSeconds(5));
            assertNotNull(idleProbe, "scenario: an idle link is probed");
            h.forget();

            // Act: the session that carried the probe ends.
            h.clock.advance(Duration.ofSeconds(2));
            h.handler.serverSessionClosed(NORTH.getDomain(), true, null, true);

            // Assert
            final List<IQ> probes = h.probesTo(NORTH);
            assertEquals(1, probes.size(), "the probe went over the session that ended, so a new one is sent at once in its place: " + describe(h.sent()));
            assertNotEquals(idleProbe.getID(), probes.get(0).getID(), "the new probe has an id of its own");
            h.answerProbe(probes.get(0));
            h.elapse(h.settings.get().probeTimeout().plusSeconds(5));
            assertEquals(Phase.FEDERATED, outboundPhase(), "the federation stands once the new probe is answered: the timeout of the lost probe no longer counts");
        }

        @Test
        @Tag("fmuc-R55")
        public void testJoinedSideIsInterruptedWhenItsOutgoingSessionEndsWithStanzasUnconfirmed() {
            // Arrange: the answer to the join request is not confirmed yet.
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");
            settle(WEST);
            h.localSays(ada, "m", "written to the connection that then closed");
            h.forget();

            // Act
            h.handler.serverSessionClosed(WEST.getDomain(), true, null, true);

            // Assert
            assertAll(
                () -> assertEquals(Phase.INTERRUPTED, h.inbound(WEST).getPhase(), "a joined room whose unconfirmed stanzas went over a session that ended is interrupted, and waits to be joined again"),
                () -> assertEquals(List.of(), h.probesTo(WEST), "no probe is sent in place of the interruption"));
        }

        @Test
        @Tag("fmuc-R58")
        public void testIncomingSessionThatClosesWithStanzasUnconfirmedDoesNotInterrupt() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth();
            settle(NORTH);
            h.localSays(ada, "m", "sent over the outgoing session, which stays");
            h.forget();

            // Act: the session that the peer's server opened ends.
            h.handler.serverSessionClosed(NORTH.getDomain(), false, null, true);

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "what the room sent went over its own outgoing session: the end of the peer's session loses none of it"),
                () -> assertEquals(1, h.probesTo(NORTH).size(), "the room probes at once (R58): " + describe(h.sent())));
        }
    }

    // ================================================================================================================
    // Resynchronisation (R62 to R65)
    // ================================================================================================================

    @Nested
    public class Resynchronisation
    {
        private Element historyOf(Presence joinRequest) {
            return joinRequest.getChildElement("x", MUC_NS).element("history");
        }

        /**
         * Lets the room under test, which is Waiting after its link went silent, join North again: the probe that
         * precedes the join request is answered, and North answers the request with one occupant and its subject.
         * What was sent before the answer is forgotten, so that what is left is the catch-up.
         */
        private void rejoinNorth() {
            h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(2));
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: the joining node must join again: " + describe(h.sent()));
            h.forget();
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));
        }

        private String sinceOf(Presence joinRequest) {
            final Element history = historyOf(joinRequest);
            return history == null ? null : history.attributeValue("since");
        }

        @Test
        @Tag("fmuc-R62")
        @Tag("fmuc-R7")
        public void testFirstJoinAsksForAsMuchHistoryAsTheRoomKeepsWithoutSince() {
            h.room.outboundPeer = NORTH;

            h.localJoins("Ada");

            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: a join request must be sent");
            final Element history = historyOf(h.joinRequestsTo(NORTH).get(0));
            assertNotNull(history, "every join request carries a 'history' element");
            assertAll(
                () -> assertEquals("25", history.attributeValue("maxstanzas"), "'maxstanzas' is the number of messages the room's history keeps"),
                () -> assertNull(history.attributeValue("since"), "a room that has not joined that node before sends no 'since'"));
        }

        @Test
        @Tag("fmuc-R7")
        public void testJoinRequestOfARoomThatKeepsAllHistoryAsksForAThousandMessages() {
            h.room.historyLimit = Integer.MAX_VALUE;
            h.room.outboundPeer = NORTH;

            h.localJoins("Ada");

            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: a join request must be sent");
            final Element history = historyOf(h.joinRequestsTo(NORTH).get(0));
            assertNotNull(history, "every join request carries a 'history' element");
            assertEquals("1000", history.attributeValue("maxstanzas"), "a room whose history keeps all messages asks for 1000");
        }

        @Test
        @Tag("fmuc-R7")
        public void testJoinRequestOfARoomThatKeepsNoHistoryAsksForNone() {
            h.room.historyLimit = 0;
            h.room.outboundPeer = NORTH;

            h.localJoins("Ada");

            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: a join request must be sent");
            final Element history = historyOf(h.joinRequestsTo(NORTH).get(0));
            assertNotNull(history, "every join request carries a 'history' element");
            assertEquals("0", history.attributeValue("maxstanzas"), "a room whose history keeps no messages asks for none");
        }

        @Test
        @Tag("fmuc-R62")
        public void testJoiningAgainAsksForHistorySinceTheLatestTimestampReceivedLessOneMinute() {
            // Arrange
            h.room.occupantsCanChangeSubject = true;
            h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.clock.advance(Duration.ofSeconds(100));
            h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-1", "one", UUID.randomUUID().toString()));
            h.clock.advance(Duration.ofSeconds(100));
            h.receive(h.peerPresence(NORTH, "Ben", BEN, "<show>away</show>"));
            final Instant latest = h.now();
            h.clock.advance(Duration.ofSeconds(100));
            h.receive(h.peerSubject(NORTH, "Ben", BEN, "A later subject", h.now()));
            h.clock.advance(Duration.ofSeconds(100));

            // Act
            h.receive(endNotice(NORTH, "<left/><stop/>"));
            h.forget();
            h.elapse(h.settings.get().retryInitial().plusSeconds(2));

            // Assert
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: the joining node must join again: " + describe(h.sentTo(NORTH)));
            final Element history = historyOf(h.joinRequestsTo(NORTH).get(0));
            assertNotNull(history, "a join after a federation ended carries a 'history' element with 'since'");
            assertEquals(latest.minusSeconds(60), Instant.parse(history.attributeValue("since")), "'since' is the latest 'sync_stamp' received from that node on a presence or on a message that is not a subject change, less one minute: a subject's time is left out");
        }

        @Test
        @Tag("fmuc-R62")
        public void testJoiningAgainOmitsSinceWhenThePeerSentNoTimestamps() {
            // Arrange
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            h.receive("<presence from='" + NORTH + "/Ben' to='" + ROOM + "'><fmuc xmlns='" + FMUC_NS + "' from='" + BEN + "'/>" + FMUCTestHarness.item("participant", "none", BEN) + "</presence>");
            h.receive(h.peerSubject(NORTH, "Ben", BEN, "", null));
            assertEquals(Phase.FEDERATED, outboundPhase(), "scenario: the join with a peer that sends no timestamps must complete");
            h.receive("<message type='groupchat' from='" + NORTH + "/Ben' to='" + ROOM + "' id='m-1'><body>one</body><fmuc xmlns='" + FMUC_NS + "' from='" + BEN + "'/></message>");

            // Act
            h.receive(endNotice(NORTH, "<left/>"));
            h.forget();
            h.elapse(h.settings.get().retryInitial().plusSeconds(2));

            // Assert
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: the joining node must join again: " + describe(h.sentTo(NORTH)));
            final Element history = historyOf(h.joinRequestsTo(NORTH).get(0));
            assertNotNull(history, "every join request carries a 'history' element");
            assertAll(
                () -> assertNull(history.attributeValue("since"), "with no timestamp received from the peer 'since' is omitted"),
                () -> assertEquals("25", history.attributeValue("maxstanzas"), "'maxstanzas' is the number of messages the room's history keeps"));
        }

        @Test
        @Tag("fmuc-R63")
        public void testJoiningNodeSendsBackWhatThePeerMissed() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.clock.advance(Duration.ofSeconds(10));
            h.localSays(ada, "m1", "confirmed before the failure");
            final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe must follow the message");
            h.answerProbe(probe);
            h.receive(h.peerMessage(NORTH, "Ben", BEN, "b1", "said by the peer", UUID.randomUUID().toString()));
            h.clock.advance(Duration.ofSeconds(20));
            final Instant secondAcceptedAt = h.now();
            final String secondIdentity = UUID.randomUUID().toString();
            h.forget();
            h.localSays(ada, "m2", "sent but never confirmed", secondIdentity);
            assertEquals(1, chatTo(NORTH).size(), "scenario: the message must be sent");
            h.returnUndelivered(chatTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
            h.clock.advance(Duration.ofSeconds(1));
            final Instant thirdAcceptedAt = h.now();
            h.localSays(ada, "m3", "said while the link was down");
            h.forget();

            // Act
            h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(2));
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: the joining node must join again");
            h.forget();
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            final List<Message> sentBack = chatTo(NORTH);
            assertEquals(List.of("sent but never confirmed", "said while the link was down"), bodies(sentBack),
                "after a join completes, the joining node sends the peer each message in its history that did not come from the peer and that it accepted after the time it last had confirmation: " + describe(h.sentTo(NORTH)));
            assertAll(
                () -> assertTrue(sentBack.stream().allMatch(message -> message.getType() == Message.Type.groupchat && NORTH.equals(message.getTo())), "they are sent as groupchat messages to the peer room's bare address"),
                () -> assertTrue(sentBack.stream().allMatch(message -> new JID(ROOM + "/Ada").equals(message.getFrom())), "they are sent from their author's occupant address"),
                () -> assertEquals(secondAcceptedAt, Instant.parse(sentBack.get(0).getChildElement("delay", DELAY_NS).attributeValue("stamp")), "each carries its original time as a delayed-delivery element"),
                () -> assertEquals(thirdAcceptedAt, Instant.parse(sentBack.get(1).getChildElement("delay", DELAY_NS).attributeValue("stamp")), "each carries its original time as a delayed-delivery element"),
                () -> assertEquals(secondIdentity, fmucAttribute(sentBack.get(0), "origin_id"), "each carries its identity, so that the peer does not show twice what it had received"),
                () -> assertEquals("m2", sentBack.get(0).getID(), "each keeps its 'id' attribute"));
        }

        @Test
        @Tag("fmuc-R63")
        public void testMessageSentBackThatFailsAgainIsSentBackByTheNextJoin() {
            // Arrange: a message is said into an outage, and sent back by the join that follows.
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.clock.advance(Duration.ofSeconds(10));
            h.localSays(ada, "m1", "said into the first outage");
            assertEquals(1, chatTo(NORTH).size(), "scenario: the message must be sent");
            h.returnUndelivered(chatTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
            h.forget();
            rejoinNorth();
            final List<Message> firstSendBack = chatTo(NORTH);
            assertEquals(List.of("said into the first outage"), bodies(firstSendBack), "scenario: the message is sent back after the first join");
            h.forget();

            // Act: the link fails again before anything confirmed what was sent back, and the room joins once more.
            h.clock.advance(Duration.ofSeconds(1));
            h.returnUndelivered(firstSendBack.get(0), PacketError.Condition.remote_server_timeout);
            assertEquals(Phase.WAITING, outboundPhase(), "scenario: the failure interrupts the federation");
            h.forget();
            rejoinNorth();

            // Assert
            assertEquals(List.of("said into the first outage"), bodies(chatTo(NORTH)),
                "the message never reached the peer, so the next join must send it back again: a join that completes confirms nothing of what is sent after it: " + describe(h.sentTo(NORTH)));
        }

        @Test
        @Tag("fmuc-R63")
        public void testTimeLastConfirmedMovesOnlyWhenAProbeSentAfterTheCatchUpIsAnswered() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            final IQ first = h.elapseUntilProbe(NORTH, h.settings.get().probeInterval().plusSeconds(5));
            assertNotNull(first, "scenario: the link is probed");
            h.answerProbe(first);
            final Instant confirmedBeforeTheOutage = h.handler.getOutboundFederation().getLastConfirmed();
            h.clock.advance(Duration.ofSeconds(10));
            h.localSays(ada, "m1", "said into the outage");
            h.returnUndelivered(chatTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
            h.forget();

            // Act
            rejoinNorth();
            final Instant afterTheJoin = h.handler.getOutboundFederation().getLastConfirmed();
            final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe follows the catch-up");
            final Instant probeSentAt = h.now();
            h.clock.advance(Duration.ofSeconds(1));
            h.answerProbe(probe);

            // Assert
            assertAll(
                () -> assertNotNull(confirmedBeforeTheOutage, "scenario: the first probe was answered"),
                () -> assertEquals(confirmedBeforeTheOutage, afterTheJoin, "the join completing does not move the time last confirmed: the catch-up is sent after it"),
                () -> assertTrue(Duration.between(h.handler.getOutboundFederation().getLastConfirmed(), probeSentAt).abs().compareTo(Duration.ofSeconds(1)) <= 0,
                    "the answer to the probe that followed the catch-up moves it to the time that probe was sent (" + probeSentAt + "), but it was " + h.handler.getOutboundFederation().getLastConfirmed()));
        }

        @Test
        @Tag("fmuc-R63")
        @Tag("fmuc-R82")
        public void testCatchUpThatTheQueueBoundRefusesIsSentBackByTheNextJoin() {
            // Arrange: a sender that holds five stanzas for a peer server, two of which are taken by the repair of another room.
            final FMUCTestHarness paced = new FMUCTestHarness(2, 5);
            final JID otherRoom = new JID("anchor@" + ROOM.getDomain());
            final JID otherPeer = new JID("anchor@" + NORTH.getDomain());
            final MUCOccupant ada = paced.federateWithNorth(paced.peerPresence(NORTH, "Ben", BEN, ""));
            paced.clock.advance(Duration.ofSeconds(10));
            paced.localSays(ada, "m1", "while down 1");
            paced.returnUndelivered(paced.messagesTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
            for (int i = 2; i <= 5; i++) {
                paced.localSays(ada, "m" + i, "while down " + i);
            }
            for (int i = 1; i <= 4; i++) {
                paced.transmitter.submit(message("<message type='groupchat' from='" + otherRoom + "/Zoe' to='" + otherPeer + "' id='other-" + i + "'><body>other " + i + "</body></message>"), FMUCPeerTransmit.Traffic.CATCH_UP);
            }
            assertEquals(2, paced.transmitter.backlog(NORTH.getDomain()).queued(), "scenario: two stanzas of the other room wait for their window to be confirmed");
            final List<IQ> windowOfTheOtherRoom = windowProbesTo(paced, NORTH.getDomain());
            paced.forget();

            // Act: the join completes, and the fourth message of the catch-up finds the queue full.
            paced.elapseUntilProbeIsAnswered(NORTH, paced.settings.get().retryInitial().plusSeconds(2));
            paced.receive(paced.peerPresence(NORTH, "Ben", BEN, ""));
            paced.receive(paced.joinSubject(NORTH, "", START.minusSeconds(3600)));
            final FMUCFederation.Phase afterTheRefusal = paced.handler.getOutboundFederation().getPhase();
            final long refused = paced.transmitter.backlog(NORTH.getDomain()).refused();
            windowOfTheOtherRoom.forEach(probe -> paced.transmitter.confirm(IQ.createResultIQ(probe)));
            releaseWindows(paced, NORTH.getDomain());
            paced.forget();
            paced.elapseUntilProbeIsAnswered(NORTH, paced.settings.get().retryMax().plusSeconds(2));
            paced.receive(paced.peerPresence(NORTH, "Ben", BEN, ""));
            paced.receive(paced.joinSubject(NORTH, "", START.minusSeconds(3600)));
            releaseWindows(paced, NORTH.getDomain());

            // Assert
            final List<String> sentBack = paced.messagesTo(NORTH).stream().map(Message::getBody).filter(java.util.Objects::nonNull).collect(Collectors.toList());
            assertAll(
                () -> assertTrue(refused > 0, "scenario: a stanza of the catch-up must be refused"),
                () -> assertEquals(Phase.WAITING, afterTheRefusal, "a catch-up stanza that is refused is a failure of the link (R55)"),
                () -> assertEquals(List.of("while down 1", "while down 2", "while down 3", "while down 4", "while down 5"), sentBack,
                    "the next join sends back every message that the peer missed, in order, also those that the first catch-up had queued or been refused"));
        }

        @Test
        @Tag("fmuc-R63")
        public void testAfterItsFirstJoinTheJoiningNodeSendsWhatWasSaidSinceItsFirstAttempt() {
            // Arrange
            h.room.outboundPeer = NORTH;
            h.room.store(FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Zoe' id='old-1'><body>said yesterday</body></message>"));
            h.clock.advance(Duration.ofSeconds(60));
            final MUCOccupant ada = h.localJoins("Ada");
            h.clock.advance(Duration.ofSeconds(2));
            h.localSays(ada, "m0", "said while the join was in progress");
            h.forget();

            // Act
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertEquals(List.of("said while the join was in progress"), bodies(chatTo(NORTH)), "a node that never had confirmation from the peer sends what its room accepted after its first attempt to join, and nothing older: " + describe(h.sentTo(NORTH)));
            assertNotNull(chatTo(NORTH).get(0).getChildElement("delay", DELAY_NS), "it is sent with its original time as a delayed-delivery element");
        }

        @Test
        @Tag("fmuc-R12")
        @Tag("fmuc-needs-R63")
        public void testMessagesThePeerMissedFollowThePresencesOfTheCatchUp() {
            // Arrange
            h.room.outboundPeer = NORTH;
            final MUCOccupant ada = h.localJoins("Ada");
            h.localJoins("Bea");
            h.localSays(ada, "m0", "said while the join was in progress");
            h.forget();

            // Act
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            final List<Packet> sent = h.stanzasTo(NORTH);
            assertEquals(2, sent.size(), "straight after the join: the presence of the other contributed occupant, then the message the peer missed: " + describe(sent));
            assertAll(
                () -> assertTrue(sent.get(0) instanceof Presence && "Bea".equals(nicknameOf(sent.get(0))), "the presences come first: " + describe(sent)),
                () -> assertTrue(sent.get(1) instanceof Message && "said while the join was in progress".equals(((Message) sent.get(1)).getBody()), "the messages the peer missed follow: " + describe(sent)));
        }

        @Test
        @Tag("fmuc-R64")
        public void testAfterARestartARoomJoinsWithTheMarkerAndWithoutSince() {
            // Arrange
            h.room.outboundPeer = NORTH;
            h.room.store(FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ben' id='m-71'><body>stored before the restart</body></message>"));
            h.room.subject = FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Ben'><subject>Stored before the restart</subject></message>");
            h.room.subjectTime = START.minusSeconds(86400);

            // Act
            h.elapse(Duration.ofMinutes(2));
            final int sentWhileEmpty = h.sent().size();
            h.localJoins("Ada");

            // Assert
            assertEquals(0, sentWhileEmpty, "after a restart a room with an outbound peer sends nothing until its first user returns");
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "it joins when its first user returns: " + describe(h.sent()));
            assertAll(
                () -> assertEquals("true", fmucAttribute(h.joinRequestsTo(NORTH).get(0), "initial"), "the request carries the first-join marker"),
                () -> assertNotNull(historyOf(h.joinRequestsTo(NORTH).get(0)), "every join request carries a 'history' element"),
                () -> assertNull(sinceOf(h.joinRequestsTo(NORTH).get(0)), "federation state is not kept across a restart, so the request carries no 'since'"));
        }

        @Test
        @Tag("fmuc-R64")
        public void testAfterARestartAJoinedRoomWaitsToBeJoinedAndTellsANodeThatStillSendsToIt() {
            // Arrange
            h.room.permittedNodes.add(WEST);
            h.addLocalOccupant("Ada", "");

            // Act
            h.elapse(Duration.ofMinutes(10));
            final int sentWhileWaiting = h.sent().size();
            h.receive(h.peerMessage(WEST, "Cy", "cy@west.example/phone", "m-1", "Are you still there?", UUID.randomUUID().toString()));

            // Assert
            assertAll(
                () -> assertEquals(0, sentWhileWaiting, "after a restart a room that is joined waits to be joined: it sends nothing"),
                () -> assertEquals(1, h.endNoticesTo(WEST).size(), "the server that stayed up finds out through an end notice sent in answer to what it sends: " + describe(h.sent())),
                () -> assertTrue(h.room.given.isEmpty(), "the message of a node that is not federated is not delivered"));
        }

        @Test
        @Tag("fmuc-R65")
        public void testFailureAndAJoinWithinTheLinkTimeoutRecoverBothDirectionsWithoutVisibleChange() {
            // Arrange
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, "<status>Here</status>"));
            h.clock.advance(Duration.ofSeconds(30));
            h.localSays(ada, "m1", "lost on the way");
            h.returnUndelivered(chatTo(NORTH).get(0), PacketError.Condition.remote_server_timeout);
            h.localSays(ada, "m2", "said during the outage");
            h.forget();
            final Instant saidInTheNorth = h.now().plusSeconds(2);

            // Act
            h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(2));
            h.forget();
            h.receive(h.peerPresence(NORTH, "Ben", BEN, "<status>Here</status>"));
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "b1", "said in the north during the outage", UUID.randomUUID().toString(), saidInTheNorth));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "the federation is re-established by the join"),
                () -> assertTrue(h.room.admitted.isEmpty() && h.room.removed.isEmpty() && h.room.updated.isEmpty(), "presence is brought up to date by difference: occupants see no change: " + h.room.events),
                () -> assertEquals(List.of("said in the north during the outage"), bodiesGivenToRoom(), "messages from the joined side arrive from its history"),
                () -> assertNotNull(h.room.given.get(0).message().getChildElement("delay", DELAY_NS), "they arrive as delayed messages"),
                () -> assertEquals(List.of("lost on the way", "said during the outage"), bodies(chatTo(NORTH)), "messages from the joining side are sent from its history"),
                () -> assertTrue(chatTo(NORTH).stream().allMatch(message -> message.getChildElement("delay", DELAY_NS) != null), "they are sent as delayed messages"));
        }

        /**
         * One sender of the joined side, across a failure and the join that repairs it: a live message before the
         * failure, two said while the joining side was not federated (during the outage, and after the link returned but
         * before the join completed), which arrive as history in the answer, one said live while the answer is arriving,
         * and one said after the join. The room is given them in the order in which they were said.
         */
        @Test
        @Tag("fmuc-R36")
        @Tag("fmuc-R76")
        public void testOneSenderOfTheJoinedSideIsGivenToTheRoomInTheOrderSaidAcrossAFailureAndAJoin() {
            // Arrange: Ben speaks live, then the link fails.
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.clock.advance(Duration.ofSeconds(10));
            final Instant saidBefore = h.now();
            final String beforeIdentity = UUID.randomUUID().toString();
            h.receive(h.peerMessage(NORTH, "Ben", BEN, "b0", "before the outage", beforeIdentity));
            h.clock.advance(Duration.ofSeconds(10));
            h.localSays(ada, "m1", "lost on the way");
            h.returnUndelivered(chatTo(NORTH).get(0), PacketError.Condition.remote_server_timeout);
            assertEquals(Phase.WAITING, outboundPhase(), "scenario: the failure interrupts the federation");
            final Instant saidDuringTheOutage = h.now().plusSeconds(1);
            final Instant saidBeforeTheJoinCompleted = h.now().plusSeconds(3);

            // Act: the room joins again; the answer carries Ben's history, and Ben speaks live during it and after it.
            h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(2));
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: the joining node must join again: " + describe(h.sent()));
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "b0", "before the outage", beforeIdentity, saidBefore));
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "b1", "during the outage", UUID.randomUUID().toString(), saidDuringTheOutage));
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "b2", "after the link returned", UUID.randomUUID().toString(), saidBeforeTheJoinCompleted));
            h.receive(h.peerMessage(NORTH, "Ben", BEN, "b3", "while the answer arrived", UUID.randomUUID().toString()));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));
            h.clock.advance(Duration.ofSeconds(1));
            h.receive(h.peerMessage(NORTH, "Ben", BEN, "b4", "after the join", UUID.randomUUID().toString()));

            // Assert
            assertAll(
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "scenario: the join must complete"),
                () -> assertEquals(List.of("before the outage", "during the outage", "after the link returned", "while the answer arrived", "after the join"), bodiesGivenToRoom(),
                    "one sender's messages are given to the room once each, in the order in which they were said: live, then the answer's history, then what was held during the answer, then live: " + h.room.events));
        }

        /**
         * One sender of the joining side, as the joined room receives it across a failure: a live message, then the join
         * request of the joining room, the answer, and what it sends back (said during the outage and after the link
         * returned), then a live message. The room is given them in the order in which they were said.
         */
        @Test
        @Tag("fmuc-R36")
        @Tag("fmuc-R63")
        public void testOneSenderOfTheJoiningSideIsGivenToTheRoomInTheOrderSaidAcrossAJoinAndWhatItSendsBack() {
            // Arrange: Cy, through WEST, speaks live.
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            h.clock.advance(Duration.ofSeconds(10));
            h.receive(h.peerMessage(WEST, "Cy", cy, "c0", "before the outage", UUID.randomUUID().toString()));
            final Instant saidDuringTheOutage = h.now().plusSeconds(5);
            final Instant saidBeforeTheJoinCompleted = h.now().plusSeconds(20);
            h.clock.advance(Duration.ofSeconds(30));

            // Act: WEST joins again, is answered, sends back what Cy said meanwhile, and Cy speaks live.
            h.receive(h.joinRequest(WEST, "Cy", cy));
            assertEquals(1, subjectsTo(WEST).size(), "scenario: the joining room must be answered: " + describe(h.sentTo(WEST)));
            h.receive(h.peerHistory(WEST, "Cy", cy, "c1", "during the outage", UUID.randomUUID().toString(), saidDuringTheOutage));
            h.receive(h.peerHistory(WEST, "Cy", cy, "c2", "after the link returned", UUID.randomUUID().toString(), saidBeforeTheJoinCompleted));
            h.clock.advance(Duration.ofSeconds(1));
            h.receive(h.peerMessage(WEST, "Cy", cy, "c3", "after the join", UUID.randomUUID().toString()));

            // Assert
            assertEquals(List.of("before the outage", "during the outage", "after the link returned", "after the join"), bodiesGivenToRoom(),
                "one sender's messages are given to the room once each, in the order in which they were said: live, then what was sent back after the join, then live: " + h.room.events);
        }

        /**
         * One local sender of the joining side, as the room sends to the peer across a failure: a live message, one said
         * during the outage, one said after the link returned but before the join completed, and one said after the join.
         * The two of the middle are sent back after the join, before the last, so the peer receives all four in the order
         * in which they were said.
         */
        @Test
        @Tag("fmuc-R63")
        @Tag("fmuc-R82")
        public void testOneLocalSenderIsSentToThePeerInTheOrderSaidAcrossAFailureAndAJoin() {
            // Arrange: Ada speaks live, then the link fails on what she says next.
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.clock.advance(Duration.ofSeconds(10));
            h.localSays(ada, "m0", "before the outage");
            final IQ probe = h.elapseUntilProbe(NORTH, Duration.ofSeconds(30));
            assertNotNull(probe, "scenario: a probe must follow the message");
            h.answerProbe(probe);
            final List<String> sentBeforeTheOutage = bodies(chatTo(NORTH));
            h.forget();
            h.clock.advance(Duration.ofSeconds(10));
            h.localSays(ada, "m1", "during the outage");
            assertEquals(1, chatTo(NORTH).size(), "scenario: the message must be sent");
            h.returnUndelivered(chatTo(NORTH).get(0), PacketError.Condition.remote_server_timeout);
            assertEquals(Phase.WAITING, outboundPhase(), "scenario: the failure interrupts the federation");
            h.forget();

            // Act: the link returns and the room asks to join again; Ada speaks before the answer completes, and after.
            h.elapseUntilProbeIsAnswered(NORTH, h.settings.get().retryInitial().plusSeconds(2));
            assertEquals(1, h.joinRequestsTo(NORTH).size(), "scenario: the joining node must join again: " + describe(h.sent()));
            h.clock.advance(Duration.ofSeconds(1));
            h.localSays(ada, "m2", "after the link returned");
            h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));
            h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));
            h.clock.advance(Duration.ofSeconds(1));
            h.localSays(ada, "m3", "after the join");

            // Assert: the message that came back undelivered never reached the peer, so it is left out of what was sent.
            final List<String> received = new ArrayList<>(sentBeforeTheOutage);
            received.addAll(bodies(chatTo(NORTH)));
            assertEquals(List.of("before the outage", "during the outage", "after the link returned", "after the join"), received,
                "the peer is sent one sender's messages once each, in the order in which they were said: live, then what is sent back after the join, then live: " + describe(h.sentTo(NORTH)));
        }
    }

    // ================================================================================================================
    // Nickname collisions (R24, R25, R80)
    // ================================================================================================================

    @Nested
    public class Collisions
    {
        private static final String OTHER_ADA = "ada@west.example/phone";

        private String collisionFor(JID node, String nickname, String user) {
            return "<presence type='error' from='" + node + "/" + nickname + "' to='" + ROOM + "'><fmuc xmlns='" + FMUC_NS + "' from='" + user + "'/>"
                + "<error type='cancel'><conflict xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></presence>";
        }

        @Test
        @Tag("fmuc-R24")
        public void testOccupantWhoseNicknameIsHeldByADifferentUserIsRefusedWithAConflict() {
            // Arrange
            final MUCOccupant ada = h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");

            // Act
            h.receive(h.peerPresence(WEST, "Ada", OTHER_ADA, "<status>Also Ada</status>"));

            // Assert
            assertEquals(1, h.sentTo(WEST).size(), "the presence of an occupant whose nickname is held in the room by a different user is returned to the announcing node: " + describe(h.sentTo(WEST)));
            final Packet returned = h.sentTo(WEST).get(0);
            assertAll(
                () -> assertTrue(returned instanceof Presence && ((Presence) returned).getType() == Presence.Type.error, "it is returned as a presence error: " + describe(h.sentTo(WEST))),
                () -> assertEquals(PacketError.Condition.conflict, returned.getError().getCondition(), "the condition is 'conflict'"),
                () -> assertEquals(WEST, returned.getTo(), "it goes to the announcing room's bare address"),
                () -> assertEquals(new JID(ROOM + "/Ada"), returned.getFrom(), "it comes from the refused nickname in the local room"),
                () -> assertEquals(OTHER_ADA, fmucAttribute(returned, "from"), "it keeps its 'fmuc' element, which names the refused user"),
                () -> assertTrue(h.room.admitted.isEmpty(), "the occupant is not admitted: two users are not merged into one occupant"),
                () -> assertSame(ada, h.room.occupant("Ada"), "the user who holds the nickname keeps it"),
                () -> assertTrue(h.room.removedForConflict.isEmpty(), "the user who holds the nickname is not removed"));
        }

        @Test
        @Tag("fmuc-R24")
        public void testNicknameHeldThroughAnotherNodeAlsoCollides() {
            h.acceptJoinFrom(EAST, "Eve");
            h.acceptJoinFrom(WEST, "Cy");

            h.receive(h.peerPresence(WEST, "Eve", "eve@west.example/x", ""));

            assertAll(
                () -> assertEquals(1, h.sentTo(WEST).stream().filter(stanza -> stanza instanceof Presence && ((Presence) stanza).getType() == Presence.Type.error).count(), "a nickname that the room holds for an occupant of another node collides too: " + describe(h.sentTo(WEST))),
                () -> assertTrue(h.room.admitted.isEmpty(), "the occupant is not admitted"),
                () -> assertTrue(h.sentTo(EAST).isEmpty(), "a refused occupant is not passed on: " + describe(h.sentTo(EAST))));
        }

        @Test
        @Tag("fmuc-R24")
        public void testNodeCannotShareTheNicknameOfAUserOfAnotherServerWhoJoinedDirectly() {
            // Arrange
            final MUCOccupant bob = h.localJoinsFromAnotherServer("bob", new JID("bob@third.example/laptop"));
            h.acceptJoinFrom(WEST, "Cy");
            h.forget();

            // Act: the node announces another session of the same bare address under the same nickname.
            h.receive(h.peerPresence(WEST, "bob", "bob@third.example/x", ""));

            // Assert
            assertAll(
                () -> assertTrue(h.room.admitted.stream().noneMatch(entry -> "bob".equals(entry.nickname)), "a node does not add an occupant under the nickname of a user who joined directly, whatever its bare address: " + h.room.events),
                () -> assertEquals(1, h.sentTo(WEST).stream().filter(stanza -> stanza instanceof Presence && ((Presence) stanza).getType() == Presence.Type.error).count(), "the announcement is returned as a collision: " + describe(h.sentTo(WEST))),
                () -> assertSame(bob, h.room.occupant("bob"), "the user who joined directly keeps the nickname"));
        }

        @Test
        @Tag("fmuc-R24")
        public void testNodeCannotShareANicknameHeldThroughAnotherNodeBySameBareAddress() {
            final String eve = h.acceptJoinFrom(EAST, "Eve");
            h.acceptJoinFrom(WEST, "Cy");

            h.receive(h.peerPresence(WEST, "Eve", new JID(eve).asBareJID() + "/other", ""));

            assertAll(
                () -> assertTrue(h.room.admitted.isEmpty(), "a node does not add an occupant under a nickname held through another node, even for the same bare address: " + h.room.events),
                () -> assertEquals(1, h.sentTo(WEST).stream().filter(stanza -> stanza instanceof Presence && ((Presence) stanza).getType() == Presence.Type.error).count(), "the announcement is returned as a collision: " + describe(h.sentTo(WEST))));
        }

        @Test
        @Tag("fmuc-R24")
        public void testNodeMayAnnounceASecondSessionOfItsOwnOccupant() {
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            final String otherSession = new JID(cy).asBareJID() + "/second";

            h.receive(h.peerPresence(WEST, "Cy", otherSession, ""));

            assertEquals(1, h.room.admitted.stream().filter(entry -> "Cy".equals(entry.nickname) && otherSession.equals(entry.user.toString())).count(), "a second session of an occupant known through the same node joins under its nickname: " + h.room.events);
        }

        @Test
        @Tag("fmuc-R24")
        public void testStanzasOfARefusedAuthorAreRefusedUntilItIsAnnouncedUnderAFreeNickname() {
            // Arrange
            h.localJoins("Ada");
            h.acceptJoinFrom(WEST, "Cy");
            h.receive(h.peerPresence(WEST, "Ada", OTHER_ADA, ""));
            h.forget();

            // Act
            h.receive(h.peerMessage(WEST, "Ada", OTHER_ADA, "m-1", "said while refused", UUID.randomUUID().toString()));
            final int givenWhileRefused = h.room.given.size();
            h.receive(h.peerPresence(WEST, "Ada2", OTHER_ADA, ""));
            h.receive(h.peerMessage(WEST, "Ada2", OTHER_ADA, "m-2", "said under a free nickname", UUID.randomUUID().toString()));

            // Assert
            assertAll(
                () -> assertEquals(0, givenWhileRefused, "stanzas from an author who was refused for its nickname are refused"),
                () -> assertEquals(List.of("Ada2"), nicknames(h.room.admitted), "the author is admitted once its node announces it under a nickname that is free"),
                () -> assertEquals(List.of("said under a free nickname"), bodiesGivenToRoom(), "its messages are then delivered"));
        }

        @Test
        @Tag("fmuc-R25")
        public void testNodeRemovesItsOwnOccupantWhoseNicknameAnotherNodeRefusedAndAnnouncesTheLeave() {
            // Arrange
            h.federateWithNorth();
            h.acceptJoinFrom(WEST, "Cy");
            final MUCOccupant bea = h.localJoins("Bea");
            h.forget();

            // Act
            h.receive(collisionFor(NORTH, "Bea", localUser("Bea").toString()));

            // Assert
            assertAll(
                () -> assertEquals(List.of(bea), h.room.removedForConflict, "a node that receives a collision for one of its own local occupants removes that occupant with the 'conflict' error that is used for a taken nickname"),
                () -> assertEquals(1, h.presencesTo(WEST).stream().filter(presence -> presence.getType() == Presence.Type.unavailable && "Bea".equals(nicknameOf(presence))).count(), "it announces the leave to the other federated nodes: " + describe(h.sentTo(WEST))),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "a collision is not a failure of the link: the federation stands"),
                () -> assertEquals(1, h.room.getOccupants().stream().filter(occupant -> occupant.getFmucNode() == null).count(), "the other local occupant stays"));
        }

        /**
         * Lets time pass with the links to the given nodes working: every probe is answered.
         */
        private void elapseWithLinksWorking(Duration duration, JID... nodes) {
            final Instant end = h.now().plus(duration);
            while (h.now().isBefore(end)) {
                h.elapse(Duration.ofSeconds(1));
                for (final JID node : nodes) {
                    h.probesTo(node).forEach(h::answerProbe);
                }
                h.forget();
            }
        }

        @Test
        @Tag("fmuc-R25")
        public void testCollisionLongAfterTheAnnouncementDoesNotRemoveTheLocalOccupant() {
            // Arrange: Ada was announced to NORTH in the join request ten minutes ago, and the link has worked since.
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
            elapseWithLinksWorking(Duration.ofMinutes(10), NORTH);
            assertEquals(Phase.FEDERATED, outboundPhase(), "scenario: the federation stands");

            // Act
            h.receive(collisionFor(NORTH, "Ada", localUser("Ada").toString()));

            // Assert
            assertAll(
                () -> assertTrue(h.room.removedForConflict.isEmpty(), "a collision for a local occupant whose announcement is no longer open removes nobody: " + h.room.events),
                () -> assertTrue(h.room.getOccupants().contains(ada), "the occupant stays"),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "the federation stands"));
        }

        @Test
        @Tag("fmuc-R25")
        public void testCollisionAfterTheJoinTimeoutOfALiveAnnouncementDoesNotRemoveTheLocalOccupant() {
            // Arrange
            h.federateWithNorth();
            final MUCOccupant bea = h.localJoins("Bea");
            elapseWithLinksWorking(h.settings.get().joinTimeout().plusSeconds(1), NORTH);

            // Act
            h.receive(collisionFor(NORTH, "Bea", localUser("Bea").toString()));

            // Assert
            assertAll(
                () -> assertTrue(h.room.removedForConflict.isEmpty(), "a collision that arrives after the join timeout since the occupant was announced removes nobody: " + h.room.events),
                () -> assertTrue(h.room.getOccupants().contains(bea), "the occupant stays"));
        }

        @Test
        @Tag("fmuc-R25")
        public void testPresenceUpdateDoesNotOpenTheAnnouncementAgain() {
            // Arrange
            h.federateWithNorth();
            final MUCOccupant bea = h.localJoins("Bea");
            elapseWithLinksWorking(h.settings.get().joinTimeout().plusSeconds(1), NORTH);
            h.localUpdates(bea, "<show>away</show>");

            // Act
            h.receive(collisionFor(NORTH, "Bea", localUser("Bea").toString()));

            // Assert
            assertAll(
                () -> assertTrue(h.room.removedForConflict.isEmpty(), "an update of an occupant that the node has had for longer than the join timeout is not an announcement that it can refuse: " + h.room.events),
                () -> assertTrue(h.room.getOccupants().contains(bea), "the occupant stays"));
        }

        @Test
        @Tag("fmuc-R25")
        public void testNewNicknameIsAnAnnouncementThatTheNodeCanRefuse() {
            // Arrange
            h.federateWithNorth();
            final MUCOccupant bea = h.localJoins("Bea");
            elapseWithLinksWorking(h.settings.get().joinTimeout().plusSeconds(1), NORTH);
            h.localRenames(bea, "Bee");
            h.forget();

            // Act
            h.receive(collisionFor(NORTH, "Bee", localUser("Bea").toString()));

            // Assert
            assertEquals(List.of(bea), h.room.removedForConflict, "a node can refuse the new nickname of a local occupant within the join timeout of the change");
        }

        @Test
        @Tag("fmuc-R25")
        public void testCollisionForTheOccupantsOldNicknameRemovesNobody() {
            // Arrange
            h.federateWithNorth();
            final MUCOccupant bea = h.localJoins("Bea");
            h.localRenames(bea, "Bee");
            h.forget();

            // Act
            h.receive(collisionFor(NORTH, "Bea", localUser("Bea").toString()));

            // Assert
            assertTrue(h.room.removedForConflict.isEmpty(), "a collision for a nickname that the occupant no longer has removes nobody: " + h.room.events);
        }

        @Test
        @Tag("fmuc-R25")
        public void testJoinAnswerAnnouncesTheLocalOccupantsAgainToANodeThatJoinsAgain() {
            // Arrange: WEST joined long ago and joins again; the answer announces Ada to it again.
            final MUCOccupant ada = h.localJoins("Ada");
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            elapseWithLinksWorking(Duration.ofMinutes(10), WEST);
            h.receive(h.joinRequest(WEST, "Cy", cy));
            h.forget();

            // Act
            h.receive(collisionFor(WEST, "Ada", localUser("Ada").toString()));

            // Assert
            assertEquals(List.of(ada), h.room.removedForConflict, "a node that joins again is sent the local occupants again, and can refuse them");
        }

        @Test
        @Tag("fmuc-R25")
        public void testCollisionFromANodeTheOccupantWasNotAnnouncedToRemovesNobody() {
            // Arrange: Bea was announced to NORTH only; WEST joins later, and is sent Bea in its join answer.
            h.federateWithNorth();
            final MUCOccupant bea = h.localJoins("Bea");
            elapseWithLinksWorking(h.settings.get().joinTimeout().plusSeconds(1), NORTH);
            h.acceptJoinFrom(WEST, "Cy");
            elapseWithLinksWorking(h.settings.get().linkTimeout().plusSeconds(1), NORTH, WEST);

            // Act
            h.receive(collisionFor(NORTH, "Bea", localUser("Bea").toString()));
            h.receive(collisionFor(WEST, "Bea", localUser("Bea").toString()));

            // Assert
            assertAll(
                () -> assertTrue(h.room.removedForConflict.isEmpty(), "neither node's announcement of the occupant is open: " + h.room.events),
                () -> assertTrue(h.room.getOccupants().contains(bea), "the occupant stays"));
        }

        @Test
        @Tag("fmuc-R25")
        public void testCollisionForAnOccupantOfAnotherNodeRemovesNobodyLocal() {
            h.federateWithNorth();
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            h.forget();

            h.receive(collisionFor(NORTH, "Cy", cy));

            assertTrue(h.room.removedForConflict.isEmpty(), "only a collision for one of the node's own local occupants removes a local occupant: " + h.room.events);
        }

        @Test
        @Tag("fmuc-R80")
        public void testJoinedNodeAnswersAJoinWhoseOccupantCollidesAndReturnsTheCollisionAfterTheSubject() {
            // Arrange
            h.localJoins("Ada", "<status>The first Ada</status>");
            h.room.permittedNodes.add(WEST);

            // Act
            h.receive(h.joinRequest(WEST, "Ada", OTHER_ADA));

            // Assert
            final List<Packet> sent = h.stanzasTo(WEST);
            assertEquals(3, sent.size(), "the joined node still answers the join (its occupant, the subject) and then returns the collision: " + describe(sent));
            assertAll(
                () -> assertTrue(sent.get(0) instanceof Presence && ((Presence) sent.get(0)).getType() == null && "The first Ada".equals(((Presence) sent.get(0)).getStatus()), "the answer lists the room's occupant: " + describe(sent)),
                () -> assertTrue(sent.get(1) instanceof Message && sent.get(1).getElement().element("subject") != null, "the subject follows: " + describe(sent)),
                () -> assertTrue(sent.get(2) instanceof Presence && ((Presence) sent.get(2)).getType() == Presence.Type.error, "the collision is returned after the answer's subject: " + describe(sent)),
                () -> assertEquals(PacketError.Condition.conflict, sent.get(2).getError().getCondition(), "the collision carries 'conflict'"),
                () -> assertEquals(OTHER_ADA, fmucAttribute(sent.get(2), "from"), "the collision names the refused user"),
                () -> assertTrue(h.room.admitted.isEmpty(), "the colliding occupant is not admitted"),
                () -> assertEquals(Phase.FEDERATED, inboundPhase(WEST), "the join is answered, so the node is federated"));
        }

        @Test
        @Tag("fmuc-R80")
        public void testJoiningNodeRemovesTheRequestsOccupantAndKeepsTheFederationWhenItHasAnother() {
            final MUCOccupant ada = h.federateWithNorth();
            h.localJoins("Bea");
            h.forget();

            h.receive(collisionFor(NORTH, "Ada", localUser("Ada").toString()));

            assertAll(
                () -> assertEquals(List.of(ada), h.room.removedForConflict, "the joining node removes the request's occupant when the collision for it arrives after the join completed"),
                () -> assertEquals(Phase.FEDERATED, outboundPhase(), "it has another contributed occupant, so the federation stands"),
                () -> assertTrue(h.endNoticesTo(NORTH).isEmpty(), "no end notice is sent: " + describe(h.sentTo(NORTH))));
        }

        @Test
        @Tag("fmuc-R80")
        public void testJoiningNodeEndsTheFederationWhenTheCollidingOccupantWasItsOnlyOne() {
            final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));

            h.receive(collisionFor(NORTH, "Ada", localUser("Ada").toString()));

            assertAll(
                () -> assertEquals(List.of(ada), h.room.removedForConflict, "the joining node removes the request's occupant"),
                () -> assertEquals(1, h.endNoticesTo(NORTH).size(), "with no contributed occupant left it ends the federation with an end notice: " + describe(h.sentTo(NORTH))),
                () -> assertEquals(Phase.NOT_FEDERATED, outboundPhase(), "the room is not federated"),
                () -> assertTrue(h.room.nicknamesThrough(NORTH).isEmpty(), "the peer's occupants are no longer listed"));
        }

        @Test
        @Tag("fmuc-R80")
        public void testCollisionDuringAJoinMakesTheJoiningNodeAskAgainForAnotherOccupantAtOnce() {
            // Arrange
            h.room.outboundPeer = NORTH;
            final MUCOccupant ada = h.localJoins("Ada");
            h.localJoins("Bea");
            h.forget();

            // Act
            h.receive(collisionFor(NORTH, "Ada", localUser("Ada").toString()));

            // Assert
            assertAll(
                () -> assertEquals(List.of(ada), h.room.removedForConflict, "a 'conflict' for the request's occupant that arrives while the join is in progress removes that occupant"),
                () -> assertEquals(1, h.joinRequestsTo(NORTH).size(), "a new request for another contributed occupant is sent at once: " + describe(h.sentTo(NORTH))),
                () -> assertEquals("Bea", nicknameOf(h.joinRequestsTo(NORTH).get(0)), "the new request is for the other occupant"),
                () -> assertEquals(Phase.JOINING, outboundPhase(), "the join is in progress again"));
        }

        @Test
        @Tag("fmuc-R80")
        public void testCollisionDuringAJoinLeavesTheRoomNotFederatedWhenItHasNoOtherOccupant() {
            // Arrange
            h.room.outboundPeer = NORTH;
            final MUCOccupant ada = h.localJoins("Ada");
            h.forget();

            // Act
            h.receive(collisionFor(NORTH, "Ada", localUser("Ada").toString()));
            h.elapse(Duration.ofMinutes(5));

            // Assert
            assertAll(
                () -> assertEquals(List.of(ada), h.room.removedForConflict, "the colliding occupant is removed"),
                () -> assertEquals(Phase.NOT_FEDERATED, outboundPhase(), "with no contributed occupant left the room is not federated"),
                () -> assertTrue(h.joinRequestsTo(NORTH).isEmpty(), "an empty room does not ask to join again: " + describe(h.sentTo(NORTH))));
        }
    }

    // ================================================================================================================
    // What the admin console is shown (R71)
    // ================================================================================================================

    @Nested
    public class Administration
    {
        @Test
        @Tag("fmuc-R71")
        public void testOutboundFederationShowsItsStateItsCauseAndItsNextAttempt() {
            // Arrange
            h.room.outboundPeer = NORTH;
            h.localJoins("Ada");
            final Phase whileJoining = outboundPhase();
            h.clock.advance(Duration.ofSeconds(3));

            // Act
            h.receive(refusal(NORTH, "This room does not permit harbour to join it."));

            // Assert
            final FMUCFederation federation = h.handler.getOutboundFederation();
            assertAll(
                () -> assertEquals(Phase.JOINING, whileJoining, "the state of the outbound federation is shown while a join is in progress"),
                () -> assertEquals(NORTH, federation.getPeer(), "the outbound federation names its peer"),
                () -> assertEquals(Phase.WAITING, federation.getPhase(), "the state after a refusal is Waiting"),
                () -> assertNotNull(federation.getLastCause(), "the reason for the last change of state is shown"),
                () -> assertTrue(federation.getLastCause().toString().contains("This room does not permit harbour to join it."), "after a refusal the reason names the text of the refusal: " + federation.getLastCause()),
                () -> assertEquals(h.now().plus(h.settings.get().retryInitial()), federation.getNextAttempt(), "the time of the next attempt is shown"),
                () -> assertEquals(h.now(), federation.getLastReceived(), "the time anything was last received is shown"));
        }

        @Test
        @Tag("fmuc-R71")
        public void testEachJoiningNodeShowsItsStateAndWhenAnythingWasLastReceived() {
            // Arrange
            final String cy = h.acceptJoinFrom(WEST, "Cy");
            h.acceptJoinFrom(EAST, "Eve");
            h.clock.advance(Duration.ofSeconds(42));

            // Act
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "Hello", UUID.randomUUID().toString()));

            // Assert
            assertAll(
                () -> assertEquals(2, h.handler.getInboundFederations().size(), "each joining node is shown"),
                () -> assertEquals(Phase.FEDERATED, inboundPhase(WEST), "the state of each joining node is shown"),
                () -> assertEquals(h.now(), h.inbound(WEST).getLastReceived(), "how long since anything was last received is shown for each node"),
                () -> assertEquals(h.now().minusSeconds(42), h.inbound(EAST).getLastReceived(), "a node from which nothing arrived since it joined shows the time of its join"),
                () -> assertNull(h.inbound(WEST).getNextAttempt(), "a joined node makes no attempts"));
        }

        @Test
        @Tag("fmuc-R71")
        public void testStoppedFederationShowsWhyItStopped() {
            h.federateWithNorth();

            h.handler.stopOutbound();

            assertAll(
                () -> assertEquals(Phase.WAITING, outboundPhase(), "a federation that an administrator stops is shown as Waiting: the joining node may re-establish it"),
                () -> assertNotNull(h.handler.getOutboundFederation().getLastCause(), "the reason for the last change of state is shown"),
                () -> assertFalse(h.handler.getOutboundFederation().getLastCause().toString().isBlank(), "the reason says something"),
                () -> assertNotNull(h.handler.getOutboundFederation().getNextAttempt(), "the time of the next attempt is shown"));
        }
    }

    // ================================================================================================================
    // A failure of the link (R56)
    // ================================================================================================================

    @Nested
    public class FailureOfTheLink
    {
        @Test
        @Tag("fmuc-R56")
        public void testAFailureInterruptsTheFederationAtOnce() {
            h.settings.set(FMUCSettings.defaults());
            final MUCOccupant ada = h.federateWithNorth();

            h.localSays(ada, "m1", "one");
            h.returnUndelivered(chatTo(NORTH).get(0), PacketError.Condition.remote_server_timeout);

            assertEquals(Phase.WAITING, outboundPhase(), "a failure interrupts the federation at once");
        }

        /**
         * A harness whose sender paces repairs eight at a time, with a federation with North that failed while Ada said
         * thirty messages, and was joined again: the first window of the catch-up is written, and the rest waits for
         * the window to be confirmed.
         *
         * @return the harness, of which what was sent before the catch-up is forgotten.
         */
        private FMUCTestHarness pacedWithACatchUpUnderWay() {
            final int bound = FMUCLimits.QUEUE_BOUND.property().getDefaultValue();
            return pacedWithACatchUpUnderWay(() -> bound);
        }

        /**
         * As {@link #pacedWithACatchUpUnderWay()}, with a sender that holds as many stanzas as the given bound says
         * each time a stanza is queued.
         */
        private FMUCTestHarness pacedWithACatchUpUnderWay(java.util.function.IntSupplier queueBound) {
            final FMUCTestHarness paced = new FMUCTestHarness(8, queueBound);
            paced.room.historyLimit = 50;
            final MUCOccupant ada = paced.federateWithNorth(paced.peerPresence(NORTH, "Ben", BEN, ""));
            paced.clock.advance(Duration.ofSeconds(10));
            paced.localSays(ada, "m0", "into the outage");
            paced.returnUndelivered(paced.messagesTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
            for (int i = 1; i <= 30; i++) {
                paced.localSays(ada, "m" + i, "while down " + i);
            }
            paced.forget();
            paced.elapseUntilProbeIsAnswered(NORTH, paced.settings.get().retryInitial().plusSeconds(2));
            paced.forget();
            paced.receive(paced.peerPresence(NORTH, "Ben", BEN, ""));
            paced.receive(paced.joinSubject(NORTH, "", START.minusSeconds(3600)));
            assertEquals(23, paced.transmitter.backlog(NORTH.getDomain()).repairs(), "scenario: the catch-up must be paced, with 23 of its 31 messages left queued");
            return paced;
        }

        @Test
        @Tag("fmuc-R56")
        @Tag("fmuc-R82")
        public void testCatchUpThatIsNotYetSentIsDiscardedWhenTheFederationIsInterrupted() {
            // Arrange
            final FMUCTestHarness paced = pacedWithACatchUpUnderWay();
            final Message written = paced.messagesTo(NORTH).get(0);
            final List<IQ> windowOfTheFirstCatchUp = windowProbesTo(paced, NORTH.getDomain());
            paced.forget();

            // Act: the link fails again: a message of the catch-up that was written comes back.
            paced.clock.advance(Duration.ofSeconds(1));
            paced.returnUndelivered(written, PacketError.Condition.remote_server_timeout);

            // Assert
            assertAll(
                () -> assertEquals(Phase.WAITING, paced.handler.getOutboundFederation().getPhase(), "scenario: the failure interrupts the federation"),
                () -> assertEquals(0, paced.transmitter.backlog(NORTH.getDomain()).repairs(), "the catch-up of a federation that was interrupted is stale: nothing of it stays queued ahead of the probe and the join request that re-establish the federation"));

            // The probe and the join request that follow are written at once, and the join sends everything back.
            paced.elapseUntilProbeIsAnswered(NORTH, paced.settings.get().retryInitial().plusSeconds(2));
            assertEquals(1, paced.joinRequestsTo(NORTH).size(), "the join request is written without waiting for a window of the stale catch-up to be confirmed: " + describe(paced.sentTo(NORTH)));
            paced.forget();
            paced.receive(paced.peerPresence(NORTH, "Ben", BEN, ""));
            paced.receive(paced.joinSubject(NORTH, "", START.minusSeconds(3600)));
            windowOfTheFirstCatchUp.forEach(probe -> paced.transmitter.confirm(IQ.createResultIQ(probe)));
            releaseWindows(paced, NORTH.getDomain());
            final List<String> expected = new ArrayList<>(List.of("into the outage"));
            for (int i = 1; i <= 30; i++) {
                expected.add("while down " + i);
            }
            assertEquals(expected, paced.messagesTo(NORTH).stream().map(Message::getBody).filter(java.util.Objects::nonNull).collect(Collectors.toList()),
                "the next join sends back every message of the outage, in order, the discarded ones included");
        }

        @Test
        @Tag("fmuc-R51")
        @Tag("fmuc-R82")
        public void testCatchUpThatIsNotYetSentIsDiscardedWhenTheFederationIsEndedAndTheEndNoticeIsSentAtOnce() {
            // Arrange
            final FMUCTestHarness paced = pacedWithACatchUpUnderWay();
            paced.forget();

            // Act: the outbound peer is cleared.
            paced.room.outboundPeer = null;
            paced.handler.applyConfigurationChanges();

            // Assert
            assertAll(
                () -> assertEquals(0, paced.transmitter.backlog(NORTH.getDomain()).queued(), "nothing stays queued for the peer of a federation that ended"),
                () -> assertEquals(1, paced.endNoticesTo(NORTH).size(), "the end notice is written at once, not behind the catch-up: " + describe(paced.sentTo(NORTH))),
                () -> assertEquals(List.of(), paced.messagesTo(NORTH).stream().map(Message::getBody).filter(java.util.Objects::nonNull).collect(Collectors.toList()), "no message of the catch-up is written after the federation ended"));
        }

        @Test
        @Tag("fmuc-R51")
        @Tag("fmuc-R82")
        public void testCatchUpThatIsNotYetSentIsDiscardedWhenTheRoomIsDestroyed() {
            // Arrange
            final FMUCTestHarness paced = pacedWithACatchUpUnderWay();
            paced.forget();

            // Act
            paced.handler.stop();

            // Assert
            assertAll(
                () -> assertEquals(0, paced.transmitter.backlog(NORTH.getDomain()).queued(), "nothing stays queued for the peer of a room that was destroyed"),
                () -> assertEquals(1, paced.endNoticesTo(NORTH).size(), "the end notice is written at once: " + describe(paced.sentTo(NORTH))));
        }

        /**
         * A joined room whose answer to WEST fills what the sender holds for WEST's server, without a stanza of it
         * being refused.
         */
        private FMUCTestHarness joinedWithAnAnswerThatFillsTheSender() {
            final FMUCTestHarness full = new FMUCTestHarness(2, 2);
            for (int i = 0; i < 3; i++) {
                full.addLocalOccupant("Local" + i, "");
            }
            full.room.permittedNodes.add(WEST);
            full.receive(full.joinRequest(WEST, "Wes", "wes@west.example/phone"));
            assertTrue(full.transmitter.backlog(WEST.getDomain()).isFull() && full.transmitter.backlog(WEST.getDomain()).refused() == 0,
                "scenario: the sender must hold as many stanzas for WEST's server as it may, and have refused none: " + full.transmitter.backlog(WEST.getDomain()));
            full.forget();
            return full;
        }

        @Test
        @Tag("fmuc-R51")
        @Tag("fmuc-R82")
        public void testEndNoticeIsSentWhenTheAnswerThatTheFederationEndsFillsTheSender() {
            // Arrange
            final FMUCTestHarness full = joinedWithAnAnswerThatFillsTheSender();

            // Act: the room is taken off the list of permitted rooms.
            full.room.permittedNodes.remove(WEST);
            full.handler.applyConfigurationChanges();

            // Assert
            assertAll(
                () -> assertEquals(1, full.endNoticesTo(WEST).size(), "the stale answer makes way for the end notice, which is sent: " + describe(full.sentTo(WEST))),
                () -> assertEquals(0, full.transmitter.backlog(WEST.getDomain()).refused(), "the sender refuses nothing"));
        }

        @Test
        @Tag("fmuc-R51")
        @Tag("fmuc-R82")
        public void testEndNoticeIsSentWhenARoomIsDestroyedWhileItsAnswerFillsTheSender() {
            // Arrange
            final FMUCTestHarness full = joinedWithAnAnswerThatFillsTheSender();

            // Act
            full.handler.stop();

            // Assert
            assertAll(
                () -> assertEquals(1, full.endNoticesTo(WEST).size(), "the stale answer makes way for the end notice, which is sent: " + describe(full.sentTo(WEST))),
                () -> assertEquals(0, full.transmitter.backlog(WEST.getDomain()).refused(), "the sender refuses nothing"));
        }

        @Test
        @Tag("fmuc-R51")
        @Tag("fmuc-R82")
        public void testLeavesAndEndNoticeAreSentWhenTheCatchUpThatTheFederationEndsFillsTheSender() {
            // Arrange: a joining room whose catch-up is paced; the sender holds no more than what is left of it.
            final int[] bound = { FMUCLimits.QUEUE_BOUND.property().getDefaultValue() };
            final FMUCTestHarness full = pacedWithACatchUpUnderWay(() -> bound[0]);
            bound[0] = full.transmitter.backlog(NORTH.getDomain()).queued();
            assertTrue(full.transmitter.backlog(NORTH.getDomain()).isFull(), "scenario: the sender must hold as many stanzas for NORTH's server as it may: " + full.transmitter.backlog(NORTH.getDomain()));
            final long refusedBefore = full.transmitter.backlog(NORTH.getDomain()).refused();
            full.forget();

            // Act: the outbound peer is cleared.
            full.room.outboundPeer = null;
            full.handler.applyConfigurationChanges();

            // Assert
            final List<Presence> toNorth = full.presencesTo(NORTH);
            assertAll(
                () -> assertEquals(1, full.endNoticesTo(NORTH).size(), "the stale catch-up makes way for the end notice, which is sent: " + describe(full.sentTo(NORTH))),
                () -> assertTrue(toNorth.size() >= 2 && toNorth.get(0).getType() == Presence.Type.unavailable, "the leave of the contributed occupant is sent ahead of the end notice: " + describe(toNorth)),
                () -> assertEquals(refusedBefore, full.transmitter.backlog(NORTH.getDomain()).refused(), "the sender refuses nothing more"));
        }

        @Test
        @Tag("fmuc-R51")
        @Tag("fmuc-R82")
        public void testJoinAnswerThatIsNotYetSentIsDiscardedWhenTheJoinedSideEndsTheFederation() {
            // Arrange: a joined room whose answer of twenty occupants is paced.
            final FMUCTestHarness paced = new FMUCTestHarness(8, FMUCLimits.QUEUE_BOUND.property().getDefaultValue());
            for (int i = 1; i <= 20; i++) {
                paced.localJoins("Local" + i);
            }
            paced.acceptJoinFrom(WEST, "Cy");
            final int repairsBefore = paced.transmitter.backlog(WEST.getDomain()).repairs();
            paced.forget();

            // Act: the room is taken off the list of permitted rooms.
            paced.room.permittedNodes.remove(WEST);
            paced.handler.applyConfigurationChanges();

            // Assert
            assertAll(
                () -> assertTrue(repairsBefore > 0, "scenario: the answer must be paced, with stanzas left queued"),
                () -> assertEquals(0, paced.transmitter.backlog(WEST.getDomain()).queued(), "nothing of the answer stays queued for a joining room whose federation ended"),
                () -> assertEquals(1, paced.endNoticesTo(WEST).size(), "the end notice is written at once: " + describe(paced.sentTo(WEST))));
        }

        @Test
        @Tag("fmuc-R7")
        @Tag("fmuc-R82")
        public void testRepairsLeftForThePeerAreDiscardedBeforeANewJoinRequest() {
            // Arrange: repair stanzas of the room to the room that it is about to join are left queued behind a window.
            final FMUCTestHarness paced = new FMUCTestHarness(2, FMUCLimits.QUEUE_BOUND.property().getDefaultValue());
            for (int i = 1; i <= 5; i++) {
                paced.transmitter.submit(message("<message type='groupchat' from='" + ROOM + "/Zoe' to='" + NORTH + "' id='stale-" + i + "'><body>stale " + i + "</body></message>"), FMUCPeerTransmit.Traffic.CATCH_UP);
            }
            assertEquals(3, paced.transmitter.backlog(NORTH.getDomain()).repairs(), "scenario: three stale repair stanzas wait for their window to be confirmed");
            paced.forget();

            // Act
            paced.room.outboundPeer = NORTH;
            paced.localJoins("Ada");

            // Assert
            assertAll(
                () -> assertEquals(1, paced.joinRequestsTo(NORTH).size(), "the join request is written at once, not behind what was left queued: " + describe(paced.sentTo(NORTH))),
                () -> assertEquals(0, paced.transmitter.backlog(NORTH.getDomain()).repairs(), "what was left queued for the peer is discarded: the answer to the request replaces whatever it would have told the peer"));
        }
    }
}
