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
import org.jivesoftware.openfire.muc.spi.FMUCPeerTransmit.Traffic;
import org.jivesoftware.util.JiveGlobals;
import org.jivesoftware.util.SystemProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.FMUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.MUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.NORTH;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.ROOM;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.START;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.WEST;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.localUser;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.refusal;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that each limit of federated group chat is a system property: that its default is the value the limit had
 * before it could be set, that a changed value takes effect without a restart, and that a value outside its bounds is
 * taken as the nearest bound.
 *
 * @author Matthew Vivian
 */
public class FMUCLimitsTest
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
        h.room.outboundPeer = NORTH;
        h.room.occupantsCanChangeSubject = true;
    }

    @AfterEach
    public void restoreDefaults() {
        Stream.concat(FMUCLimits.COUNTS.stream().map(FMUCLimits.Count::property), FMUCLimits.SPANS.stream().map(FMUCLimits.Span::property))
            .forEach(property -> JiveGlobals.deleteProperty(property.getKey()));
    }

    private static void set(final FMUCLimits.Count limit, final int value) {
        limit.property().setValue(value);
    }

    private static void set(final FMUCLimits.Span limit, final Duration value) {
        limit.property().setValue(value);
    }

    private FMUCFederation.Phase outboundPhase() {
        return h.handler.getOutboundFederation().getPhase();
    }

    // --- The properties -----------------------------------------------------------------------------------------------

    @Test
    public void defaultsAreTheChosenValues() {
        assertAll(
            () -> assertEquals(FMUCLimits.NO_LIMIT, FMUCLimits.OCCUPANTS_THROUGH_ONE_NODE.get(), "occupants through one node: no limit"),
            () -> assertEquals(1000, FMUCLimits.HISTORY_IN_ANSWER.get(), "history in an answer"),
            () -> assertEquals(100, FMUCLimits.HELD_DURING_JOIN.get(), "live stanzas held during a join"),
            () -> assertEquals(1000, FMUCLimits.REMEMBERED_MESSAGES.get(), "messages remembered"),
            () -> assertEquals(8, FMUCLimits.WINDOW_SIZE.get(), "window size"),
            () -> assertEquals(10_000, FMUCLimits.QUEUE_BOUND.get(), "queue bound"),
            () -> assertEquals(1000, FMUCLimits.SERVERS_REMEMBERED.get(), "servers remembered"),
            () -> assertEquals(Duration.ofMinutes(1), FMUCLimits.WARN_INTERVAL.get(), "interval between warnings"),
            () -> assertEquals(Duration.ofMinutes(1), FMUCLimits.MAX_CLOCK_AHEAD.get(), "clock ahead"));
    }

    @Test
    public void everyLimitIsADynamicFmucPropertyThatDescribesHowToSetNoLimit() {
        final List<String> problems = new ArrayList<>();
        for (final FMUCLimits.Count limit : FMUCLimits.COUNTS) {
            check(limit.property(), "0 means no limit", problems);
        }
        for (final FMUCLimits.Span limit : FMUCLimits.SPANS) {
            check(limit.property(), "A negative value means no limit", problems);
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    private static void check(final SystemProperty<?> property, final String noLimit, final List<String> problems) {
        if (!property.getKey().startsWith("xmpp.muc.room.fmuc.")) {
            problems.add(property.getKey() + " must be named as the other FMUC properties are");
        }
        if (!property.isDynamic()) {
            problems.add(property.getKey() + " must take effect without a restart");
        }
        final String description = property.getDescription();
        if (description == null || !description.contains(noLimit) || !description.contains("removes the protection") || !description.contains("a judgement")) {
            problems.add(property.getKey() + " must say how to set no limit, that no limit removes the protection, and that its default is a judgement: " + description);
        }
    }

    @Test
    public void zeroIsNoLimitOnANumberAndANegativeNumberIsTheDefault() {
        set(FMUCLimits.HELD_DURING_JOIN, 0);
        final int zero = FMUCLimits.HELD_DURING_JOIN.get();
        set(FMUCLimits.HELD_DURING_JOIN, -5);
        final int negative = FMUCLimits.HELD_DURING_JOIN.get();

        assertAll(
            () -> assertEquals(FMUCLimits.NO_LIMIT, zero, "0 means no limit, as for the maximum number of occupants of a room"),
            () -> assertEquals(100, negative, "a negative number is not taken: the default applies"));
    }

    @Test
    public void aNegativeDurationIsNoLimit() {
        set(FMUCLimits.MAX_CLOCK_AHEAD, Duration.ofSeconds(-1));
        final Duration negative = FMUCLimits.MAX_CLOCK_AHEAD.get();
        set(FMUCLimits.MAX_CLOCK_AHEAD, Duration.ofSeconds(Long.MAX_VALUE / 2));
        final Duration enormous = FMUCLimits.MAX_CLOCK_AHEAD.get();
        set(FMUCLimits.MAX_CLOCK_AHEAD, Duration.ZERO);
        final Duration zero = FMUCLimits.MAX_CLOCK_AHEAD.get();

        assertAll(
            () -> assertNull(negative, "a negative duration means no limit"),
            () -> assertNull(enormous, "a duration too long to add to the current time is no limit"),
            () -> assertEquals(Duration.ZERO, zero, "zero is a limit of zero"));
    }

    // --- Occupants (R79) --------------------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R79")
    public void aLowerOccupantLimitDropsAnnouncementsPastIt() {
        // Arrange
        set(FMUCLimits.OCCUPANTS_THROUGH_ONE_NODE, 3);
        h.acceptJoinFrom(WEST, "Cy");

        // Act
        for (int i = 0; i < 5; i++) {
            h.receive(h.peerPresence(WEST, "Guest" + i, "guest" + i + "@west.example/x", ""));
        }

        // Assert
        assertEquals(3, h.room.nicknamesThrough(WEST).size(), "a room admits no more occupants through one node than the setting allows: " + h.room.nicknamesThrough(WEST));
    }

    @Test
    @Tag("fmuc-R79")
    public void aLowerOccupantLimitFailsAJoinWhoseAnswerAnnouncesMore() {
        // Arrange
        set(FMUCLimits.OCCUPANTS_THROUGH_ONE_NODE, 3);
        h.localJoins("Ada");

        // Act
        for (int i = 0; i < 4; i++) {
            h.receive(h.peerPresence(NORTH, "Guest" + i, "guest" + i + "@north.example/x", ""));
        }

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.WAITING, outboundPhase(), "a pending answer with more presences than the setting allows is discarded"),
            () -> assertEquals(FMUCCause.tooManyOccupants(3), h.handler.getOutboundFederation().getLastCause(), "the reason names the limit in effect"));
    }

    @Test
    @Tag("fmuc-R79")
    public void noOccupantLimitAdmitsMoreThanTheDefault() {
        // Arrange
        set(FMUCLimits.OCCUPANTS_THROUGH_ONE_NODE, 0);
        h.localJoins("Ada");

        // Act: an answer, then announcements after it, both beyond the default.
        for (int i = 0; i < 1005; i++) {
            h.receive(h.peerPresence(NORTH, "Guest" + i, "guest" + i + "@north.example/x", ""));
        }
        h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));
        for (int i = 1005; i < 1010; i++) {
            h.receive(h.peerPresence(NORTH, "Guest" + i, "guest" + i + "@north.example/x", ""));
        }

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, outboundPhase(), "with no limit, an answer beyond the default completes the join"),
            () -> assertEquals(1010, h.room.nicknamesThrough(NORTH).size(), "with no limit, every announcement is admitted"));
    }

    // --- Held stanzas (R76, R79) ----------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R79")
    public void aLowerLimitOnHeldStanzasFailsAJoinThatHoldsMore() {
        // Arrange
        set(FMUCLimits.HELD_DURING_JOIN, 2);
        h.localJoins("Ada");
        h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));

        // Act
        h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-1", "live 1", UUID.randomUUID().toString()));
        h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-2", "live 2", UUID.randomUUID().toString()));
        final FMUCFederation.Phase atTheLimit = outboundPhase();
        h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-3", "live 3", UUID.randomUUID().toString()));

        // Assert
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.JOINING, atTheLimit, "as many held stanzas as the setting allows keep the join going"),
            () -> assertEquals(FMUCFederation.Phase.WAITING, outboundPhase(), "one more fails the join"));
    }

    @Test
    @Tag("fmuc-R79")
    public void noLimitOnHeldStanzasHoldsMoreThanTheDefault() {
        set(FMUCLimits.HELD_DURING_JOIN, 0);
        h.localJoins("Ada");
        h.receive(h.peerPresence(NORTH, "Ben", BEN, ""));

        for (int i = 0; i < 150; i++) {
            h.receive(h.peerMessage(NORTH, "Ben", BEN, "m-" + i, "live " + i, UUID.randomUUID().toString()));
        }
        h.receive(h.joinSubject(NORTH, "", START.minusSeconds(3600)));

        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, outboundPhase(), "with no limit, a join that held more than the default completes"),
            () -> assertEquals(150, h.room.given.size(), "every held message is delivered"));
    }

    // --- Messages remembered (R7, R28, R31, R79) --------------------------------------------------------------------

    @Test
    @Tag("fmuc-R7")
    public void aRoomThatKeepsAllHistoryAsksForAsManyMessagesAsTheSettingAllows() {
        set(FMUCLimits.HISTORY_IN_ANSWER, 40);
        h.room.historyLimit = Integer.MAX_VALUE;
        h.room.outboundPeer = NORTH;

        h.localJoins("Ada");

        final Element history = h.joinRequestsTo(NORTH).get(0).getChildElement("x", MUC_NS).element("history");
        assertEquals("40", history.attributeValue("maxstanzas"), "a room whose history keeps all messages asks for as many as the setting allows");
    }

    @Test
    @Tag("fmuc-R7")
    public void aRoomThatKeepsANumberAsksForThatNumberWhateverTheSetting() {
        set(FMUCLimits.HISTORY_IN_ANSWER, 40);
        h.room.historyLimit = 25;
        h.room.outboundPeer = NORTH;

        h.localJoins("Ada");

        final Element history = h.joinRequestsTo(NORTH).get(0).getChildElement("x", MUC_NS).element("history");
        assertEquals("25", history.attributeValue("maxstanzas"), "the room's own history number applies when the room keeps a number");
    }

    @Test
    @Tag("fmuc-R7")
    public void noHistoryLimitAsksForEverything() {
        set(FMUCLimits.HISTORY_IN_ANSWER, 0);
        h.room.historyLimit = Integer.MAX_VALUE;
        h.room.outboundPeer = NORTH;

        h.localJoins("Ada");

        final Element history = h.joinRequestsTo(NORTH).get(0).getChildElement("x", MUC_NS).element("history");
        assertEquals(String.valueOf(Integer.MAX_VALUE), history.attributeValue("maxstanzas"), "with no limit, a room that keeps everything asks for everything");
    }

    @Test
    @Tag("fmuc-R79")
    public void anAnswerMakesARoomThatKeepsAllHistoryHoldNoMoreThanTheSettingAllows() {
        // Arrange
        set(FMUCLimits.HISTORY_IN_ANSWER, 5);
        h.room.historyLimit = Integer.MAX_VALUE;
        h.room.outboundPeer = NORTH;
        h.localJoins("Ada");

        // Act
        for (int i = 0; i < 8; i++) {
            h.receive(h.peerHistory(NORTH, "Ben", BEN, "old-" + i, "history " + i, UUID.randomUUID().toString(), START.minusSeconds(7200 - i)));
        }
        h.receive(h.joinSubject(NORTH, "", START.minusSeconds(9000)));

        // Assert
        final List<String> given = h.room.given.stream().map(g -> g.message().getBody()).collect(Collectors.toList());
        assertAll(
            () -> assertEquals(FMUCFederation.Phase.FEDERATED, outboundPhase(), "history beyond the limit does not fail the join"),
            () -> assertEquals(List.of("history 3", "history 4", "history 5", "history 6", "history 7"), given, "the newest messages, as many as the setting allows, are kept"));
    }

    @Test
    @Tag("fmuc-R28")
    public void aLowerMemoryForgetsOlderMessages() {
        // Arrange
        set(FMUCLimits.REMEMBERED_MESSAGES, 3);
        h.room.historyLimit = 0;
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        final List<String> origins = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            origins.add(UUID.randomUUID().toString());
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-" + i, "message " + i, origins.get(i)));
        }
        h.forget();

        // Act
        h.receive(h.peerMessage(WEST, "Cy", cy, "m-1", "message 1", origins.get(1)));
        final boolean newestOfTheMemoryRecognised = h.room.given.isEmpty();
        h.receive(h.peerMessage(WEST, "Cy", cy, "m-0", "message 0", origins.get(0)));

        // Assert
        assertAll(
            () -> assertTrue(newestOfTheMemoryRecognised, "the oldest of the last 3 messages is still recognised: " + h.room.events),
            () -> assertEquals(1, h.room.given.size(), "a live message older than the memory that the setting allows is no longer recognised, and is delivered again: " + h.room.events));
    }

    @Test
    @Tag("fmuc-R28")
    public void aRoomRemembersAtLeastAsManyMessagesAsItsHistoryKeeps() {
        // Arrange: the setting is smaller than the room's history.
        set(FMUCLimits.REMEMBERED_MESSAGES, 2);
        h.room.historyLimit = 6;
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        final List<String> origins = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            origins.add(UUID.randomUUID().toString());
            h.receive(h.peerMessage(WEST, "Cy", cy, "m-" + i, "message " + i, origins.get(i)));
        }
        h.forget();

        // Act
        h.receive(h.peerMessage(WEST, "Cy", cy, "m-0", "message 0", origins.get(0)));

        // Assert
        assertTrue(h.room.given.isEmpty(), "a room remembers as many messages as its history keeps, when that is more than the setting: " + h.room.events);
    }

    @Test
    @Tag("fmuc-R31")
    public void aLowerMemoryForgetsOlderRelayedPrivateMessages() {
        // Arrange: Ada whispers to Ben, known through NORTH, three times; the room remembers two.
        set(FMUCLimits.REMEMBERED_MESSAGES, 2);
        final MUCOccupant ada = h.federateWithNorth(h.peerPresence(NORTH, "Ben", BEN, ""));
        final List<Message> sent = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            h.localWhispers(ada, h.room.occupant("Ben"), "Word " + i);
        }
        sent.addAll(h.messagesTo(NORTH).stream().filter(m -> m.getType() == Message.Type.chat).collect(Collectors.toList()));
        assertEquals(3, sent.size(), "scenario: three private messages must be sent to NORTH");
        h.forget();

        // Act: NORTH returns the oldest and the newest.
        h.receive(returned(sent.get(0)));
        final int afterOldest = reached(ada).size();
        h.receive(returned(sent.get(2)));

        // Assert
        assertAll(
            () -> assertEquals(0, afterOldest, "an error for a private message older than the room remembers reaches no one"),
            () -> assertEquals(1, reached(ada).size(), "an error for one the room remembers reaches its sender"));
    }

    private static String returned(final Message sent) {
        final String nickname = sent.getTo().getResource();
        return "<message type='error' id='" + sent.getID() + "' from='" + NORTH + "/" + nickname + "' to='" + ROOM + "/Ada'><body>" + sent.getBody() + "</body>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='" + localUser("Ada") + "'/><error type='cancel'><recipient-unavailable xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></message>";
    }

    private List<Packet> reached(final MUCOccupant occupant) {
        final List<Packet> reached = new ArrayList<>(h.room.entry(occupant).sentDirectly);
        h.room.privateDeliveries.stream().filter(delivery -> delivery.recipient() == occupant).forEach(delivery -> reached.add(delivery.message()));
        return reached;
    }

    // --- Times (R49, R62) ---------------------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R49")
    public void aLongerClockAheadAcceptsASubjectChangeThatTheDefaultRefuses() {
        set(FMUCLimits.MAX_CLOCK_AHEAD, Duration.ofMinutes(5));
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        h.forget();

        h.receive(h.peerSubject(WEST, "Cy", cy, "Dated two minutes ahead", h.now().plusSeconds(120)));

        assertEquals(1, h.room.appliedSubjects.size(), "a subject change dated within the setting is accepted: " + h.room.events);
    }

    @Test
    @Tag("fmuc-R49")
    public void noClockLimitAcceptsASubjectChangeDatedFarAhead() {
        set(FMUCLimits.MAX_CLOCK_AHEAD, Duration.ofSeconds(-1));
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        h.forget();

        h.receive(h.peerSubject(WEST, "Cy", cy, "Dated a year ahead", h.now().plus(Duration.ofDays(365))));

        assertEquals(1, h.room.appliedSubjects.size(), "with no limit, a subject change is accepted however far ahead it is dated: " + h.room.events);
    }

    @Test
    @Tag("fmuc-R28")
    public void noClockLimitStillLetsTheRoomForgetItsOldestRememberedMessage() {
        // Arrange
        set(FMUCLimits.MAX_CLOCK_AHEAD, Duration.ofSeconds(-1));
        final FMUCState state = new FMUCState();
        final Instant firstAccepted = h.now();
        state.rememberMessage(new FMUCState.Remembered(UUID.randomUUID().toString(), null, FMUCState.Source.UNKNOWN, null, null, firstAccepted), 1);

        // Act
        state.rememberMessage(new FMUCState.Remembered(UUID.randomUUID().toString(), null, FMUCState.Source.UNKNOWN, null, null, firstAccepted.plusSeconds(5)), 1);

        // Assert
        assertEquals(firstAccepted, state.getForgottenUntil(), "with no clock limit, a forgotten message is covered up to the time the room accepted it");
    }

    @Test
    @Tag("fmuc-R49")
    public void aShorterClockAheadRefusesASubjectChangeThatTheDefaultAccepts() {
        set(FMUCLimits.MAX_CLOCK_AHEAD, Duration.ofSeconds(10));
        final String cy = h.acceptJoinFrom(WEST, "Cy");
        h.forget();

        h.receive(h.peerSubject(WEST, "Cy", cy, "Dated thirty seconds ahead", h.now().plusSeconds(30)));

        assertTrue(h.room.appliedSubjects.isEmpty(), "a subject change dated beyond the setting is refused: " + h.room.events);
    }

    // --- Text and logging (R72) -------------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R13")
    public void theTextOfARefusalIsKeptInFullWithoutLineBreaks() {
        final String reason = "No federation here.\nForged log line. " + "x".repeat(500);
        h.localJoins("Ada");

        h.receive(refusal(NORTH, reason));

        assertEquals(List.of(reason.replace('\n', ' ')), h.handler.getOutboundFederation().getLastCause().parameters(), "the reason a peer gave is kept in full, with its line breaks replaced");
    }

    @Test
    @Tag("fmuc-R72")
    public void theDropLogFollowsItsSettings() {
        // Arrange
        set(FMUCLimits.SERVERS_REMEMBERED, 10);
        set(FMUCLimits.WARN_INTERVAL, Duration.ofSeconds(5));
        final FMUCDropLog log = new FMUCDropLog();

        // Act
        for (int i = 0; i < 15; i++) {
            log.shouldWarn("domain" + i + ".example", START);
        }
        final int remembered = log.size();
        final boolean withinInterval = log.shouldWarn("domain14.example", START.plusSeconds(4));
        final boolean afterInterval = log.shouldWarn("domain14.example", START.plusSeconds(5));

        // Assert
        assertAll(
            () -> assertEquals(10, remembered, "no more domains are remembered than the setting allows"),
            () -> assertFalse(withinInterval, "nothing more is logged at WARN for a domain within the interval that the setting gives"),
            () -> assertTrue(afterInterval, "once that interval has passed, the next one is logged at WARN"));
    }

    @Test
    @Tag("fmuc-R72")
    public void loweringTheNumberOfServersRememberedShrinksTheDropLog() {
        final FMUCDropLog log = new FMUCDropLog();
        for (int i = 0; i < 20; i++) {
            log.shouldWarn("domain" + i + ".example", START);
        }

        set(FMUCLimits.SERVERS_REMEMBERED, 5);
        log.shouldWarn("another.example", START);

        assertEquals(5, log.size(), "a lowered setting takes effect at the next warning, not only for new servers");
    }

    // --- Sending (R82) ------------------------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R82")
    public void theSenderOfAServiceWritesAWindowOfTheSetSizeBeforeAProbe() throws Exception {
        // Arrange: a repair of several windows, of which the peer confirms none.
        set(FMUCLimits.WINDOW_SIZE, 3);
        final FMUCTestHarness.MutableClock clock = new FMUCTestHarness.MutableClock(START);
        final List<String> order = new CopyOnWriteArrayList<>();
        final CountDownLatch firstWindow = new CountDownLatch(4);
        final FMUCTransmitter transmitter = new FMUCTransmitter("conference", stanza -> {
            order.add(stanza.getID());
            firstWindow.countDown();
        }, clock, FMUCSettings::defaults);
        try {
            for (int i = 1; i <= 9; i++) {
                transmitter.submit(FMUCTestHarness.message("<message type='groupchat' id='repair-" + i + "' from='" + ROOM + "' to='" + NORTH + "'><body>repair</body></message>"), Traffic.JOIN_ANSWER);
            }
            assertTrue(firstWindow.await(5, TimeUnit.SECONDS), "scenario: the first window and its probe must be written");

            // Act
            transmitter.shutdown();

            // Assert
            assertAll(
                () -> assertEquals(List.of("repair-1", "repair-2", "repair-3"), order.subList(0, 3), "the first window holds as many repair stanzas as the setting gives: " + order),
                () -> assertTrue(order.get(3).startsWith(FMUCPeerTransmit.WINDOW_PROBE_ID_PREFIX), "a probe follows them: " + order),
                () -> assertEquals(4, order.size(), "nothing more is written until the probe is answered: " + order));
        } finally {
            transmitter.shutdown();
        }
    }

    @Test
    @Tag("fmuc-R82")
    public void theSenderOfAServiceFollowsAChangedQueueBound() {
        final FMUCTransmitter transmitter = new FMUCTransmitter("conference", stanza -> {}, new FMUCTestHarness.MutableClock(START), FMUCSettings::defaults);
        try {
            final int before = transmitter.backlog(NORTH.getDomain()).bound();
            set(FMUCLimits.QUEUE_BOUND, 50);
            final int after = transmitter.backlog(NORTH.getDomain()).bound();

            assertAll(
                () -> assertEquals(10_000, before, "the default bound"),
                () -> assertEquals(50, after, "a changed bound takes effect for a sender that already exists"));
        } finally {
            transmitter.shutdown();
        }
    }

    // --- Presence extensions left out (R85) -------------------------------------------------------------------------

    private static FMUCServiceSettings service() {
        final Map<String, String> stored = new TreeMap<>();
        return new FMUCServiceSettings(new FMUCServiceSettings.Store() {
            @Override public String get(final String name) { return stored.get(name); }
            @Override public void set(final String name, final String value) { stored.put(name, value); }
            @Override public void delete(final String name) { stored.remove(name); }
            @Override public Collection<String> names() { return List.copyOf(stored.keySet()); }
        }, FMUCSettings::defaults);
    }

    @Test
    @Tag("fmuc-R85")
    public void theListOfPresenceExtensionsIsServerWide() {
        // Arrange
        final FMUCServiceSettings conference = service();
        final FMUCServiceSettings chat = service();

        try {
            // Act
            conference.setStrippedPresenceExtensions("http://jabber.org/protocol/caps, {vcard-temp:x:update}x");

            // Assert
            assertAll(
                () -> assertEquals("http://jabber.org/protocol/caps,{vcard-temp:x:update}x", chat.getStrippedPresenceExtensions(), "a list set on one service's page applies to every service"),
                () -> assertEquals(List.of("http://jabber.org/protocol/caps", "{vcard-temp:x:update}x"), JiveGlobals.getListProperty(FMUCStanzas.STRIPPED_PRESENCE_EXTENSIONS_PROPERTY, List.of()), "the list is a server-wide property, one value for each entry"));
        } finally {
            conference.setStrippedPresenceExtensions("");
        }
    }

    @Test
    @Tag("fmuc-R85")
    public void aListOfPresenceExtensionsHasNoLimitOnItsLength() {
        // Arrange: a list far longer than one stored value of the older form allowed.
        final List<String> entries = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            entries.add("urn:example:extension:" + i);
        }
        final FMUCServiceSettings service = service();

        try {
            // Act
            service.setStrippedPresenceExtensions(String.join(",", entries));

            // Assert
            assertEquals(String.join(",", entries), service.getStrippedPresenceExtensions(), "every entry of a long list is kept");
        } finally {
            service.setStrippedPresenceExtensions("");
        }
    }

    @Test
    @Tag("fmuc-R85")
    public void anEmptyListRemovesTheProperty() {
        final FMUCServiceSettings service = service();
        service.setStrippedPresenceExtensions("http://jabber.org/protocol/caps");

        service.setStrippedPresenceExtensions("");

        assertEquals("", service.getStrippedPresenceExtensions(), "an empty list leaves nothing out");
    }
}
