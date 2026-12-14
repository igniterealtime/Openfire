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

import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.Role;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.EAST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.MUC_USER_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.fmucAttribute;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.localUser;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.presence;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the part of FMUC that sends, routes and returns private messages between nodes (R30, R31), called directly
 * rather than through the entry points of {@link FMUCHandler}.
 *
 * @author Matthew Vivian
 */
public class FMUCPrivateMessagesTest
{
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

    @Test
    public void privateMessageToAnOccupantOfAnotherNodeIsRelayed() {
        // Arrange: Cy is known through WEST and Eve through EAST, both of which joined the room.
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        h.acceptJoinFrom(EAST, "Eve");
        final Message message = FMUCTestHarness.message("<message type='chat' id='pm-1' from='" + WEST + "/Cy' to='" + ROOM + "/Eve'><body>A word in private</body>" + h.fmucElement(cy) + "</message>");

        // Act
        h.handler.privateMessages().routePrivateMessage(WEST, message, FMUCStanzas.parse(message, h.now()));

        // Assert
        final List<Packet> sent = h.sent();
        assertEquals(1, sent.size(), "a private message for an occupant known through another node is relayed to that node, and to no other: " + describe(sent));
        assertAll(
            () -> assertEquals(new JID(EAST + "/Eve"), sent.get(0).getTo(), "it goes to the recipient's nickname in the room of the node it is known through"),
            () -> assertEquals(new JID(ROOM + "/Cy"), sent.get(0).getFrom(), "it comes from the sender's occupant address in the local room"),
            () -> assertEquals(cy, fmucAttribute(sent.get(0), "from"), "'fmuc from' is the sender's real address"),
            () -> assertTrue(h.room.privateDeliveries.isEmpty(), "it is not delivered locally"));
    }
    /**
     * A user who is in the room joins it with one more client, under the same nickname.
     */
    private MUCOccupant secondSession(final String nickname, final String resource) {
        final JID user = new JID(localUser(nickname).toBareJID() + "/" + resource);
        final MUCOccupant occupant = h.room.addLocalOccupant(nickname, user, Role.participant, Affiliation.none,
            presence("<presence to='" + ROOM + "/" + nickname + "'><x xmlns='" + MUC_USER_NS + "'><item jid='" + user + "' affiliation='none' role='participant'/></x></presence>"));
        h.handler.join(occupant);
        h.handler.propagate(occupant.getPresence(), occupant);
        return occupant;
    }

    private List<Message> errorsGivenTo(final MUCOccupant occupant) {
        return h.room.entry(occupant).sentDirectly.stream().filter(Message.class::isInstance).map(Message.class::cast)
            .filter(message -> message.getType() == Message.Type.error).collect(Collectors.toList());
    }

    @Test
    public void privateMessageFromAnotherNodeIsDeliveredToEverySessionUnderTheNickname() {
        // Arrange: Ann is in the room with two clients, under one nickname.
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        final MUCOccupant laptop = h.localJoins("Ann");
        final MUCOccupant phone = secondSession("Ann", "phone");
        h.forget();
        final Message message = FMUCTestHarness.message("<message type='chat' id='pm-1' from='" + WEST + "/Cy' to='" + ROOM + "/Ann'><body>A word in private</body>" + h.fmucElement(cy) + "</message>");

        // Act
        h.handler.privateMessages().routePrivateMessage(WEST, message, FMUCStanzas.parse(message, h.now()));

        // Assert
        assertEquals(Set.of(laptop, phone), h.room.privateDeliveries.stream().map(delivery -> delivery.recipient()).collect(Collectors.toSet()),
            "a private message is delivered to each session of the user who holds the nickname, as one from a local occupant is");
        assertEquals(2, h.room.privateDeliveries.size(), "once to each");
    }

    @Test
    public void privateMessageToAUserWithSeveralSessionsAtAnotherNodeIsSentOnce() {
        // Arrange: a user of WEST is in the room with two clients, under one nickname.
        final String phone = h.acceptJoinFrom(WEST, "Dee");
        h.receive(h.peerPresence(WEST, "Dee", new JID(phone).toBareJID() + "/tablet", ""));
        final MUCOccupant ann = h.localJoins("Ann");
        h.forget();

        // Act
        h.localWhispers(ann, h.room.occupant("Dee"), "A word in private");

        // Assert
        assertEquals(1, h.messagesTo(WEST).size(), "the node delivers a private message to each session of its own user, so it is sent the message once: " + describe(h.sentTo(WEST)));
    }

    @Test
    public void errorWithoutFmucElementIsGivenToTheSessionThatSentThePrivateMessage() {
        // Arrange
        h.acceptJoinFrom(WEST, "Cy");
        final MUCOccupant laptop = h.localJoins("Ann");
        final MUCOccupant phone = secondSession("Ann", "phone");
        h.forget();
        h.localWhispers(phone, h.room.occupant("Cy"), "A word in private");
        final Packet sent = h.messagesTo(WEST).get(0);

        // Act: the other server cannot deliver it, and returns an error without the 'fmuc' element.
        h.returnUndelivered(sent, PacketError.Condition.service_unavailable);

        // Assert
        assertAll(
            () -> assertEquals(1, errorsGivenTo(phone).size(), "the session that sent the private message is given the error"),
            () -> assertEquals(sent.getID(), errorsGivenTo(phone).get(0).getID(), "with the 'id' of its message"),
            () -> assertEquals(new JID(ROOM + "/Cy"), errorsGivenTo(phone).get(0).getFrom(), "from the occupant that it wrote to"),
            () -> assertTrue(errorsGivenTo(laptop).isEmpty(), "the user's other session, which did not send it, is not"),
            () -> assertNotNull(h.room.occupant("Cy"), "an occupant that cannot be reached is not a failure of the link (R55): its occupants stay"),
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, h.handler.federationWith(WEST).getPhase(), "and the federation goes on"));
    }

    @Test
    public void errorWithFmucElementIsGivenToTheSessionThatItNames() {
        // Arrange
        h.acceptJoinFrom(WEST, "Cy");
        final MUCOccupant laptop = h.localJoins("Ann");
        final MUCOccupant phone = secondSession("Ann", "phone");
        h.forget();
        h.localWhispers(phone, h.room.occupant("Cy"), "A word in private");
        final Packet sent = h.messagesTo(WEST).get(0);

        // Act
        h.receiveError("<message type='error' id='" + sent.getID() + "' from='" + sent.getTo() + "' to='" + sent.getFrom() + "'>"
            + "<error type='cancel'><item-not-found xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error>" + h.fmucElement(phone.getUserAddress().toString()) + "</message>");

        // Assert
        assertAll(
            () -> assertEquals(1, errorsGivenTo(phone).size(), "the session that 'fmuc from' names is given the error"),
            () -> assertTrue(errorsGivenTo(laptop).isEmpty(), "the user's other session is not"));
    }

    @Test
    public void errorIsGivenToTheSenderOfThePrivateMessageAfterItChangedNickname() {
        // Arrange
        h.acceptJoinFrom(WEST, "Cy");
        final MUCOccupant ann = h.localJoins("Ann");
        h.forget();
        h.localWhispers(ann, h.room.occupant("Cy"), "A word in private");
        final Packet sent = h.messagesTo(WEST).get(0);
        h.localRenames(ann, "Annie");

        // Act: the error is addressed to the nickname that the message was sent from.
        h.returnUndelivered(sent, PacketError.Condition.service_unavailable);

        // Assert
        assertEquals(1, errorsGivenTo(ann).size(), "the error is given to the occupant that sent the message, whatever its nickname is by then");
    }

    @Test
    public void errorIsNotGivenToAnotherOccupantThatTookTheSendersNickname() {
        // Arrange: Ann sends a private message and changes nickname; Bea then takes the nickname that Ann had.
        h.acceptJoinFrom(WEST, "Cy");
        final MUCOccupant ann = h.localJoins("Ann");
        final MUCOccupant bea = h.localJoins("Bea");
        h.forget();
        h.localWhispers(ann, h.room.occupant("Cy"), "A word in private");
        final Packet sent = h.messagesTo(WEST).get(0);
        h.localRenames(ann, "Annie");
        h.localRenames(bea, "Ann");

        // Act
        h.returnUndelivered(sent, PacketError.Condition.service_unavailable);

        // Assert
        assertAll(
            () -> assertEquals(1, errorsGivenTo(ann).size(), "the error is given to the occupant that sent the message"),
            () -> assertTrue(errorsGivenTo(bea).isEmpty(), "and not to the occupant that holds its old nickname"));
    }
}
