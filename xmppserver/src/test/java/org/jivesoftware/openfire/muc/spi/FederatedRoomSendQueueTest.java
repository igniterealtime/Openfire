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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.isEndNotice;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.isJoinRequest;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@link FMUCHandler} sends nothing on the thread that called it, but queues what it sends, in order, and
 * has its executor send the queue; and that what a room sends when its federations end (the leaves and end notices of
 * the profile's rule R51) is sent like anything else when the room is destroyed and when FMUC is switched off for the
 * server.
 *
 * @author Matthew Vivian
 */
public class FederatedRoomSendQueueTest
{
    /**
     * An executor that runs nothing until it is told to, as a thread pool does once the caller has released the
     * room's lock.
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

    private final FMUCTestHarness.MutableClock clock = new FMUCTestHarness.MutableClock(START);
    private final FMUCFakeRoom room = new FMUCFakeRoom(ROOM, clock);
    private final FMUCTestHarness.RecordingOutbox outbox = new FMUCTestHarness.RecordingOutbox();
    private final DeferringExecutor executor = new DeferringExecutor();
    private final FMUCHandler handler = new FMUCHandler(room, outbox, clock, FMUCSettings::defaults, executor);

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

    /**
     * The room under test joins NORTH for its local user Ada, NORTH answers with its occupant Ben, and WEST joins the
     * room for its occupant Cy. Everything queued so far is sent and forgotten.
     */
    private void federateBothWays() {
        room.outboundPeer = NORTH;
        room.permittedNodes.add(WEST);
        final MUCOccupant ada = room.addLocalOccupant("Ada", FMUCTestHarness.localUser("Ada"), Role.participant, Affiliation.none,
            FMUCTestHarness.presence("<presence><x xmlns='" + FMUCTestHarness.MUC_USER_NS + "'><item affiliation='none' role='participant'/></x></presence>"));
        handler.join(ada);
        final FMUCTestHarness feed = new FMUCTestHarness();
        handler.process(FMUCTestHarness.parse(feed.peerPresence(NORTH, "Ben", "ben@north.example/desk", "")));
        handler.process(FMUCTestHarness.parse(feed.joinSubject(NORTH, "", START.minusSeconds(60))));
        handler.process(FMUCTestHarness.parse(feed.joinRequest(WEST, "Cy", "cy@west.example/phone")));
        executor.runAll();
        outbox.sent.clear();
    }

    private List<Packet> endNotices() {
        return outbox.sent.stream().filter(FMUCTestHarness::isEndNotice).collect(Collectors.toList());
    }

    private List<JID> endNoticeRecipients() {
        return endNotices().stream().map(Packet::getTo).sorted((a, b) -> a.toString().compareTo(b.toString())).collect(Collectors.toList());
    }

    @Test
    public void testNothingIsSentByTheCallerAndTheQueueIsSentInOrder() {
        // Arrange
        room.outboundPeer = NORTH;
        final MUCOccupant ada = room.addLocalOccupant("Ada", FMUCTestHarness.localUser("Ada"), Role.participant, Affiliation.none,
            FMUCTestHarness.presence("<presence><x xmlns='" + FMUCTestHarness.MUC_USER_NS + "'><item affiliation='none' role='participant'/></x></presence>"));

        // Act
        handler.join(ada);
        handler.abortOutboundJoinProgress();
        final int sentByCaller = outbox.sent.size();
        executor.runAll();

        // Assert
        assertAll(
            () -> assertEquals(0, sentByCaller, "the handler must not send on the thread that called it, which holds the room's lock"),
            () -> assertEquals(2, outbox.sent.size(), "the join request and the end notice must be sent once the executor runs: " + FMUCTestHarness.describe(outbox.sent)),
            () -> assertTrue(isJoinRequest(outbox.sent.get(0)), "what was queued first must be sent first: " + FMUCTestHarness.describe(outbox.sent)),
            () -> assertTrue(isEndNotice(outbox.sent.get(1)), "what was queued last must be sent last: " + FMUCTestHarness.describe(outbox.sent)));
    }

    @Test
    public void testOneFlushIsScheduledForManyStanzasAndANewOneOnceTheQueueWasSent() {
        // Arrange
        federateBothWays();

        // Act
        handler.stop();
        final int tasksForTheEnd = executor.tasks.size();
        final int stanzasQueued = outbox.sent.size();
        executor.runAll();
        final int sentByTheFirstFlush = outbox.sent.size();
        room.outboundPeer = NORTH;
        handler.applyConfigurationChanges();
        final int tasksForTheNextStanza = executor.tasks.size();

        // Assert
        assertAll(
            () -> assertEquals(0, stanzasQueued, "nothing is sent before the flush runs"),
            () -> assertEquals(1, tasksForTheEnd, "the several leaves and end notices of the end must be sent by one scheduled flush, not one task each"),
            () -> assertTrue(sentByTheFirstFlush >= 3, "the one flush must send everything that was queued: " + FMUCTestHarness.describe(outbox.sent)),
            () -> assertEquals(1, tasksForTheNextStanza, "a stanza queued after the queue was sent must schedule a new flush"));
    }

    @Test
    public void testLeavesAndEndNoticesAreSentWhenTheRoomIsDestroyed() {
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
    public void testLeavesAndEndNoticesAreSentWhenFmucIsSwitchedOffForTheServer() {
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
}
