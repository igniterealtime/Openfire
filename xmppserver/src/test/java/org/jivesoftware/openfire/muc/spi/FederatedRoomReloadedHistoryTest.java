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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.DELAY_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.EAST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.FMUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.MUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.describe;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.stamp;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Verifies what a room knows of its history after a restart. A message reloaded from the conversation log carries its
 * original time first and the time it was logged last, and 'since' in a join request (R35) is compared with the
 * latter. A room whose history is reloaded keeps the latest timestamp it received from the room it joins (its
 * high-water mark), written when the federation changes phase and at shutdown, and after a restart asks for the
 * history since that mark (R62, R64).
 *
 * @author Matthew Vivian
 */
public class FederatedRoomReloadedHistoryTest
{
    private static final String BEN = "ben@north.example/desk";

    /**
     * A store of marks that stands for the service's properties, which outlive a restart, and counts the writes.
     */
    private static final class RecordingMarks implements FMUCHighWaterMarkStore
    {
        final Map<JID, Stored> stored = new HashMap<>();
        int saves;
        int deletes;
        boolean failing;

        @Override
        public Stored load(final JID room) {
            return stored.get(room.asBareJID());
        }

        @Override
        public boolean save(final JID room, final Stored mark) {
            saves++;
            if (failing) {
                return false;
            }
            stored.put(room.asBareJID(), mark);
            return true;
        }

        @Override
        public void delete(final JID room) {
            deletes++;
            stored.remove(room.asBareJID());
        }
    }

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
    public void testSinceIsComparedWithTheTimeAReloadedMergedMessageWasAccepted() {
        // Arrange: as MUCRoomHistory.parseHistoricMessage rebuilds a merged message from the conversation log: the
        // delay of the logged stanza (its original time), then the one that the reload adds (the time it was logged).
        final Instant original = START.minusSeconds(3900);
        final Instant accepted = START.minusSeconds(300);
        h.room.store(FMUCTestHarness.message("<message type='groupchat' from='" + ROOM + "/Eve' id='m-old'><body>Said long ago, merged lately</body>"
            + "<delay xmlns='" + DELAY_NS + "' from='" + ROOM + "' stamp='" + stamp(original) + "'/>"
            + "<delay xmlns='" + DELAY_NS + "' from='" + ROOM + "' stamp='" + stamp(accepted) + "'/></message>"));
        h.room.permittedNodes.add(WEST);

        // Act
        h.receive("<presence from='" + WEST + "/Dee' to='" + ROOM + "/Dee'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='dee@west.example/tablet' initial='true' sync_stamp='" + stamp(h.now()) + "'/>"
            + "<x xmlns='" + MUC_NS + "'><history since='" + stamp(accepted.minusSeconds(60)) + "'/></x>"
            + FMUCTestHarness.item("participant", "none", "dee@west.example/tablet") + "</presence>");

        // Assert
        final List<Message> history = h.messagesTo(WEST).stream().filter(message -> message.getBody() != null).collect(Collectors.toList());
        assertEquals(1, history.size(), "a merged message that the room accepted after 'since' is sent, although its original time is earlier: " + describe(h.sentTo(WEST)));
        final Element delay = history.get(0).getChildElement("delay", DELAY_NS);
        assertEquals(original, Instant.parse(delay.attributeValue("stamp")), "it is sent with its original time");
    }

    @Test
    @Tag("fmuc-R64")
    public void rejoinAfterARestartAsksForHistorySinceTheStoredMark() {
        // Arrange: the room joined NORTH and received a message from it; then the server shuts down.
        final RecordingMarks marks = new RecordingMarks();
        final FMUCTestHarness before = federatedThenMessaged(marks, true);
        final Instant mark = before.handler.getOutboundFederation().getLatestStamp();
        before.handler.storeHighWaterMark();

        // Act: after the restart, a user joins the room again.
        final FMUCTestHarness after = restarted(marks, true);
        after.localJoins("Ada");

        // Assert
        assertEquals(mark.minus(FMUCHandler.SINCE_MARGIN), sinceOf(after.joinRequestsTo(NORTH)),
            "the join request after a restart must ask for the history since the stored mark, less the margin of R62");
    }

    @Test
    @Tag("fmuc-R64")
    public void rejoinAfterACrashAsksForHistorySinceTheMarkOfTheLastChangeOfPhase() {
        // Arrange: the room joined NORTH, received a message, and the link then failed; the server then stops
        // without shutting down, so only what was written when the federation changed phase is kept.
        final RecordingMarks marks = new RecordingMarks();
        final FMUCTestHarness before = federatedThenMessaged(marks, true);
        final Instant mark = before.handler.getOutboundFederation().getLatestStamp();
        before.returnUndelivered(before.messagesTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
        assertEquals(FMUCFederation.Phase.WAITING, before.handler.getOutboundFederation().getPhase(), "scenario: the failure must leave the room Waiting");

        // Act
        final FMUCTestHarness after = restarted(marks, true);
        after.localJoins("Ada");

        // Assert
        assertEquals(mark.minus(FMUCHandler.SINCE_MARGIN), sinceOf(after.joinRequestsTo(NORTH)),
            "the mark written when the link failed must be the one asked from after the restart");
    }

    @Test
    @Tag("fmuc-R64")
    public void markIsWrittenWhenTheFederationChangesPhaseNotForEachStanza() {
        // Arrange
        final RecordingMarks marks = new RecordingMarks();
        final FMUCTestHarness before = federatedThenMessaged(marks, true);
        final int savesOnceFederated = marks.saves;

        // Act
        for (int i = 0; i < 5; i++) {
            before.clock.advance(Duration.ofSeconds(1));
            before.receive(before.peerMessage(NORTH, "Ben", BEN, "m-" + i, "More", UUID.randomUUID().toString()));
        }
        final int savesAfterMessages = marks.saves;
        before.returnUndelivered(before.messagesTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);

        // Assert
        assertAll(
            () -> assertEquals(1, savesOnceFederated, "the mark must be written once when the join completes"),
            () -> assertEquals(savesOnceFederated, savesAfterMessages, "messages received while Federated must not write the mark"),
            () -> assertEquals(savesOnceFederated + 1, marks.saves, "the change to Waiting when the link fails must write the mark once"),
            () -> assertEquals(before.handler.getOutboundFederation().getLatestStamp(), marks.stored.get(ROOM).mark(), "the mark written must be the latest received"));
    }

    @Test
    @Tag("fmuc-R64")
    public void markThatCouldNotBeWrittenIsWrittenAtTheNextOpportunity() {
        // Arrange: the store fails when the link fails, and has recovered by the time the server shuts down.
        final RecordingMarks marks = new RecordingMarks();
        final FMUCTestHarness before = federatedThenMessaged(marks, true);
        marks.failing = true;
        before.returnUndelivered(before.messagesTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
        marks.failing = false;
        final int savesBeforeShutdown = marks.saves;

        // Act
        before.handler.storeHighWaterMark();

        // Assert
        assertEquals(savesBeforeShutdown + 1, marks.saves, "the shutdown writes the mark again");
        assertEquals(before.handler.getOutboundFederation().getLatestStamp(), marks.stored.containsKey(ROOM) ? marks.stored.get(ROOM).mark() : null,
            "a mark that the store failed to write is not taken as written, so the shutdown writes it");
    }

    @Test
    @Tag("fmuc-R64")
    public void linkThatFailsAgainWithoutNewStanzasWritesTheMarkNoMore() {
        // Arrange: the link failed once, which wrote the mark.
        final RecordingMarks marks = new RecordingMarks();
        final FMUCTestHarness before = federatedThenMessaged(marks, true);
        before.returnUndelivered(before.messagesTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
        final int savesAfterFirstFailure = marks.saves;

        // Act: twice, the room joins again, with an answer that brings nothing newer, and the link fails again.
        for (int i = 0; i < 2; i++) {
            before.forget();
            before.elapseUntilProbeIsAnswered(NORTH, Duration.ofMinutes(5));
            assertEquals(1, before.joinRequestsTo(NORTH).size(), "scenario: the room must ask to join again: " + describe(before.sent()));
            before.receive(before.joinSubject(NORTH, "", START.minusSeconds(3600)));
            assertEquals(FMUCFederation.Phase.FEDERATED, before.handler.getOutboundFederation().getPhase(), "scenario: the room must be Federated again");
            before.forget();
            before.localSays(before.room.occupant("Ada"), "m-again-" + i, "Still here");
            before.returnUndelivered(before.messagesTo(NORTH).get(0), PacketError.Condition.remote_server_not_found);
        }

        // Assert
        assertEquals(savesAfterFirstFailure, marks.saves, "a change of phase writes the mark only when it moved: a link that flaps without new stanzas from the peer writes nothing more");
    }

    @Test
    @Tag("fmuc-R64")
    public void rejoinAfterARestartAsksForAllHistoryWhenTheRoomDoesNotKeepIt() {
        // Arrange: the room's history is not reloaded after a restart, so it needs all the history its peer holds.
        final RecordingMarks marks = new RecordingMarks();
        final FMUCTestHarness before = federatedThenMessaged(marks, false);
        before.handler.storeHighWaterMark();

        // Act
        final FMUCTestHarness after = restarted(marks, false);
        after.localJoins("Ada");

        // Assert
        assertAll(
            () -> assertEquals(0, marks.saves, "a room whose history is not reloaded must not write a mark"),
            () -> assertNull(sinceOf(after.joinRequestsTo(NORTH)), "a room whose history is not reloaded must ask for all history after a restart"));
    }

    @Test
    @Tag("fmuc-R64")
    public void markReceivedFromAnotherRoomIsNotUsed() {
        // Arrange: the stored mark was received from EAST, which the room joined before it was set to join NORTH.
        final RecordingMarks marks = new RecordingMarks();
        marks.stored.put(ROOM, new FMUCHighWaterMarkStore.Stored(EAST, START.minusSeconds(600)));

        // Act
        final FMUCTestHarness after = restarted(marks, true);
        after.localJoins("Ada");

        // Assert
        assertNull(sinceOf(after.joinRequestsTo(NORTH)), "a mark received from another room must not limit the history asked of this one");
    }

    @Test
    @Tag("fmuc-R64")
    public void markIsRemovedWhenTheRoomIsDestroyed() {
        // Arrange
        final RecordingMarks marks = new RecordingMarks();
        final FMUCTestHarness before = federatedThenMessaged(marks, true);
        assertNotNull(marks.stored.get(ROOM), "scenario: the mark must have been written when the join completed");

        // Act
        before.handler.stop();

        // Assert
        assertNull(marks.stored.get(ROOM), "a destroyed room must leave no mark behind (R1)");
    }

    @Test
    @Tag("fmuc-R64")
    public void markIsRemovedWhenTheOutboundPeerIsCleared() {
        // Arrange
        final RecordingMarks marks = new RecordingMarks();
        final FMUCTestHarness before = federatedThenMessaged(marks, true);
        assertNotNull(marks.stored.get(ROOM), "scenario: the mark must have been written when the join completed");

        // Act
        before.room.outboundPeer = null;
        before.handler.applyConfigurationChanges();

        // Assert
        assertNull(marks.stored.get(ROOM), "a room that no longer joins a peer must leave no mark behind");
    }

    @Test
    @Tag("fmuc-R64")
    public void storedMarkIsReadBackAsWritten() {
        // Arrange
        final FMUCHighWaterMarkStore.Stored stored = new FMUCHighWaterMarkStore.Stored(NORTH, Instant.parse("2026-11-28T09:59:58.123Z"));

        // Act
        final FMUCHighWaterMarkStore.Stored read = FMUCHighWaterMarkStore.InServiceProperties.parse(FMUCHighWaterMarkStore.InServiceProperties.format(stored));

        // Assert
        assertAll(
            () -> assertEquals(stored, read, "a mark must be read back as it was written"),
            () -> assertNull(FMUCHighWaterMarkStore.InServiceProperties.parse("orchard@rooms.north.example not-a-time"), "a value that cannot be read must be taken as no mark"),
            () -> assertNull(FMUCHighWaterMarkStore.InServiceProperties.parse(""), "an empty value must be taken as no mark"));
    }

    /**
     * Returns a harness whose room joined NORTH (which contributed Ben) and then received a message from Ben.
     */
    private static FMUCTestHarness federatedThenMessaged(final RecordingMarks marks, final boolean keepsHistory) {
        final FMUCTestHarness harness = new FMUCTestHarness(marks);
        harness.room.keepsHistoryAcrossRestart = keepsHistory;
        final MUCOccupant ada = harness.federateWithNorth(harness.peerPresence(NORTH, "Ben", BEN, ""));
        harness.clock.advance(Duration.ofSeconds(5));
        harness.receive(harness.peerMessage(NORTH, "Ben", BEN, "m-live", "Hello", UUID.randomUUID().toString()));
        harness.clock.advance(Duration.ofSeconds(1));
        harness.localSays(ada, "m-reply", "Hello back");
        return harness;
    }

    /**
     * Returns a harness that stands for the same room after a restart: nothing of the earlier handler is kept but the
     * store of marks. Its clock is ten minutes on.
     */
    private static FMUCTestHarness restarted(final RecordingMarks marks, final boolean keepsHistory) {
        final FMUCTestHarness harness = new FMUCTestHarness(marks);
        harness.room.keepsHistoryAcrossRestart = keepsHistory;
        harness.room.outboundPeer = NORTH;
        harness.clock.advance(Duration.ofMinutes(10));
        return harness;
    }

    /**
     * Returns the 'since' of the history asked for in the only join request.
     */
    private static Instant sinceOf(final List<Presence> joinRequests) {
        assertEquals(1, joinRequests.size(), "scenario: exactly one join request must have been sent: " + describe(joinRequests));
        final Element x = joinRequests.get(0).getChildElement("x", MUC_NS);
        final Element history = x == null ? null : x.element("history");
        final String since = history == null ? null : history.attributeValue("since");
        return since == null ? null : Instant.parse(since);
    }
}
