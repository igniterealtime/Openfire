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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.FMUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.fmucAttribute;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.fmucs;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.localUser;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies what a room does with an error that a node, or a server on its behalf, returns for a private message that
 * the room relayed to an occupant known through that node (R30, R31, R55): the error is given to the sender, it is a
 * failure of the link only when the link failed, and an error for a message that the room did not relay is given to
 * no one.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomReturnedPrivateMessageTest
{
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
    public void createHarness() {
        FMUCTestHarness.setFmucEnabledForServer(true);
        h = new FMUCTestHarness();
    }

    private FMUCFederation.Phase outboundPhase() {
        return h.handler.getOutboundFederation().getPhase();
    }

    /**
     * What reached a local occupant directly or as a private delivery.
     */
    private List<Packet> reached(final MUCOccupant occupant) {
        final List<Packet> reached = new ArrayList<>(h.room.entry(occupant).sentDirectly);
        h.room.privateDeliveries.stream().filter(delivery -> delivery.recipient() == occupant).forEach(delivery -> reached.add(delivery.message()));
        return reached;
    }

    /**
     * Ada, a local occupant, sends Ben, known through NORTH, a private message; returns it as it was sent to NORTH.
     */
    private Message adaWhispersToBen(final MUCOccupant ada) {
        h.localWhispers(ada, h.room.occupant("Ben"), "A word in private");
        final List<Message> sent = h.messagesTo(NORTH);
        assertEquals(1, sent.size(), "scenario: the private message must be sent to NORTH: " + describe(h.sent()));
        h.forget();
        return sent.get(0);
    }

    private String returnedWithFmuc(final String id, final String nickname, final String condition, final String body) {
        return "<message type='error' id='" + id + "' from='" + NORTH + "/" + nickname + "' to='" + ROOM + "/Ada'><body>" + body + "</body>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + localUser("Ada") + "'/><error type='cancel'><" + condition + " xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></message>";
    }

    @ParameterizedTest
    @EnumSource(value = PacketError.Condition.class, names = {"service_unavailable", "recipient_unavailable", "item_not_found"})
    @Tag("fmuc-R31")
    public void testErrorWithoutFmucForARelayedPrivateMessageReachesItsSenderAndIsNoFailure(PacketError.Condition condition) {
        // Arrange
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        final Message sent = adaWhispersToBen(ada);

        // Act: NORTH's server returns it as Openfire returns what it cannot deliver, without the 'fmuc' element.
        h.returnUndelivered(sent, condition);

        // Assert
        final List<Packet> reachedAda = reached(ada);
        assertEquals(1, reachedAda.size(), "the sender is told once that the private message was not delivered: " + reachedAda);
        assertAll(
            () -> assertEquals(condition, reachedAda.get(0).getError().getCondition(), "with the condition that was returned"),
            () -> assertEquals(new JID(ROOM + "/Ben"), reachedAda.get(0).getFrom(), "from the occupant address it was sent to"),
            () -> assertEquals(sent.getID(), reachedAda.get(0).getID(), "with the 'id' of the message"),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, outboundPhase(), "an occupant that cannot be reached there is not a failure of the link"));
    }

    @Test
    @Tag("fmuc-R31")
    public void testErrorWithFmucAndADeliveryConditionForARelayedPrivateMessageReachesItsSenderAndIsNoFailure() {
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        final Message sent = adaWhispersToBen(ada);

        h.receive(returnedWithFmuc(sent.getID(), "Ben", "recipient-unavailable", "A word in private"));

        assertAll(
            () -> assertEquals(1, reached(ada).size(), "the sender is told once: " + reached(ada)),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, outboundPhase(), "a server that returns the payload with the error makes it no failure of the link either"));
    }

    @Test
    @Tag("fmuc-R31")
    @Tag("fmuc-R55")
    public void testRelayedPrivateMessageThatThisServerCouldNotDeliverIsAFailureAndReachesItsSender() {
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        final Message sent = adaWhispersToBen(ada);

        h.returnUndelivered(sent, PacketError.Condition.remote_server_not_found);

        assertAll(
            () -> assertEquals(1, reached(ada).size(), "the sender is told: " + reached(ada)),
            () -> assertEquals(FMUCFederation.Phase.WAITING, outboundPhase(), "a peer server that cannot be reached is a failure of the link"));
    }

    @Test
    @Tag("fmuc-R31")
    public void testErrorForAPrivateMessageThatWasNeverRelayedReachesNoOne() {
        // Arrange: Ada never sent Ben a private message.
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));

        // Act: NORTH returns an "error" whose body is words of its choosing.
        h.receive(returnedWithFmuc("pm-forged", "Ben", "item-not-found", "Words Ada never sent"));

        // Assert
        assertAll(
            () -> assertTrue(reached(ada).isEmpty(), "an error for a private message the room did not relay is not delivered: " + reached(ada)),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, outboundPhase(), "it changes nothing else"));
    }

    @Test
    @Tag("fmuc-R31")
    public void testErrorFromANicknameTheMessageWasNotSentToReachesNoOne() {
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""), h.peerPresence(NORTH, "Cara", "cara@north.example/desk", ""));
        final Message sent = adaWhispersToBen(ada);

        h.receive(returnedWithFmuc(sent.getID(), "Cara", "item-not-found", "From Cara"));

        assertTrue(reached(ada).isEmpty(), "an error from a nickname that the message was not sent to is not delivered: " + reached(ada));
    }

    @Test
    @Tag("fmuc-R31")
    public void testErrorForARelayedPrivateMessageReachesItsSenderOnceAndWithoutTheNodesContent() {
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        final Message sent = adaWhispersToBen(ada);

        h.receive(returnedWithFmuc(sent.getID(), "Ben", "item-not-found", "Words Ada never sent"));
        h.receive(returnedWithFmuc(sent.getID(), "Ben", "item-not-found", "And more of them"));

        final List<Packet> reachedAda = reached(ada);
        assertEquals(1, reachedAda.size(), "one error is given for one private message: " + reachedAda);
        assertAll(
            () -> assertNull(((Message) reachedAda.get(0)).getBody(), "what the node put in the error, other than the error itself, is not delivered"),
            () -> assertTrue(fmucs(reachedAda.get(0)).isEmpty(), "nor is the 'fmuc' element"));
    }

    @Test
    @Tag("fmuc-R31")
    public void testErrorAfterTheLinkTimeoutReachesNoOne() {
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        final Message sent = adaWhispersToBen(ada);
        h.clock.advance(h.settings.get().linkTimeout().plus(Duration.ofSeconds(1)));

        h.receive(returnedWithFmuc(sent.getID(), "Ben", "item-not-found", "Late"));

        assertTrue(reached(ada).isEmpty(), "an error that arrives after the link timeout is no longer expected, and is not delivered: " + reached(ada));
    }

    @Test
    @Tag("fmuc-R31")
    public void testErrorForAPassedOnPrivateMessageGoesBackToTheSendersNode() {
        // Arrange: Cy, known through WEST, sends Ben, known through NORTH, a private message, which the room passes on.
        h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        h.receive("<message type='chat' id='pm-cy' from='" + WEST + "/Cy' to='" + ROOM + "/Ben'><body>Hello Ben</body>" + h.fmucElement(cy) + "</message>");
        final List<Message> passedOn = h.messagesTo(NORTH);
        assertEquals(1, passedOn.size(), "scenario: the message must be passed on to NORTH: " + describe(h.sent()));
        h.forget();

        // Act
        h.returnUndelivered(passedOn.get(0), PacketError.Condition.recipient_unavailable);

        // Assert
        final List<Message> back = h.messagesTo(WEST);
        assertEquals(1, back.size(), "the error goes back to the node of the sender: " + describe(h.sent()));
        assertAll(
            () -> assertEquals(new JID(WEST + "/Cy"), back.get(0).getTo(), "to the sender's nickname there"),
            () -> assertEquals(cy, fmucAttribute(back.get(0), "from"), "with 'fmuc from' the sender, so that the node can find its occupant"),
            () -> assertEquals(PacketError.Condition.recipient_unavailable, back.get(0).getError().getCondition(), "with the condition returned"),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, outboundPhase(), "it is not a failure of the link"));
    }
}
