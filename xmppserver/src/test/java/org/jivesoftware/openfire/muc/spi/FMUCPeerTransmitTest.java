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
import org.jivesoftware.openfire.streammanagement.RequestingStreamManager;
import org.jivesoftware.openfire.muc.spi.FMUCPeerTransmit.Traffic;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.isEndNotice;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.isJoinRequest;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies how FMUC stanzas are sent to a peer server: by one scheduler for each peer server ({@link FMUCPeerTransmit}),
 * shared by the rooms that are federated with rooms of that server, which keeps the order of each room, writes live
 * traffic ahead of repair traffic that is not yet written, sends repairs a window at a time and the next window once the
 * peer has answered a probe, keeps one join answer for each peer room, and holds a bounded number of stanzas; that the
 * sender of a service ({@link FMUCTransmitter}) never writes on the thread that hands it a stanza; and that
 * {@link FMUCHandler} sends everything through it, including what a room sends when its federations end (the leaves and
 * end notices of the profile's rule R51).
 *
 * @author Matthew Vivian
 */
public class FMUCPeerTransmitTest
{
    private static final String PEER_DOMAIN = NORTH.getDomain();

    /**
     * Two rooms of this server that are federated with rooms of the same peer server.
     */
    private static final JID ROOM_A = new JID("anchor@" + ROOM.getDomain());
    private static final JID ROOM_B = new JID("beacon@" + ROOM.getDomain());
    private static final JID PEER_A = new JID("anchor@" + PEER_DOMAIN);
    private static final JID PEER_B = new JID("beacon@" + PEER_DOMAIN);

    /**
     * A window that is small enough for a test to count.
     */
    private static final int WINDOW = 4;

    private final FMUCTestHarness.MutableClock clock = new FMUCTestHarness.MutableClock(START);
    private final FMUCTestHarness.RecordingOutbox outbox = new FMUCTestHarness.RecordingOutbox();
    private final FMUCPeerTransmit transmit = new FMUCPeerTransmit(PEER_DOMAIN, outbox, clock, FMUCSettings::defaults, WINDOW, 1000);

    /**
     * An executor that runs nothing until it is told to, as a thread does once the caller has released the room's
     * lock.
     */
    private static final class DeferringExecutor implements Executor
    {
        private final List<Runnable> tasks = new ArrayList<>();

        @Override
        public void execute(final Runnable task) {
            tasks.add(task);
        }

        void runAll() {
            final List<Runnable> toRun = new ArrayList<>(tasks);
            tasks.clear();
            toRun.forEach(Runnable::run);
        }
    }

    @BeforeAll
    public static void startServer() throws Exception {
        FMUCTestHarness.startServer();
    }

    @AfterAll
    public static void stopServer() {
        FMUCTestHarness.stopServer();
    }

    @BeforeEach
    @AfterEach
    public void switchFmucOn() {
        FMUCTestHarness.setFmucEnabledForServer(true);
    }

    // --- Stanzas ----------------------------------------------------------------------------------------------------

    private static Message message(final JID room, final JID peerRoom, final String id) {
        final Message message = new Message();
        message.setType(Message.Type.groupchat);
        message.setID(id);
        message.setFrom(new JID(room.getNode(), room.getDomain(), "Ada"));
        message.setTo(peerRoom);
        message.setBody(id);
        return message;
    }

    /**
     * Hands the scheduler a repair of a number of stanzas from a room to its peer room, with the ids 'prefix-1' and
     * so on.
     */
    private void submitRepair(final JID room, final JID peerRoom, final String prefix, final int count, final Traffic traffic) {
        for (int i = 1; i <= count; i++) {
            assertTrue(transmit.submit(message(room, peerRoom, prefix + "-" + i), traffic), "scenario: the stanza must be taken");
        }
    }

    private List<String> written() {
        return outbox.sent.stream().map(Packet::getID).collect(Collectors.toList());
    }

    private List<String> writtenWithout(final String idPrefix) {
        return written().stream().filter(id -> !id.startsWith(idPrefix)).collect(Collectors.toList());
    }

    private static List<String> ids(final String prefix, final int from, final int to) {
        final List<String> result = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            result.add(prefix + "-" + i);
        }
        return result;
    }

    private static boolean isWindowProbe(final Packet stanza) {
        return stanza instanceof IQ && stanza.getID() != null && stanza.getID().startsWith(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX);
    }

    private List<Packet> windowProbes() {
        return outbox.sent.stream().filter(FMUCPeerTransmitTest::isWindowProbe).collect(Collectors.toList());
    }

    /**
     * The peer answers the window probe that was written last.
     */
    private void answerLastWindowProbe() {
        final List<Packet> probes = windowProbes();
        assertFalse(probes.isEmpty(), "scenario: a window probe must have been written: " + written());
        assertTrue(transmit.confirm(probes.get(probes.size() - 1).getID()), "scenario: the answer must be to the probe that is outstanding");
    }

    // --- The scheduler of one peer server ---------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R82")
    public void liveMessageOvertakesAnUnsentRepair() {
        // Arrange: room B's answer of 200 stanzas is queued, and the first window of it is written.
        submitRepair(ROOM_B, PEER_B, "answer", 200, Traffic.JOIN_ANSWER);
        transmit.drain();
        final int writtenOfTheAnswer = writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX).size();

        // Act: room A's live message is queued after it.
        transmit.submit(message(ROOM_A, PEER_A, "live"), Traffic.LIVE);
        transmit.drain();
        answerLastWindowProbe();
        transmit.drain();

        // Assert
        final List<String> written = written();
        assertAll(
            () -> assertEquals(WINDOW, writtenOfTheAnswer, "no more than one window of the answer may be written before the peer confirms it: " + written),
            () -> assertTrue(written.contains("live"), "the live message of another room must be written although a repair is unsent: " + written),
            () -> assertTrue(written.indexOf("live") < written.indexOf("answer-" + (WINDOW + 1)), "the live message must be written before the unsent remainder of the other room's answer: " + written),
            () -> assertEquals(WINDOW + 1 + 1, written.indexOf("live") + 1, "the live message must be written straight after the window and its probe, without waiting for the probe to be answered: " + written));
    }

    @Test
    @Tag("fmuc-R82")
    public void secondRepairWaitsForTheFirstWindowToBeConfirmed() {
        // Arrange
        submitRepair(ROOM_A, PEER_A, "first", WINDOW + 2, Traffic.JOIN_ANSWER);
        submitRepair(ROOM_B, PEER_B, "second", 3, Traffic.JOIN_ANSWER);

        // Act
        transmit.drain();
        final List<String> beforeTheAnswer = written();
        final int probesBeforeTheAnswer = windowProbes().size();
        answerLastWindowProbe();
        transmit.drain();

        // Assert
        final List<String> repairs = writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX);
        assertAll(
            () -> assertEquals(ids("first", 1, WINDOW), beforeTheAnswer.subList(0, WINDOW), "the first window of the first repair is written at once"),
            () -> assertEquals(1, probesBeforeTheAnswer, "one probe follows the window: " + beforeTheAnswer),
            () -> assertEquals(WINDOW + 1, beforeTheAnswer.size(), "nothing of either repair may be written until the peer has answered the probe that follows the first window: " + beforeTheAnswer),
            () -> assertEquals(ids("first", 1, WINDOW + 2), repairs.subList(0, WINDOW + 2), "the first repair is completed before the second starts: " + repairs),
            () -> assertEquals(List.of("second-1", "second-2"), repairs.subList(WINDOW + 2, repairs.size()), "once the probe is answered the second repair starts, and stops again where the next window ends: " + repairs));
    }

    @Test
    @Tag("fmuc-R82")
    public void orderWithinOneRoomIsKept() {
        // Arrange: live traffic of a room, its repair, and live traffic that follows the repair; and another room's.
        transmit.submit(message(ROOM_A, PEER_A, "a-before"), Traffic.LIVE);
        submitRepair(ROOM_A, PEER_A, "a-repair", WINDOW + 3, Traffic.CATCH_UP);
        transmit.submit(message(ROOM_A, PEER_A, "a-after-1"), Traffic.LIVE);
        transmit.submit(message(ROOM_B, PEER_B, "b-live"), Traffic.LIVE);
        transmit.submit(message(ROOM_A, PEER_A, "a-after-2"), Traffic.LIVE);

        // Act
        transmit.drain();
        answerLastWindowProbe();
        transmit.drain();

        // Assert
        final List<String> ofRoomA = written().stream().filter(id -> id.startsWith("a-")).collect(Collectors.toList());
        final List<String> expected = new ArrayList<>(List.of("a-before"));
        expected.addAll(ids("a-repair", 1, WINDOW + 3));
        expected.addAll(List.of("a-after-1", "a-after-2"));
        assertAll(
            () -> assertEquals(expected, ofRoomA, "what one room sends to its peer room is written in the order in which the room sent it, repair and live alike"),
            () -> assertTrue(written().indexOf("b-live") < written().indexOf("a-repair-" + (WINDOW + 1)), "the live message of the other room does not wait for the repair: " + written()));
    }

    @Test
    @Tag("fmuc-R82")
    public void repeatedJoinRequestSupersedesTheUnsentAnswer() {
        // Arrange: the first window of the answer to the first request is written.
        submitRepair(ROOM_A, PEER_A, "first-answer", 40, Traffic.JOIN_ANSWER);
        transmit.submit(message(ROOM_A, PEER_A, "live-between"), Traffic.LIVE);
        transmit.drain();

        // Act: the same peer room asks again, and the room answers again.
        transmit.supersedeAnswer(ROOM_A, PEER_A);
        submitRepair(ROOM_A, PEER_A, "second-answer", 3, Traffic.JOIN_ANSWER);
        transmit.drain();
        answerLastWindowProbe();
        transmit.drain();

        // Assert
        final List<String> written = writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX);
        final List<String> expected = new ArrayList<>(ids("first-answer", 1, WINDOW));
        expected.add("live-between");
        expected.addAll(ids("second-answer", 1, 3));
        assertAll(
            () -> assertEquals(expected, written, "the unsent remainder of the first answer is dropped and the new answer is sent; live traffic that was queued behind the first answer is kept"),
            () -> assertEquals(0, transmit.backlog().queued(), "nothing of the first answer stays queued"));
    }

    @Test
    @Tag("fmuc-R82")
    public void discardedRepairsOfARoomPairAreNotWrittenAndItsLiveTrafficKeepsItsOrder() {
        // Arrange: the first window of a catch-up is written, and live traffic of the same room waits behind and within it.
        transmit.submit(message(ROOM_A, PEER_A, "live-before"), Traffic.LIVE);
        submitRepair(ROOM_A, PEER_A, "catch-up", WINDOW + 3, Traffic.CATCH_UP);
        transmit.submit(message(ROOM_A, PEER_A, "live-1"), Traffic.LIVE);
        submitRepair(ROOM_A, PEER_A, "answer", 2, Traffic.JOIN_ANSWER);
        transmit.submit(message(ROOM_A, PEER_A, "live-2"), Traffic.LIVE);
        transmit.drain();
        final int repairsBefore = transmit.backlog().repairs();

        // Act
        transmit.discardRepairs(ROOM_A, PEER_A);
        transmit.submit(message(ROOM_A, PEER_A, "live-3"), Traffic.LIVE);
        transmit.drain();

        // Assert
        final List<String> expected = new ArrayList<>(List.of("live-before"));
        expected.addAll(ids("catch-up", 1, WINDOW));
        expected.addAll(List.of("live-1", "live-2", "live-3"));
        assertAll(
            () -> assertEquals(5, repairsBefore, "scenario: the rest of the catch-up and the answer must wait for the window to be confirmed"),
            () -> assertEquals(expected, writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX), "the repair stanzas that were not yet written are dropped, and the live stanzas that waited behind them are written in the order in which the room sent them, without waiting for the window to be confirmed"),
            () -> assertEquals(0, transmit.backlog().queued(), "nothing stays queued"),
            () -> assertEquals(0, transmit.backlog().repairs(), "no repair stanza is counted as queued"));
    }

    @Test
    @Tag("fmuc-R82")
    public void discardingTheRepairsOfOneRoomPairLeavesThoseOfOthersQueued() {
        // Arrange: the repairs of two room pairs wait, the first with its first window written.
        submitRepair(ROOM_A, PEER_A, "a", WINDOW + 2, Traffic.CATCH_UP);
        submitRepair(ROOM_B, PEER_B, "b", 3, Traffic.JOIN_ANSWER);
        transmit.submit(message(ROOM_B, PEER_B, "b-live"), Traffic.LIVE);
        transmit.drain();

        // Act
        transmit.discardRepairs(ROOM_A, PEER_A);
        final FMUCPeerTransmit.Backlog afterDiscarding = transmit.backlog();
        answerLastWindowProbe();
        transmit.drain();

        // Assert
        final List<String> expected = new ArrayList<>(ids("a", 1, WINDOW));
        expected.addAll(ids("b", 1, 3));
        expected.add("b-live");
        assertAll(
            () -> assertEquals(4, afterDiscarding.queued(), "the repair of the other room pair, and the live stanza behind it, stay queued"),
            () -> assertEquals(3, afterDiscarding.repairs(), "the repair stanzas of the other room pair are still counted"),
            () -> assertEquals(expected, writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX), "the repair of the other room pair is written once the window is confirmed, with its live stanza after it"));
    }

    @Test
    @Tag("fmuc-R82")
    public void repairThatStartsAfterADiscardIsWrittenAfterRepairsThatStartedBeforeIt() {
        // Arrange: a window of a third room is outstanding, and the repairs of two room pairs wait behind the rest of it, room A's first.
        submitRepair(new JID("cove@" + ROOM.getDomain()), new JID("cove@" + PEER_DOMAIN), "first", WINDOW + 1, Traffic.CATCH_UP);
        transmit.drain();
        submitRepair(ROOM_A, PEER_A, "a", 2, Traffic.CATCH_UP);
        submitRepair(ROOM_B, PEER_B, "b", 2, Traffic.JOIN_ANSWER);

        // Act: room A's repair is discarded, and a new one of room A starts, before anything more is written.
        transmit.discardRepairs(ROOM_A, PEER_A);
        submitRepair(ROOM_A, PEER_A, "again", 2, Traffic.JOIN_ANSWER);
        answerLastWindowProbe();
        transmit.drain();
        answerLastWindowProbe();
        transmit.drain();

        // Assert
        final List<String> expected = new ArrayList<>(ids("first", 1, WINDOW + 1));
        expected.addAll(ids("b", 1, 2));
        expected.addAll(ids("again", 1, 2));
        assertEquals(expected, writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX), "repairs are written in the order in which they started: room A's new repair started after room B's, whatever room A had queued before");
    }

    @Test
    @Tag("fmuc-R82")
    public void discardingRepairsOfARoomPairThatHasNoneChangesNothing() {
        // Arrange
        submitRepair(ROOM_B, PEER_B, "b", WINDOW + 2, Traffic.CATCH_UP);
        transmit.drain();
        final FMUCPeerTransmit.Backlog before = transmit.backlog();

        // Act
        transmit.discardRepairs(ROOM_A, PEER_A);

        // Assert
        assertEquals(before, transmit.backlog(), "discarding the repairs of a room pair that has none must leave the backlog as it was");
    }

    @Test
    public void senderTakesAWindowProbeAnswerOnlyFromThePeerServer() {
        // Arrange: a sender with a catch-up whose first window waits for its probe to be answered.
        final FMUCTransmitter sender = new FMUCTransmitter(outbox, clock, FMUCSettings::defaults, Runnable::run, WINDOW, 1000);
        for (int i = 1; i <= WINDOW + 3; i++) {
            sender.submit(message(ROOM_A, PEER_A, "a-" + i), Traffic.CATCH_UP);
        }
        final List<Packet> probes = windowProbes();
        final IQ fromAUser = IQ.createResultIQ((IQ) probes.get(probes.size() - 1));
        fromAUser.setFrom(new JID("mallory", PEER_DOMAIN, "res"));

        // Act
        final boolean taken = sender.confirm(fromAUser);

        // Assert
        assertFalse(taken, "an answer to a window probe from a user of the peer server, not the server, is not taken as one");
    }

    @Test
    @Tag("fmuc-R82")
    public void senderDiscardsTheRepairsOfARoomPairAtItsPeerServerOnly() {
        // Arrange: a sender with a window of four, with a catch-up to a room of the peer server that waits for its window.
        final FMUCTransmitter sender = new FMUCTransmitter(outbox, clock, FMUCSettings::defaults, Runnable::run, WINDOW, 1000);
        for (int i = 1; i <= WINDOW + 3; i++) {
            sender.submit(message(ROOM_A, PEER_A, "a-" + i), Traffic.CATCH_UP);
        }
        final int repairsBefore = sender.backlog(PEER_DOMAIN).repairs();

        // Act
        sender.discardRepairs(ROOM_A, new JID("anchor@chat.west.example"));
        final int repairsAfterDiscardingForAnotherServer = sender.backlog(PEER_DOMAIN).repairs();
        sender.discardRepairs(ROOM_A, PEER_A);

        // Assert
        assertAll(
            () -> assertEquals(3, repairsBefore, "scenario: the rest of the catch-up must wait for the window to be confirmed"),
            () -> assertEquals(3, repairsAfterDiscardingForAnotherServer, "discarding for a peer room on another server must leave these repairs queued"),
            () -> assertEquals(0, sender.backlog(PEER_DOMAIN).repairs(), "the repairs of the room pair are discarded"));
    }

    @Test
    @Tag("fmuc-R82")
    public void fullQueueIsReportedToTheSupervisor() {
        // Arrange: a scheduler that holds ten stanzas, with a repair that waits for its window to be confirmed.
        final FMUCPeerTransmit small = new FMUCPeerTransmit(PEER_DOMAIN, outbox, clock, FMUCSettings::defaults, WINDOW, 10);
        for (int i = 1; i <= WINDOW + 10; i++) {
            small.submit(message(ROOM_A, PEER_A, "repair-" + i), Traffic.JOIN_ANSWER);
            small.drain();
        }
        final FMUCPeerTransmit.Backlog atTheBound = small.backlog();

        // Act
        final boolean taken = small.submit(message(ROOM_A, PEER_A, "one-too-many"), Traffic.LIVE);
        final FMUCPeerTransmit.Backlog afterTheRefusal = small.backlog();

        // Assert
        assertAll(
            () -> assertEquals(10, atTheBound.queued(), "the backlog view counts the stanzas that wait to be written"),
            () -> assertEquals(10, atTheBound.repairs(), "the backlog view counts the repair stanzas among them"),
            () -> assertEquals(10, atTheBound.bound(), "the backlog view states the bound"),
            () -> assertTrue(atTheBound.isFull(), "the backlog view says that the bound is reached"),
            () -> assertTrue(atTheBound.awaitingConfirmation(), "the backlog view says that a window awaits the peer's confirmation"),
            () -> assertFalse(taken, "a stanza beyond the bound is not taken"),
            () -> assertEquals(10, afterTheRefusal.queued(), "the queue never holds more than its bound"),
            () -> assertEquals(1, afterTheRefusal.refused(), "the backlog view counts the stanzas that were refused"),
            () -> assertFalse(outbox.sent.stream().anyMatch(stanza -> "one-too-many".equals(stanza.getID())), "the refused stanza is not written"));
    }

    @Test
    public void backlogOfAnIdleSchedulerIsEmpty() {
        // Act
        final FMUCPeerTransmit.Backlog backlog = transmit.backlog();

        // Assert
        assertAll(
            () -> assertEquals(0, backlog.queued(), "nothing waits"),
            () -> assertFalse(backlog.isFull(), "the bound is not reached"),
            () -> assertFalse(backlog.awaitingConfirmation(), "no window awaits confirmation"),
            () -> assertTrue(transmit.isIdle(), "a scheduler with nothing to write and nothing to wait for is idle"));
    }

    @Test
    @Tag("fmuc-R82")
    public void nextWindowIsReleasedWhenThePeerNeverAnswersTheProbe() {
        // Arrange
        submitRepair(ROOM_A, PEER_A, "repair", WINDOW * 2 + 1, Traffic.JOIN_ANSWER);
        transmit.drain();
        final int writtenAtFirst = writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX).size();
        final Duration timeout = FMUCSettings.defaults().probeTimeout();

        // Act: the peer never answers.
        clock.advance(timeout.minusSeconds(1));
        transmit.drain();
        final int writtenBeforeTheTimeout = writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX).size();
        final boolean wakesAtTheTimeout = START.plus(timeout).equals(transmit.wakeAt());
        clock.advance(Duration.ofSeconds(1));
        transmit.drain();

        // Assert
        final List<String> repairs = writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX);
        assertAll(
            () -> assertEquals(WINDOW, writtenAtFirst, "one window is written at once"),
            () -> assertEquals(WINDOW, writtenBeforeTheTimeout, "nothing more is written while the probe may still be answered"),
            () -> assertTrue(wakesAtTheTimeout, "the scheduler asks to be run again when the probe times out"),
            () -> assertEquals(ids("repair", 1, WINDOW * 2), repairs, "when the probe timeout has passed without an answer the next window is written, so that a peer that never answers slows a repair down but cannot stop it"),
            () -> assertEquals(3, windowProbes().size(), "the first window is followed by its probe and the repeat of that probe, and the second window by a probe of its own"));
    }

    @Test
    @Tag("fmuc-R82")
    public void windowProbeIsWrittenOnceMoreWhenItIsNotAnsweredWithinAThirdOfTheProbeTimeout() {
        // Arrange
        submitRepair(ROOM_A, PEER_A, "repair", WINDOW * 2, Traffic.JOIN_ANSWER);
        transmit.drain();
        final Duration repeatAfter = FMUCSettings.defaults().probeTimeout().dividedBy(3);
        final String first = windowProbes().get(0).getID();

        // Act: the peer has not answered.
        final boolean wakesForTheRepeat = START.plus(repeatAfter).equals(transmit.wakeAt());
        clock.advance(repeatAfter.minusSeconds(1));
        transmit.drain();
        final int probesBeforeTheRepeat = windowProbes().size();
        clock.advance(Duration.ofSeconds(1));
        transmit.drain();
        final List<Packet> probes = windowProbes();
        clock.advance(Duration.ofSeconds(5));
        transmit.drain();
        final int probesLater = windowProbes().size();

        // Assert
        assertAll(
            () -> assertTrue(wakesForTheRepeat, "the scheduler asks to be run again when a third of the probe timeout has passed, so that it can repeat the probe"),
            () -> assertEquals(1, probesBeforeTheRepeat, "the probe is not repeated earlier: " + written()),
            () -> assertEquals(2, probes.size(), "a window probe that is not answered within a third of the probe timeout is written once more, so that a lost last segment of the window is followed by later data on the connection, which TCP needs to see the loss without waiting for its retransmission timer: " + written()),
            () -> assertNotEquals(first, probes.get(1).getID(), "the repeat has an id of its own"),
            () -> assertEquals(WINDOW, writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX).size(), "no repair stanza is written with the repeat: the window still waits for an answer"),
            () -> assertEquals(2, probesLater, "the probe is repeated once only"));
    }

    @Test
    @Tag("fmuc-R82")
    public void answerToEitherTheWindowProbeOrItsRepeatReleasesTheNextWindow() {
        for (final int answered : new int[] {0, 1}) {
            // Arrange: the probe and its repeat are written.
            outbox.sent.clear();
            final FMUCPeerTransmit scheduler = new FMUCPeerTransmit(PEER_DOMAIN, outbox, clock, FMUCSettings::defaults, WINDOW, 1000);
            for (int i = 1; i <= WINDOW * 2; i++) {
                scheduler.submit(message(ROOM_A, PEER_A, "repair-" + i), Traffic.JOIN_ANSWER);
            }
            scheduler.drain();
            clock.advance(FMUCSettings.defaults().probeTimeout().dividedBy(3));
            scheduler.drain();
            final List<Packet> probes = windowProbes();
            assertEquals(2, probes.size(), "scenario: the probe must have been repeated: " + written());

            // Act
            final boolean confirmed = scheduler.confirm(probes.get(answered).getID());
            scheduler.drain();

            // Assert
            final int which = answered;
            assertAll(
                () -> assertTrue(confirmed, "an answer to " + (which == 0 ? "the probe" : "its repeat") + " confirms the window"),
                () -> assertEquals(WINDOW * 2, writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX).size(), "the next window is written once " + (which == 0 ? "the probe" : "its repeat") + " is answered: " + written()));
        }
    }

    @Test
    @Tag("fmuc-R82")
    public void windowProbeThatIsAnsweredInTimeIsNotRepeated() {
        // Arrange
        submitRepair(ROOM_A, PEER_A, "repair", WINDOW + 1, Traffic.JOIN_ANSWER);
        transmit.drain();

        // Act
        answerLastWindowProbe();
        clock.advance(FMUCSettings.defaults().probeTimeout());
        transmit.drain();

        // Assert
        assertEquals(1, windowProbes().size(), "a window probe that was answered is not written again: " + written());
    }

    @Test
    @Tag("fmuc-R82")
    public void answerToAnEarlierProbeDoesNotReleaseAWindow() {
        // Arrange: the first probe times out, and the second window and its probe are written.
        submitRepair(ROOM_A, PEER_A, "repair", WINDOW * 3, Traffic.JOIN_ANSWER);
        transmit.drain();
        final String firstProbe = windowProbes().get(0).getID();
        clock.advance(FMUCSettings.defaults().probeTimeout());
        transmit.drain();

        // Act
        final boolean confirmed = transmit.confirm(firstProbe);
        transmit.drain();

        // Assert
        assertAll(
            () -> assertFalse(confirmed, "an answer to a probe that is no longer outstanding confirms nothing"),
            () -> assertEquals(WINDOW * 2, writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX).size(), "the third window still waits for the second probe"));
    }

    @Test
    public void probeOfARoomFollowsThatRoomsRepairAndIsNotHeldBehindAnotherRooms() {
        // Arrange: room A's repair waits for its window to be confirmed.
        submitRepair(ROOM_A, PEER_A, "repair", WINDOW + 2, Traffic.CATCH_UP);
        transmit.drain();
        final int before = outbox.sent.size();

        // Act: room A and room B each probe their peer room.
        transmit.submit(FMUCStanzas.probe(ROOM_A, PEER_A, FMUCStanzas.PROBE_ID_PREFIX + "a"), Traffic.LIVE);
        transmit.submit(FMUCStanzas.probe(ROOM_B, PEER_B, FMUCStanzas.PROBE_ID_PREFIX + "b"), Traffic.LIVE);
        transmit.drain();
        final List<String> whileTheWindowIsUnconfirmed = new ArrayList<>(written().subList(before, written().size()));
        answerLastWindowProbe();
        transmit.drain();

        // Assert
        final List<String> written = writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX);
        assertAll(
            () -> assertEquals(List.of(FMUCStanzas.PROBE_ID_PREFIX + "b"), whileTheWindowIsUnconfirmed, "the probe of a room without a repair is written at once, whatever repair of another room waits"),
            () -> assertEquals(FMUCStanzas.PROBE_ID_PREFIX + "a", written.get(written.size() - 1), "the probe of a room is written after the repair that the room sent before it, so that its answer confirms the repair and the peer has the presences of a catch-up before the probe: " + written),
            () -> assertEquals("repair-" + (WINDOW + 2), written.get(written.size() - 2), "the repair is complete before the probe: " + written));
    }

    @Test
    @Tag("fmuc-R82")
    public void windowProbeIsAPingFromTheServiceToThePeerService() {
        // Arrange
        submitRepair(ROOM_A, PEER_A, "repair", WINDOW + 1, Traffic.JOIN_ANSWER);

        // Act
        transmit.drain();

        // Assert
        final IQ probe = (IQ) windowProbes().get(0);
        assertAll(
            () -> assertEquals(IQ.Type.get, probe.getType(), "the probe is a request, which the peer must answer"),
            () -> assertEquals("urn:xmpp:ping", probe.getChildElement().getNamespaceURI(), "the probe is a ping (XEP-0199)"),
            () -> assertEquals(new JID(ROOM.getDomain()), probe.getFrom(), "the probe comes from the service of the rooms, not from a room, so that the answer changes no room"),
            () -> assertEquals(new JID(PEER_DOMAIN), probe.getTo(), "the probe is addressed to the peer's service, not to a room, so that it changes no room there"));
    }

    @Test
    @Tag("fmuc-R82")
    public void abandoningRepairsKeepsLiveTrafficInOrder() {
        // Arrange
        submitRepair(ROOM_A, PEER_A, "repair", WINDOW * 3, Traffic.JOIN_ANSWER);
        transmit.submit(message(ROOM_A, PEER_A, "leave"), Traffic.LIVE);
        transmit.submit(message(ROOM_A, PEER_A, "end-notice"), Traffic.LIVE);
        transmit.drain();

        // Act: the service stops.
        transmit.abandonRepairs();
        transmit.drain();

        // Assert
        final List<String> written = writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX);
        final List<String> expected = new ArrayList<>(ids("repair", 1, WINDOW));
        expected.addAll(List.of("leave", "end-notice"));
        assertAll(
            () -> assertEquals(expected, written, "the unsent repair is dropped, and the live stanzas that waited behind it are written in their order"),
            () -> assertTrue(transmit.isIdle(), "nothing is left to write or to wait for"));
    }

    // --- The sender of a service ------------------------------------------------------------------------------------

    @Test
    public void stanzaIsNeverWrittenOnTheThreadThatSubmitsIt() throws Exception {
        // Arrange
        final List<Thread> wroteOn = new CopyOnWriteArrayList<>();
        final CountDownLatch done = new CountDownLatch(1);
        final FMUCTransmitter transmitter = new FMUCTransmitter("conference", stanza -> {
            wroteOn.add(Thread.currentThread());
            done.countDown();
        }, clock, FMUCSettings::defaults);

        try {
            // Act
            transmitter.submit(message(ROOM_A, PEER_A, "live"), Traffic.LIVE);

            // Assert
            assertTrue(done.await(5, TimeUnit.SECONDS), "the stanza must be written");
            assertNotEquals(Thread.currentThread(), wroteOn.get(0), "a stanza must never be written on the thread that submits it, which holds a room's lock");
            assertTrue(wroteOn.get(0).getName().startsWith(FMUCTransmitter.THREAD_NAME_PREFIX + "conference"), "the thread that writes is named after the service: " + wroteOn.get(0).getName());
        } finally {
            transmitter.shutdown();
        }
    }

    @Test
    public void stanzasOfAllRoomsAreWrittenOneAtATimeInTheOrderSubmitted() throws Exception {
        // Arrange
        final List<String> order = new CopyOnWriteArrayList<>();
        final CountDownLatch done = new CountDownLatch(20);
        final FMUCTransmitter transmitter = new FMUCTransmitter("conference", stanza -> {
            order.add(stanza.getID());
            done.countDown();
        }, clock, FMUCSettings::defaults);

        try {
            // Act
            for (int i = 1; i <= 20; i++) {
                transmitter.submit(message(i % 2 == 0 ? ROOM_A : ROOM_B, i % 2 == 0 ? PEER_A : PEER_B, "live-" + i), Traffic.LIVE);
            }

            // Assert
            assertTrue(done.await(5, TimeUnit.SECONDS), "every stanza must be written");
            assertEquals(ids("live", 1, 20), order, "live stanzas to one peer server are written one at a time, in the order submitted");
        } finally {
            transmitter.shutdown();
        }
    }

    @Test
    public void shutdownWritesWhatWasSubmittedAndNothingMoreUntilTheSenderIsStartedAgain() throws Exception {
        // Arrange
        final List<String> order = new CopyOnWriteArrayList<>();
        final CountDownLatch second = new CountDownLatch(1);
        final FMUCTransmitter transmitter = new FMUCTransmitter("stopped-sender", stanza -> {
            order.add(stanza.getID());
            if ("second".equals(stanza.getID())) {
                second.countDown();
            }
        }, clock, FMUCSettings::defaults);

        try {
            transmitter.submit(message(ROOM_A, PEER_A, "first"), Traffic.LIVE);

            // Act: the sender shuts down, a room hands over one more stanza, and then the sender is started again.
            transmitter.shutdown();
            final List<String> writtenByTheShutdown = new ArrayList<>(order);
            final boolean taken = transmitter.submit(message(ROOM_A, PEER_A, "second"), Traffic.LIVE);
            final boolean writtenWhileShutDown = second.await(500, TimeUnit.MILLISECONDS);
            final List<String> threadsWhileShutDown = Thread.getAllStackTraces().keySet().stream()
                .filter(Thread::isAlive).map(Thread::getName)
                .filter(name -> name.startsWith(FMUCTransmitter.THREAD_NAME_PREFIX + "stopped-sender")).collect(Collectors.toList());
            final int waitingWhileShutDown = transmitter.backlog(PEER_DOMAIN).queued();
            transmitter.start();

            // Assert
            final boolean secondWritten = second.await(5, TimeUnit.SECONDS);
            assertAll(
                () -> assertEquals(List.of("first"), writtenByTheShutdown, "a shutdown waits for the stanzas that were already submitted to be written"),
                () -> assertTrue(taken, "a stanza submitted after a shutdown is taken"),
                () -> assertFalse(writtenWhileShutDown, "a stanza submitted after a shutdown is not written while the sender is shut down"),
                () -> assertEquals(List.of(), threadsWhileShutDown, "a stanza submitted after a shutdown starts no thread"),
                () -> assertEquals(1, waitingWhileShutDown, "it waits"),
                () -> assertTrue(secondWritten, "it is written once the sender is started again"));
        } finally {
            transmitter.shutdown();
        }
    }

    @Test
    public void shutdownDoesNotWaitForAWindowThatThePeerHasNotConfirmed() throws Exception {
        // Arrange: a repair of three windows, of which the peer confirms none.
        final List<String> order = new CopyOnWriteArrayList<>();
        final CountDownLatch firstWindow = new CountDownLatch(FMUCLimits.WINDOW_SIZE.property().getDefaultValue() + 1);
        final FMUCTransmitter transmitter = new FMUCTransmitter("conference", stanza -> {
            order.add(stanza.getID());
            firstWindow.countDown();
        }, clock, FMUCSettings::defaults);
        try {
            for (int i = 1; i <= FMUCLimits.WINDOW_SIZE.property().getDefaultValue() * 3; i++) {
                transmitter.submit(message(ROOM_A, PEER_A, "repair-" + i), Traffic.JOIN_ANSWER);
            }
            transmitter.submit(message(ROOM_A, PEER_A, "end-notice"), Traffic.LIVE);
            assertTrue(firstWindow.await(5, TimeUnit.SECONDS), "scenario: the first window and its probe must be written");

            // Act
            final long before = System.nanoTime();
            transmitter.shutdown();
            final Duration took = Duration.ofNanos(System.nanoTime() - before);

            // Assert
            assertAll(
                () -> assertEquals("end-notice", order.get(order.size() - 1), "the live stanza that waited behind the repair is written by the shutdown: " + order),
                () -> assertEquals(FMUCLimits.WINDOW_SIZE.property().getDefaultValue() + 2, order.size(), "the unsent windows of the repair are not written by the shutdown: " + order),
                () -> assertTrue(took.compareTo(Duration.ofSeconds(4)) < 0, "the shutdown does not wait for the peer: it took " + took),
                () -> assertEquals(0, transmitter.backlog(PEER_DOMAIN).queued(), "nothing stays queued"));
        } finally {
            transmitter.shutdown();
        }
    }

    @Test
    @Tag("fmuc-R82")
    public void answerToAWindowProbeReleasesTheNextWindowUnlessItSaysThatThePeerWasNotReached() {
        // Arrange
        final DeferringExecutor executor = new DeferringExecutor();
        final FMUCTransmitter transmitter = new FMUCTransmitter(outbox, clock, FMUCSettings::defaults, executor, WINDOW, 100);
        for (int i = 1; i <= WINDOW * 3; i++) {
            transmitter.submit(message(ROOM_A, PEER_A, "repair-" + i), Traffic.JOIN_ANSWER);
        }
        executor.runAll();
        final IQ firstProbe = (IQ) windowProbes().get(0);

        // Act: this server returns the probe because the peer cannot be reached; then the peer answers that it does
        // not support pings.
        final IQ bounced = IQ.createResultIQ(firstProbe);
        bounced.setError(PacketError.Condition.remote_server_not_found);
        final boolean bounceClaimed = transmitter.confirm(bounced);
        executor.runAll();
        final int afterTheBounce = writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX).size();
        final IQ unsupported = IQ.createResultIQ(firstProbe);
        unsupported.setError(PacketError.Condition.service_unavailable);
        final boolean answerClaimed = transmitter.confirm(unsupported);
        executor.runAll();
        final int afterTheAnswer = writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX).size();
        final boolean otherClaimed = transmitter.confirm(IQ.createResultIQ(FMUCStanzas.probe(PEER_A, ROOM_A, FMUCStanzas.PROBE_ID_PREFIX + "7")));
        final IQ secondProbe = (IQ) windowProbes().get(1);
        final IQ returnedHere = IQ.createResultIQ(secondProbe);
        returnedHere.setError(PacketError.Condition.service_unavailable);
        returnedHere.getElement().element("error").addAttribute(RequestingStreamManager.ERROR_GENERATED_BY_ATTRIBUTE, "local.example");
        final boolean returnedHereClaimed = transmitter.confirm(returnedHere);
        executor.runAll();
        final int afterTheReturn = writtenWithout(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX).size();

        // Assert
        assertAll(
            () -> assertTrue(bounceClaimed, "an answer to a window probe is always for the sender, whatever it says"),
            () -> assertEquals(WINDOW, afterTheBounce, "a probe that this server returned because the peer was not reached confirms nothing"),
            () -> assertTrue(answerClaimed, "an error from the peer is an answer to a window probe"),
            () -> assertEquals(WINDOW * 2, afterTheAnswer, "any answer from the peer, an error included, shows that the window arrived, and releases the next"),
            () -> assertFalse(otherClaimed, "an answer to anything else is not for the sender"),
            () -> assertTrue(returnedHereClaimed, "a probe that another server generated an error for is still an answer to a window probe"),
            () -> assertEquals(WINDOW * 2, afterTheReturn, "an error that names another server as its generator, such as one that Stream Management returned here, confirms nothing"));
    }

    @Test
    public void schedulerOfAPeerServerIsForgottenOnceItIsIdle() {
        // Arrange
        final DeferringExecutor executor = new DeferringExecutor();
        final FMUCTransmitter transmitter = new FMUCTransmitter(outbox, clock, FMUCSettings::defaults, executor, WINDOW, 100);

        // Act
        transmitter.submit(message(ROOM_A, PEER_A, "live"), Traffic.LIVE);
        final int whileQueued = transmitter.peerCount();
        executor.runAll();

        // Assert
        assertAll(
            () -> assertEquals(1, whileQueued, "a peer server has a scheduler while a stanza for it waits"),
            () -> assertEquals(List.of("live"), written(), "the stanza is written"),
            () -> assertEquals(0, transmitter.peerCount(), "nothing is kept for a peer server once nothing waits for it, so that stanzas to many servers leave nothing behind"));
    }

    // --- Rooms send through the sender ------------------------------------------------------------------------------

    private final FMUCFakeRoom room = new FMUCFakeRoom(ROOM, clock);
    private final DeferringExecutor executor = new DeferringExecutor();
    private final FMUCHandler handler = new FMUCHandler(room, outbox, clock, FMUCSettings::defaults, executor);

    private MUCOccupant addLocal(final FMUCFakeRoom to, final String nickname) {
        return to.addLocalOccupant(nickname, FMUCTestHarness.localUser(nickname), Role.participant, Affiliation.none,
            FMUCTestHarness.presence("<presence><x xmlns='" + FMUCTestHarness.MUC_USER_NS + "'><item affiliation='none' role='participant'/></x></presence>"));
    }

    /**
     * The room under test joins NORTH for its local user Ada, NORTH answers with its occupant Ben, and WEST joins the
     * room for its occupant Cy. Everything queued so far is sent and forgotten.
     */
    private void federateBothWays() {
        room.outboundPeer = NORTH;
        room.permittedNodes.add(WEST);
        handler.join(addLocal(room, "Ada"));
        final FMUCTestHarness feed = new FMUCTestHarness();
        handler.process(FMUCTestHarness.parse(feed.peerPresence(NORTH, "Ben", "ben@north.example/desk", "")));
        handler.process(FMUCTestHarness.parse(feed.joinSubject(NORTH, "", START.minusSeconds(60))));
        handler.process(FMUCTestHarness.parse(feed.joinRequest(WEST, "Cy", "cy@west.example/phone")));
        executor.runAll();
        outbox.sent.clear();
    }

    private List<JID> endNoticeRecipients() {
        return outbox.sent.stream().filter(FMUCTestHarness::isEndNotice).map(Packet::getTo)
            .sorted((a, b) -> a.toString().compareTo(b.toString())).collect(Collectors.toList());
    }

    @Test
    public void nothingIsSentByTheCallerAndWhatARoomSendsIsSentInOrder() {
        // Arrange
        room.outboundPeer = NORTH;
        final MUCOccupant ada = addLocal(room, "Ada");

        // Act
        handler.join(ada);
        handler.abortOutboundJoinProgress();
        final int sentByCaller = outbox.sent.size();
        executor.runAll();

        // Assert
        assertAll(
            () -> assertEquals(0, sentByCaller, "the handler must not send on the thread that called it, which holds the room's lock"),
            () -> assertEquals(2, outbox.sent.size(), "the join request and the end notice must be sent once the sender runs: " + FMUCTestHarness.describe(outbox.sent)),
            () -> assertTrue(isJoinRequest(outbox.sent.get(0)), "what was queued first must be sent first: " + FMUCTestHarness.describe(outbox.sent)),
            () -> assertTrue(isEndNotice(outbox.sent.get(1)), "what was queued last must be sent last: " + FMUCTestHarness.describe(outbox.sent)));
    }

    @Test
    public void oneRunOfTheSenderIsScheduledForManyStanzasAndANewOneOnceTheyWereSent() {
        // Arrange
        federateBothWays();

        // Act
        handler.stop();
        final int tasksForTheEnd = executor.tasks.size();
        final int sentBeforeTheRun = outbox.sent.size();
        executor.runAll();
        final int sentByTheFirstRun = outbox.sent.size();
        room.outboundPeer = NORTH;
        handler.applyConfigurationChanges();
        final int tasksForTheNextStanza = executor.tasks.size();

        // Assert
        assertAll(
            () -> assertEquals(0, sentBeforeTheRun, "nothing is sent before the sender runs"),
            () -> assertEquals(1, tasksForTheEnd, "the several leaves and end notices of the end must be sent by one scheduled run, not one task each"),
            () -> assertTrue(sentByTheFirstRun >= 3, "the one run must send everything that was queued: " + FMUCTestHarness.describe(outbox.sent)),
            () -> assertEquals(1, tasksForTheNextStanza, "a stanza queued after the queue was sent must schedule a new run"));
    }

    @Test
    public void leavesAndEndNoticesAreSentWhenTheRoomIsDestroyed() {
        // Arrange
        federateBothWays();

        // Act
        handler.stop();
        final int sentByCaller = outbox.sent.size();
        executor.runAll();

        // Assert
        final List<Packet> toNorth = outbox.sent.stream().filter(stanza -> NORTH.equals(stanza.getTo().asBareJID())).collect(Collectors.toList());
        assertAll(
            () -> assertEquals(0, sentByCaller, "nothing may be sent while the room that is being destroyed is locked"),
            () -> assertEquals(List.of(NORTH, WEST), endNoticeRecipients(), "the room that it joined and the room that joined it must each be sent an end notice: " + FMUCTestHarness.describe(outbox.sent)),
            () -> assertTrue(toNorth.size() >= 2 && toNorth.get(0) instanceof Presence && ((Presence) toNorth.get(0)).getType() == Presence.Type.unavailable,
                "the room that it joined must first be sent the leave of the local occupant: " + FMUCTestHarness.describe(toNorth)),
            () -> assertTrue(isEndNotice(toNorth.get(toNorth.size() - 1)), "the end notice to the room that it joined must come last: " + FMUCTestHarness.describe(toNorth)));
    }

    @Test
    public void leavesAndEndNoticesAreSentWhenFmucIsSwitchedOffForTheServer() {
        // Arrange
        federateBothWays();

        // Act
        FMUCTestHarness.setFmucEnabledForServer(false);
        handler.applyConfigurationChanges();
        final int sentByCaller = outbox.sent.size();
        executor.runAll();

        // Assert
        assertAll(
            () -> assertEquals(0, sentByCaller, "nothing may be sent while the room is locked"),
            () -> assertEquals(List.of(NORTH, WEST), endNoticeRecipients(), "switching FMUC off for the server must still send the end notices that were queued: " + FMUCTestHarness.describe(outbox.sent)),
            () -> assertTrue(outbox.sent.stream().anyMatch(stanza -> stanza instanceof Presence && ((Presence) stanza).getType() == Presence.Type.unavailable && "Ada".equals(stanza.getFrom().getResource())),
                "the leave of the local occupant must be sent to the room that it joined: " + FMUCTestHarness.describe(outbox.sent)));
    }

    @Test
    @Tag("fmuc-R82")
    public void joinAnswerOfARoomIsPacedAndASecondRequestOfThePeerRoomSupersedesIt() {
        // Arrange: a room with ten occupants, which WEST may join, on a sender that paces repairs in windows of four.
        final FMUCTransmitter transmitter = new FMUCTransmitter(outbox, clock, FMUCSettings::defaults, executor, WINDOW, 100);
        final FMUCFakeRoom busy = new FMUCFakeRoom(ROOM, clock);
        final FMUCHandler busyHandler = new FMUCHandler(busy, outbox, clock, FMUCSettings::defaults, transmitter);
        busy.permittedNodes.add(WEST);
        for (int i = 1; i <= 10; i++) {
            addLocal(busy, "Occupant" + i);
        }
        final FMUCTestHarness feed = new FMUCTestHarness();

        // Act: WEST asks to join; one window of the answer is written; WEST asks again.
        busyHandler.process(FMUCTestHarness.parse(feed.joinRequest(WEST, "Cy", "cy@west.example/phone")));
        executor.runAll();
        final List<Packet> afterTheFirstRequest = new ArrayList<>(outbox.sent);
        busyHandler.process(FMUCTestHarness.parse(feed.joinRequest(WEST, "Cy", "cy@west.example/phone")));
        executor.runAll();
        final IQ probe = (IQ) windowProbes().get(0);
        while (transmitter.backlog(WEST.getDomain()).queued() > 0) {
            final List<Packet> probes = windowProbes();
            assertTrue(transmitter.confirm(IQ.createResultIQ((IQ) probes.get(probes.size() - 1))), "scenario: the peer answers each window probe");
            executor.runAll();
        }

        // Assert: ten presences and the subject make an answer of eleven stanzas.
        final List<Packet> answerStanzas = outbox.sent.stream().filter(stanza -> !isWindowProbe(stanza)).collect(Collectors.toList());
        final long subjects = answerStanzas.stream().filter(stanza -> stanza instanceof Message).count();
        assertAll(
            () -> assertEquals(WINDOW + 1, afterTheFirstRequest.size(), "one window of the answer and its probe are written, and the rest waits for the peer: " + FMUCTestHarness.describe(afterTheFirstRequest)),
            () -> assertNotNull(probe.getTo(), "scenario: the probe is addressed"),
            () -> assertEquals(WEST.getDomain(), probe.getTo().getDomain(), "the probe goes to the server of the room that is answered"),
            () -> assertNull(probe.getTo().getNode(), "the probe is addressed to the peer's service"),
            () -> assertEquals(WINDOW + 11, answerStanzas.size(), "the second request drops the seven unsent stanzas of the first answer and is answered in full: " + FMUCTestHarness.describe(answerStanzas)),
            () -> assertEquals(1, subjects, "only the second answer is completed by its subject: " + FMUCTestHarness.describe(answerStanzas)),
            () -> assertTrue(answerStanzas.get(answerStanzas.size() - 1) instanceof Message, "the subject that completes the answer is written last: " + FMUCTestHarness.describe(answerStanzas)));
    }

    @Test
    @Tag("fmuc-R86")
    public void changedProbeTimeoutOfTheServiceAppliesToTheNextWindow() {
        // Arrange: the scheduler reads its probe timeout from the settings of a service, which has none of its own.
        final java.util.Map<String, String> properties = new java.util.concurrent.ConcurrentHashMap<>();
        final FMUCServiceSettings service = new FMUCServiceSettings(new FMUCServiceSettings.Store() {
            @Override
            public String get(final String name) {
                return properties.get(name);
            }

            @Override
            public void set(final String name, final String value) {
                properties.put(name, value);
            }

            @Override
            public void delete(final String name) {
                properties.remove(name);
            }

            @Override
            public java.util.Collection<String> names() {
                return List.copyOf(properties.keySet());
            }
        }, FMUCSettings::defaults);
        final FMUCPeerTransmit scheduler = new FMUCPeerTransmit(PEER_DOMAIN, outbox, clock, service::forPeer, WINDOW, 1000);
        for (int i = 1; i <= 3 * WINDOW; i++) {
            assertTrue(scheduler.submit(message(ROOM_A, PEER_A, "answer-" + i), Traffic.JOIN_ANSWER), "scenario: the stanza must be taken");
        }
        scheduler.drain();
        final java.time.Instant firstRepeat = scheduler.wakeAt();
        final List<Packet> probes = windowProbes();
        assertEquals(1, probes.size(), "scenario: the first window must be followed by a probe: " + written());

        // Act: the service's probe timeout changes while the first probe is outstanding.
        properties.put(FMUCServiceSettings.TIMING_PREFIX + FMUCServiceSettings.Timing.PROBE_TIMEOUT.getKey(), "90");
        assertTrue(scheduler.confirm(probes.get(0).getID()), "scenario: the answer must be to the outstanding probe");
        scheduler.drain();

        // Assert
        final java.time.Instant secondRepeat = scheduler.wakeAt();
        assertAll(
            () -> assertEquals(START.plus(FMUCSettings.defaults().probeTimeout().dividedBy(FMUCPeerTransmit.REPEAT_FRACTION)), firstRepeat, "scenario: the first probe is timed by the default probe timeout"),
            () -> assertEquals(START.plus(Duration.ofSeconds(90).dividedBy(FMUCPeerTransmit.REPEAT_FRACTION)), secondRepeat, "the probe that follows the next window must be timed by the changed probe timeout"));
    }

    @Test
    @Tag("fmuc-R82")
    public void schedulerWithAnUnansweredWindowProbeAndNothingToWriteAsksToBeRunWhenTheProbeTimesOut() {
        // Arrange: a window was written and its probe awaits its answer, and the rest of the repair is discarded.
        submitRepair(ROOM_A, PEER_A, "repair", WINDOW * 2, Traffic.JOIN_ANSWER);
        transmit.drain();
        final Duration timeout = FMUCSettings.defaults().probeTimeout();
        final Duration repeatAfter = timeout.dividedBy(FMUCPeerTransmit.REPEAT_FRACTION);
        assertEquals(WINDOW, transmit.discardRepairs(ROOM_A, PEER_A), "scenario: the rest of the repair is discarded");

        // Act: the time at which the probe would be repeated passes, with no repair left that waits for its answer.
        clock.advance(repeatAfter.plusSeconds(1));
        transmit.drain();
        final java.time.Instant wakeAfterTheRepeatTime = transmit.wakeAt();
        final boolean idleBeforeTheTimeout = transmit.isIdle();
        clock.advance(timeout);
        transmit.drain();

        // Assert
        assertAll(
            () -> assertEquals(1, windowProbes().size(), "scenario: the probe is not repeated, as nothing waits for its answer"),
            () -> assertFalse(idleBeforeTheTimeout, "scenario: the scheduler is kept until the probe times out"),
            () -> assertEquals(START.plus(timeout), wakeAfterTheRepeatTime, "the scheduler asks to be run when the probe times out, not at a time that has passed, so that it is forgotten then"),
            () -> assertTrue(transmit.isIdle(), "once the probe has timed out the scheduler can be forgotten"));
    }

    /**
     * A clock that a test moves while the thread of a sender reads it.
     */
    private static final class SharedClock extends java.time.Clock
    {
        private final java.util.concurrent.atomic.AtomicReference<java.time.Instant> now = new java.util.concurrent.atomic.AtomicReference<>(START);

        void set(final java.time.Instant instant) {
            now.set(instant);
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public java.time.Clock withZone(final java.time.ZoneId zone) {
            return this;
        }

        @Override
        public java.time.Instant instant() {
            return now.get();
        }
    }

    @Test
    @Tag("fmuc-R82")
    public void nextWindowIsWrittenWhenTheClockDidNotReachTheProbeTimeoutAtTheArrangedRun() throws Exception {
        // Arrange: a sender with a thread of its own and a short probe timeout. A window is written and its probe is
        // not answered. The clock does not move, as when it was set back, so the run that the sender arranged for the
        // time of the repeat, and any run after it, finds that time not yet reached.
        final SharedClock shared = new SharedClock();
        final FMUCSettings defaults = FMUCSettings.defaults();
        final FMUCSettings quick = new FMUCSettings(defaults.joinTimeout(), defaults.retryInitial(), defaults.retryMax(), defaults.confirmDelay(), defaults.probeInterval(), Duration.ofMillis(150), defaults.linkTimeout());
        final List<String> order = new CopyOnWriteArrayList<>();
        final CountDownLatch nextWindow = new CountDownLatch(1);
        final int window = FMUCLimits.WINDOW_SIZE.get();
        final FMUCTransmitter transmitter = new FMUCTransmitter("conference", stanza -> {
            order.add(stanza.getID());
            if (("repair-" + (window + 1)).equals(stanza.getID())) {
                nextWindow.countDown();
            }
        }, shared, () -> quick);

        try {
            for (int i = 1; i <= window + 1; i++) {
                transmitter.submit(message(ROOM_A, PEER_A, "repair-" + i), Traffic.JOIN_ANSWER);
            }
            final boolean writtenEarly = nextWindow.await(400, TimeUnit.MILLISECONDS);

            // Act: the clock passes the probe timeout only now, after the arranged run.
            shared.set(START.plus(Duration.ofSeconds(1)));

            // Assert
            assertFalse(writtenEarly, "scenario: the next window waits for the probe to be answered or to time out: " + order);
            assertTrue(nextWindow.await(5, TimeUnit.SECONDS), "a run that came before the clock reached the time it was arranged for is arranged again, so that the next window is written once the probe has timed out: " + order);
        } finally {
            transmitter.shutdown();
        }
    }

    @Test
    @Tag("fmuc-R82")
    public void peerServerWhoseQueueNeverEmptiesDoesNotKeepTheSenderFromAnotherPeerServer() {
        // Arrange: rooms keep sending to two peer servers, a new stanza to a server for each one written to it, so that
        // neither queue is found empty for a long time.
        final int each = 1000;
        final java.util.Map<String, Integer> submitted = new java.util.HashMap<>();
        final List<String> domains = new ArrayList<>();
        final FMUCTransmitter[] sender = new FMUCTransmitter[1];
        final FMUCOutbox feeding = stanza -> {
            final String domain = stanza.getTo().getDomain();
            domains.add(domain);
            final int count = submitted.merge(domain, 1, Integer::sum);
            if (count <= each) {
                sender[0].submit(message(ROOM_A, new JID("anchor@" + domain), "live-" + count), Traffic.LIVE);
            }
        };
        final DeferringExecutor executor = new DeferringExecutor();
        sender[0] = new FMUCTransmitter(feeding, clock, FMUCSettings::defaults, executor, WINDOW, 100);
        submitted.put(NORTH.getDomain(), 1);
        submitted.put(WEST.getDomain(), 1);
        sender[0].submit(message(ROOM_A, PEER_A, "live-0"), Traffic.LIVE);
        sender[0].submit(message(ROOM_A, new JID("anchor@" + WEST.getDomain()), "live-0"), Traffic.LIVE);

        // Act
        for (int i = 0; i < 10 * each && !executor.tasks.isEmpty(); i++) {
            executor.runAll();
        }

        // Assert
        final int firstToNorth = domains.indexOf(NORTH.getDomain());
        final int firstToWest = domains.indexOf(WEST.getDomain());
        assertAll(
            () -> assertEquals(2 * each, domains.size(), "scenario: everything is written in the end"),
            () -> assertTrue(Math.max(firstToNorth, firstToWest) <= FMUCTransmitter.BATCH, "the sender turns to the other peer server after a bounded number of stanzas, however many wait for the first: the first stanza to the second server was written after " + Math.max(firstToNorth, firstToWest) + " others"));
    }

    @Test
    @Tag("fmuc-R83")
    public void windowPingOfAServerWithoutAFederatedRoomIsNotRecordedAsProgress() {
        // Arrange: only NORTH's service has a room that a room of this service is federated with.
        final FMUCTransmitter sender = new FMUCTransmitter(outbox, clock, FMUCSettings::defaults, Runnable::run, WINDOW, 1000);
        sender.recordLinkProgressOnlyFor(domain -> PEER_DOMAIN.equals(domain));
        final IQ fromAStranger = windowPing("stranger.example");
        final IQ fromThePeer = windowPing(PEER_DOMAIN);
        final IQ answerOfAStranger = IQ.createResultIQ(windowPing("other.example"));
        answerOfAStranger.setFrom(new JID("other.example"));

        // Act
        final boolean strangerRecognised = sender.windowPingReceived(fromAStranger);
        sender.windowPingReceived(fromThePeer);
        sender.confirm(answerOfAStranger);

        // Assert
        assertAll(
            () -> assertTrue(strangerRecognised, "the ping is still recognised as a window ping, and is answered as any ping"),
            () -> assertNull(sender.linkProgress("stranger.example"), "nothing is remembered for a server that no room of the service is federated with, so that such servers cannot fill what is remembered"),
            () -> assertNull(sender.linkProgress("other.example"), "nor for a server that sends what looks like the answer to a window ping"),
            () -> assertEquals(START, sender.linkProgress(PEER_DOMAIN), "the ping of a peer server is progress on its link"));
    }

    private static IQ windowPing(final String fromDomain) {
        final IQ ping = new IQ(IQ.Type.get);
        ping.setID(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX + java.util.UUID.randomUUID());
        ping.setFrom(new JID(fromDomain));
        ping.setTo(new JID(ROOM.getDomain()));
        ping.setChildElement("ping", "urn:xmpp:ping");
        return ping;
    }
}
