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

import org.jivesoftware.openfire.muc.spi.FMUCFederation.Action;
import org.jivesoftware.openfire.muc.spi.FMUCFederation.Link;
import org.jivesoftware.openfire.muc.spi.FMUCFederation.Phase;
import org.jivesoftware.openfire.muc.spi.FMUCFederation.Role;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests of {@link FMUCFederation}: the state of one link between two rooms, as the state tables of the FMUC
 * profile describe it (doc/plans/2026-11-28-fmuc-federated-muc-rework.md, "The model"), and the deadlines of its
 * rules, with a clock that the test moves.
 *
 * A federation sends nothing itself: it is told the time and returns what must be done. Where a test lets time pass,
 * it calls tick once for every second, as the ticker of the service does, and does what the handler does with two of
 * the returned actions: a new join request is recorded when a retry is due, and a failed join is recorded when a join
 * timed out.
 *
 * Each test is tagged with the rule that it proves ("fmuc-R14") and with any other rule that it cannot pass without.
 *
 * @author Matthew Vivian
 */
public class FMUCFederationTest
{
    private static final JID PEER = new JID("orchard@rooms.north.example");
    private static final Instant T0 = Instant.parse("2026-11-28T10:00:00Z");

    /**
     * The defaults of the profile: join timeout 30 s, retry 5 s to 1 min, confirmation delay 5 s, probe interval 5 min,
     * probe timeout 30 s, link timeout 10 s. Tests read the durations from here rather than repeat
     * them, so that each states its rule in terms of the setting.
     */
    private static final FMUCSettings S = FMUCSettings.defaults();

    private Instant now = T0;

    /**
     * An action, with the time of the tick that returned it.
     */
    private record Timed(Instant at, Action action) {}

    /**
     * Lets time pass, a second at a time, calling tick after each second and reacting as the handler does to a retry
     * that is due and to a join that timed out.
     */
    private List<Timed> elapse(FMUCFederation federation, Duration duration, FMUCSettings settings) {
        final List<Timed> result = new ArrayList<>();
        final Instant end = now.plus(duration);
        while (now.isBefore(end)) {
            now = now.plusSeconds(1);
            for (final Action action : federation.tick(now, settings)) {
                result.add(new Timed(now, action));
                if (action instanceof FMUCFederation.RetryJoin) {
                    federation.joinRequested(now, settings);
                } else if (action instanceof FMUCFederation.JoinTimedOut && federation.getPhase() == Phase.JOINING) {
                    federation.joinFailed(FMUCCause.JOIN_TIMEOUT, now, settings);
                }
            }
        }
        return result;
    }

    private static <A extends Action> List<Timed> of(List<Timed> actions, Class<A> type) {
        return actions.stream().filter(timed -> type.isInstance(timed.action())).collect(Collectors.toList());
    }

    private static List<Action> actionsOf(List<Action> actions, Class<? extends Action> type) {
        return actions.stream().filter(type::isInstance).collect(Collectors.toList());
    }

    /**
     * A federation in the Federated phase, as the joining node (a request was sent and its answer completed) or as the
     * joined node.
     */
    private FMUCFederation federated(Role role, FMUCSettings settings) {
        final FMUCFederation federation = new FMUCFederation(PEER, role);
        if (role == Role.JOINING) {
            federation.joinRequested(now, settings);
        }
        federation.joinCompleted(now);
        federation.received(now, null);
        return federation;
    }

    private long secondsSinceStart(Instant instant) {
        return Duration.between(T0, instant).toSeconds();
    }

    // --- The joining side: join, refusal, retry ---------------------------------------------------------------------

    @Test
    @Tag("fmuc-R6")
    public void testNewFederationIsNotFederatedAndHasNoDeadlines() {
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINING);

        assertAll(
            () -> assertEquals(PEER, federation.getPeer(), "a federation must know its peer"),
            () -> assertEquals(Role.JOINING, federation.getRole(), "a federation must know the role of the local room"),
            () -> assertEquals(Phase.NOT_FEDERATED, federation.getPhase(), "a new federation is not federated"),
            () -> assertNull(federation.getNextAttempt(), "a new federation has no attempt scheduled"),
            () -> assertNull(federation.getLinkDeadline(), "a new federation has no link deadline"),
            () -> assertNull(federation.getLastConfirmed(), "a new federation was never confirmed"),
            () -> assertTrue(federation.tick(T0.plusSeconds(3600), S).isEmpty(), "a federation that is not federated has no deadline to act on: an empty room sends nothing"));
    }

    @Test
    @Tag("fmuc-R7")
    public void testSendingAJoinRequestMakesTheFederationJoining() {
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINING);

        federation.joinRequested(now, S);

        assertEquals(Phase.JOINING, federation.getPhase(), "once a join request is sent the federation is Joining");
    }

    @Test
    @Tag("fmuc-R13")
    public void testJoinTimesOutWhenNoCompleteAnswerArrivesWithinTheJoinTimeout() {
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINING);
        federation.joinRequested(now, S);

        final List<Timed> early = elapse(federation, S.joinTimeout().minusSeconds(2), S);
        final List<Timed> late = elapse(federation, Duration.ofSeconds(4), S);

        assertAll(
            () -> assertTrue(of(early, FMUCFederation.JoinTimedOut.class).isEmpty(), "a join must not time out before the join timeout has passed"),
            () -> assertEquals(1, of(late, FMUCFederation.JoinTimedOut.class).size(), "a join must time out, once, when the join timeout has passed without a complete answer"),
            () -> assertEquals(Phase.WAITING, federation.getPhase(), "after a join timed out the federation is Waiting"));
    }

    @Test
    @Tag("fmuc-R13")
    public void testFailedJoinMakesTheFederationWaitingAndRecordsTheCause() {
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINING);
        federation.joinRequested(now, S);

        federation.joinFailed(FMUCCause.refused("not permitted"), now.plusSeconds(1), S);

        assertAll(
            () -> assertEquals(Phase.WAITING, federation.getPhase(), "after a refusal the federation is Waiting"),
            () -> assertEquals(FMUCCause.refused("not permitted"), federation.getLastCause(), "the cause of the last change of state must be kept for the admin console"));
    }

    @Test
    @Tag("fmuc-R14")
    public void testRetryIsDueAfterTheInitialRetryInterval() {
        // Arrange
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINING);
        federation.joinRequested(now, S);
        federation.joinFailed(FMUCCause.REFUSED, now, S);
        final Instant failedAt = now;

        // Act
        final Instant scheduled = federation.getNextAttempt();
        final List<Timed> early = elapse(federation, S.retryInitial().minusSeconds(2), S);
        final List<Timed> late = elapse(federation, Duration.ofSeconds(4), S);

        // Assert
        assertAll(
            () -> assertEquals(failedAt.plus(S.retryInitial()), scheduled, "the next attempt must be scheduled one initial retry interval after the failure"),
            () -> assertTrue(of(early, FMUCFederation.RetryJoin.class).isEmpty(), "no retry may be due before the retry interval has passed"),
            () -> assertEquals(1, of(late, FMUCFederation.RetryJoin.class).size(), "exactly one retry must be due once the retry interval has passed"));
    }

    @Test
    @Tag("fmuc-R14")
    public void testRetryIntervalDoublesAfterEachFailureUpToTheMaximum() {
        // Arrange
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINING);
        final List<Long> intervals = new ArrayList<>();

        // Act
        for (int attempt = 0; attempt < 7; attempt++) {
            federation.joinRequested(now, S);
            now = now.plusSeconds(1);
            federation.joinFailed(FMUCCause.REFUSED, now, S);
            intervals.add(Duration.between(now, federation.getNextAttempt()).toSeconds());
            now = federation.getNextAttempt();
        }

        // Assert
        assertEquals(List.of(5L, 10L, 20L, 40L, 60L, 60L, 60L), intervals, "the retry interval must start at the initial interval, double after each failure and stop at the maximum");
    }

    @Test
    @Tag("fmuc-R14")
    public void testCompletedJoinResetsTheRetryInterval() {
        // Arrange
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINING);
        for (int attempt = 0; attempt < 3; attempt++) {
            federation.joinRequested(now, S);
            federation.joinFailed(FMUCCause.REFUSED, now, S);
            now = federation.getNextAttempt();
        }
        federation.joinRequested(now, S);
        federation.joinCompleted(now);

        // Act
        now = now.plusSeconds(60);
        federation.joinRequested(now, S);
        federation.joinFailed(FMUCCause.REFUSED, now, S);

        // Assert
        assertEquals(now.plus(S.retryInitial()), federation.getNextAttempt(), "after a completed join the next failure must be retried after the initial interval again");
    }

    @Test
    @Tag("fmuc-R14")
    public void testRetriesGoOnForAsLongAsTheFederationIsWaiting() {
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINING);
        federation.joinRequested(now, S);

        final List<Timed> actions = elapse(federation, Duration.ofMinutes(10), S);
        final List<Timed> probes = of(actions, FMUCFederation.SendProbe.class);
        final List<Timed> next = new ArrayList<>();
        for (int second = 0; second < 120 && next.isEmpty(); second++) {
            next.addAll(of(elapse(federation, Duration.ofSeconds(1), S), FMUCFederation.SendProbe.class));
        }
        assertEquals(1, next.size(), "scenario: a further probe must be sent within two minutes");

        assertAll(
            () -> assertTrue(probes.size() >= 5, "a join that is never answered must be retried again and again, with a probe of the silent link: in ten minutes, with a 30 s timeout and at most a minute between attempts, at least five times"),
            () -> assertTrue(of(actions, FMUCFederation.RetryJoin.class).isEmpty(), "no join request is due while nothing is heard from the peer"),
            () -> assertTrue(federation.probeAnswered(idOf(next.get(0)), now), "once a probe is answered the join request is due at once"));
    }

    private static String idOf(Timed probe) {
        return ((FMUCFederation.SendProbe) probe.action()).id();
    }

    @Test
    @Tag("fmuc-R10")
    public void testCompletedJoinMakesTheFederationFederatedAndConfirmed() {
        // Arrange
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINING);
        federation.joinRequested(now, S);
        now = now.plusSeconds(2);

        // Act
        final Instant before = federation.joinCompleted(now);

        // Assert
        assertAll(
            () -> assertNull(before, "a federation that was never confirmed must report no earlier time of confirmation"),
            () -> assertEquals(Phase.FEDERATED, federation.getPhase(), "a completed join makes the federation Federated"),
            () -> assertEquals(Link.CONFIRMED, federation.getLink(), "a completed join leaves nothing awaiting confirmation"),
            () -> assertNull(federation.getLastConfirmed(), "on the joining side a completed join must not set the time last confirmed: what the room sends back is sent after it, and only an answered probe shows that it arrived"),
            () -> assertNull(federation.getNextAttempt(), "a federated federation has no attempt scheduled"),
            () -> assertNull(federation.getLinkDeadline(), "a federated federation has no link deadline"));
    }

    @Test
    @Tag("fmuc-R13")
    public void testCompletedJoinDoesNotTimeOut() {
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINING);
        federation.joinRequested(now, S);
        federation.joinCompleted(now.plusSeconds(1));

        final List<Timed> actions = elapse(federation, S.joinTimeout().plusSeconds(10), S);

        assertAll(
            () -> assertTrue(of(actions, FMUCFederation.JoinTimedOut.class).isEmpty(), "a join that completed must not time out afterwards"),
            () -> assertEquals(Phase.FEDERATED, federation.getPhase(), "the federation must stay Federated"));
    }

    @Test
    @Tag("fmuc-R63")
    public void testCompletedJoinOfTheJoiningSideLeavesTheTimeLastConfirmedAsItWas() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        final Instant probeSent = probeAfterAStanza(federation);
        federation.probeAnswered(pendingProbeId, now);
        now = now.plusSeconds(300);
        federation.failure(FMUCCause.PROBE_TIMEOUT, now, S);
        now = now.plusSeconds(5);
        federation.joinRequested(now, S);
        now = now.plusSeconds(1);

        // Act
        final Instant before = federation.joinCompleted(now);

        // Assert
        assertAll(
            () -> assertEquals(probeSent, before, "a completed join must return the time last confirmed as it stood before this join: what the joining node sends back is selected by it"),
            () -> assertEquals(probeSent, federation.getLastConfirmed(), "the join completing must not move the time last confirmed: a second failure before the catch-up is confirmed must send the same messages back again"));
    }

    @Test
    @Tag("fmuc-R63")
    public void testProbeAnsweredAfterACompletedJoinSetsTheTimeLastConfirmed() {
        // Arrange
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINING);
        federation.joinRequested(now, S);
        now = now.plusSeconds(2);
        federation.joinCompleted(now);
        federation.received(now, null);

        // Act: the catch-up is sent, and the probe that follows it is answered.
        final Instant probeSent = probeAfterAStanza(federation);
        now = now.plusSeconds(1);
        federation.probeAnswered(pendingProbeId, now);

        // Assert
        assertEquals(probeSent, federation.getLastConfirmed(), "the first probe answered after the join sets the time last confirmed to the time it was sent, which is after the catch-up");
    }

    @Test
    @Tag("fmuc-R54")
    public void testCompletedJoinOfTheJoinedSideSetsTheTimeLastConfirmed() {
        // Arrange
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINED);
        now = now.plusSeconds(2);

        // Act
        federation.joinCompleted(now);

        // Assert
        assertEquals(now, federation.getLastConfirmed(), "on the joined side the join request shows that the link works, as of its arrival");
    }

    @Test
    @Tag("fmuc-R63")
    public void testCompletedJoinReturnsTheTimeTheLastAnsweredProbeWasSent() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        federation.stanzaToSend(now);
        final List<Timed> probes = of(elapse(federation, S.confirmDelay().plusSeconds(2), S), FMUCFederation.SendProbe.class);
        assertEquals(1, probes.size(), "scenario: a probe must follow the stanza");
        final Instant probeSent = probes.get(0).at();
        now = now.plusSeconds(1);
        federation.probeAnswered(((FMUCFederation.SendProbe) probes.get(0).action()).id(), now);
        now = now.plusSeconds(100);
        federation.failure(FMUCCause.returnedWithError("message", "remote-server-not-found"), now, S);
        federation.joinRequested(now.plusSeconds(5), S);

        // Act
        final Instant before = federation.joinCompleted(now.plusSeconds(6));

        // Assert
        assertEquals(probeSent, before, "a completed join must return the time at which the last answered probe was sent");
    }

    // --- Sending ----------------------------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R12")
    public void testStanzaIsSentWhileFederated() {
        final FMUCFederation federation = federated(Role.JOINING, S);

        final List<Action> actions = federation.stanzaToSend(now);

        final List<Action> sends = actionsOf(actions, FMUCFederation.Send.class);
        assertEquals(1, sends.size(), "a stanza for a federated peer must be sent, once");
    }

    @Test
    @Tag("fmuc-R56")
    public void testNothingIsSentUnlessFederated() {
        // Arrange, Act
        final FMUCFederation fresh = new FMUCFederation(PEER, Role.JOINING);
        final FMUCFederation joining = new FMUCFederation(PEER, Role.JOINING);
        joining.joinRequested(now, S);
        final FMUCFederation waiting = new FMUCFederation(PEER, Role.JOINING);
        waiting.joinRequested(now, S);
        waiting.joinFailed(FMUCCause.REFUSED, now, S);
        final FMUCFederation interruptedJoining = federated(Role.JOINING, S);
        interruptedJoining.failure(FMUCCause.returnedWithError("message", "remote-server-not-found"), now, S);
        final FMUCFederation interruptedJoined = federated(Role.JOINED, S);
        interruptedJoined.failure(FMUCCause.returnedWithError("message", "remote-server-not-found"), now, S);

        // Assert
        assertAll(
            () -> assertTrue(fresh.stanzaToSend(now).isEmpty(), "nothing is sent to a peer with which there is no federation"),
            () -> assertTrue(joining.stanzaToSend(now).isEmpty(), "nothing but the join request is sent while a join is in progress"),
            () -> assertTrue(waiting.stanzaToSend(now).isEmpty(), "nothing is sent while waiting to retry"),
            () -> assertTrue(interruptedJoining.stanzaToSend(now).isEmpty(), "after a failure the joining node sends the peer nothing more"),
            () -> assertTrue(interruptedJoined.stanzaToSend(now).isEmpty(), "after a failure the joined node sends the peer nothing more"));
    }

    // --- Ending -----------------------------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R51")
    public void testEndingWithoutRetryLeavesNoFederationAndNoDeadline() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(30);

        // Act
        federation.ended(FMUCCause.SWITCHED_OFF, false, false, now, S);
        final List<Timed> later = elapse(federation, Duration.ofMinutes(10), S);

        // Assert
        assertAll(
            () -> assertEquals(Phase.NOT_FEDERATED, federation.getPhase(), "a federation that is ended without retry is Not federated"),
            () -> assertEquals(FMUCCause.SWITCHED_OFF, federation.getLastCause(), "the cause of the end must be kept"),
            () -> assertNull(federation.getNextAttempt(), "no attempt may be scheduled after an end without retry"),
            () -> assertNull(federation.getLinkDeadline(), "no link deadline may be set when the peer's occupants were removed"),
            () -> assertTrue(later.isEmpty(), "a federation that ended has no deadline left: no timer runs for it"),
            () -> assertTrue(federation.stanzaToSend(now).isEmpty(), "nothing is sent to a peer after the federation ended"));
    }

    @Test
    @Tag("fmuc-R51")
    public void testAdministratorsStopOfAJoiningNodeIsFollowedByARetry() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(30);
        final Instant stoppedAt = now;

        // Act
        federation.ended(FMUCCause.STOPPED_BY_ADMINISTRATOR, true, false, now, S);
        final List<Timed> later = elapse(federation, S.retryInitial().plusSeconds(2), S);

        // Assert
        assertAll(
            () -> assertNull(federation.getLinkDeadline(), "no link deadline may be set when the peer's occupants were removed"),
            () -> assertEquals(1, of(later, FMUCFederation.RetryJoin.class).size(), "a federation that an administrator stops may be re-established by the joining node's retry"),
            () -> assertTrue(secondsSinceStart(of(later, FMUCFederation.RetryJoin.class).get(0).at()) >= secondsSinceStart(stoppedAt) + S.retryInitial().toSeconds() - 1, "the retry must wait for the initial retry interval"));
    }

    @Test
    @Tag("fmuc-R52")
    public void testEndNoticeMakesAJoiningNodeWaitAndRetry() {
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(30);

        federation.ended(FMUCCause.ENDED_BY_JOINED_ROOM, true, false, now, S);

        assertAll(
            () -> assertEquals(Phase.WAITING, federation.getPhase(), "a joining node that receives an end notice while it has occupants is Waiting"),
            () -> assertEquals(now.plus(S.retryInitial()), federation.getNextAttempt(), "it must join again after the initial retry interval"),
            () -> assertTrue(federation.stanzaToSend(now).isEmpty(), "it must stop sending to the peer"));
    }

    @Test
    @Tag("fmuc-R57")
    public void testKeepingThePeersOccupantsSetsTheLinkDeadline() {
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(30);

        federation.ended(FMUCCause.ENDED_BY_JOINED_ROOM, true, true, now, S);

        assertEquals(now.plus(S.linkTimeout()), federation.getLinkDeadline(), "when the peer's occupants stay listed, they do so until the link timeout has passed since the end notice");
    }

    @Test
    @Tag("fmuc-R50")
    public void testJoinedNodeForgetsAFederationThatEnded() {
        final FMUCFederation federation = federated(Role.JOINED, S);

        federation.ended(FMUCCause.LAST_JOINING_OCCUPANT_LEFT, false, false, now.plusSeconds(10), S);

        assertAll(
            () -> assertEquals(Phase.NOT_FEDERATED, federation.getPhase(), "a joined node's federation that ended is Not federated"),
            () -> assertNull(federation.getNextAttempt(), "a joined node never schedules a join"));
    }

    // --- What was received ------------------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R62")
    public void testLatestTimestampReceivedIsKept() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        final Instant first = Instant.parse("2026-11-28T10:00:10.500Z");
        final Instant second = Instant.parse("2026-11-28T10:00:20.250Z");

        // Act
        federation.received(now.plusSeconds(11), first);
        federation.received(now.plusSeconds(21), second);
        federation.received(now.plusSeconds(22), first);
        federation.received(now.plusSeconds(23), null);

        // Assert
        assertAll(
            () -> assertEquals(second, federation.getLatestStamp(), "the latest timestamp received must be kept: an earlier one that arrives later, or a stanza without one, must not replace it"),
            () -> assertEquals(now.plusSeconds(23), federation.getLastReceived(), "the time anything was last received must be kept"));
    }

    @Test
    @Tag("fmuc-R62")
    public void testFederationThatReceivedNoTimestampHasNone() {
        final FMUCFederation federation = federated(Role.JOINING, S);

        federation.received(now.plusSeconds(5), null);

        assertNull(federation.getLatestStamp(), "a peer that sends no timestamps leaves none to hand back");
    }

    // --- The probe --------------------------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R54")
    public void testProbeFollowsTheFirstStanzaAfterTheConfirmationDelay() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(60);
        federation.stanzaToSend(now);
        final Link afterSending = federation.getLink();

        // Act
        final List<Timed> early = elapse(federation, S.confirmDelay().minusSeconds(2), S);
        federation.stanzaToSend(now);
        final List<Timed> late = elapse(federation, Duration.ofSeconds(4), S);
        final List<Timed> after = elapse(federation, Duration.ofSeconds(10), S);

        // Assert
        assertAll(
            () -> assertEquals(Link.CONFIRMING, afterSending, "after a stanza is sent the link awaits confirmation"),
            () -> assertTrue(of(early, FMUCFederation.SendProbe.class).isEmpty(), "no probe may be sent before the confirmation delay has passed"),
            () -> assertEquals(1, of(late, FMUCFederation.SendProbe.class).size(), "one probe must be sent once the confirmation delay has passed since the first stanza"),
            () -> assertTrue(of(after, FMUCFederation.SendProbe.class).isEmpty(), "no second probe may be sent while the first awaits its answer"));
    }

    @Test
    @Tag("fmuc-R54")
    public void testAnsweredProbeConfirmsTheLinkAsOfTheTimeItWasSent() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(60);
        federation.stanzaToSend(now);
        final List<Timed> probes = of(elapse(federation, S.confirmDelay().plusSeconds(2), S), FMUCFederation.SendProbe.class);
        assertEquals(1, probes.size(), "scenario: a probe must follow the stanza");
        final Instant sentAt = probes.get(0).at();
        now = now.plusSeconds(3);

        // Act
        federation.probeAnswered(((FMUCFederation.SendProbe) probes.get(0).action()).id(), now);

        // Assert
        assertAll(
            () -> assertEquals(sentAt, federation.getLastConfirmed(), "the time last confirmed must be the time at which the answered probe was sent, not the time its answer arrived"),
            () -> assertEquals(Link.CONFIRMED, federation.getLink(), "an answered probe confirms the link"),
            () -> assertEquals(Phase.FEDERATED, federation.getPhase(), "an answered probe leaves the federation Federated"));
    }

    @Test
    @Tag("fmuc-R54")
    public void testAnswerWithAnUnknownIdentifierIsIgnored() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        final Instant confirmedAtJoin = federation.getLastConfirmed();
        now = now.plusSeconds(60);
        federation.stanzaToSend(now);
        elapse(federation, S.confirmDelay().plusSeconds(2), S);

        // Act
        federation.probeAnswered("not-a-probe-of-this-federation", now);

        // Assert
        assertAll(
            () -> assertEquals(confirmedAtJoin, federation.getLastConfirmed(), "an answer whose identifier matches no pending probe must not confirm the link"),
            () -> assertEquals(Link.CONFIRMING, federation.getLink(), "the link must still await confirmation"));
    }

    @Test
    @Tag("fmuc-R54")
    public void testAnswerThatArrivesAfterTheProbeTimeoutIsIgnored() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        final Instant confirmedAtJoin = federation.getLastConfirmed();
        now = now.plusSeconds(60);
        federation.stanzaToSend(now);
        final List<Timed> probes = of(elapse(federation, S.confirmDelay().plusSeconds(2), S), FMUCFederation.SendProbe.class);
        assertEquals(1, probes.size(), "scenario: a probe must follow the stanza");
        elapse(federation, S.probeTimeout().plusSeconds(3), S);

        // Act
        federation.probeAnswered(((FMUCFederation.SendProbe) probes.get(0).action()).id(), now);

        // Assert
        assertAll(
            () -> assertEquals(confirmedAtJoin, federation.getLastConfirmed(), "an answer that arrives after the probe timeout must not confirm the link"),
            () -> assertNotEquals(Phase.FEDERATED, federation.getPhase(), "a late answer must not undo the interruption that the unanswered probe caused"));
    }

    @Test
    @Tag("fmuc-R54")
    public void testNewStanzaAfterAnAnsweredProbeIsFollowedByANewProbe() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        federation.stanzaToSend(now);
        final List<Timed> first = of(elapse(federation, S.confirmDelay().plusSeconds(2), S), FMUCFederation.SendProbe.class);
        assertEquals(1, first.size(), "scenario: a probe must follow the first stanza");
        federation.probeAnswered(((FMUCFederation.SendProbe) first.get(0).action()).id(), now);
        final List<Timed> quiet = elapse(federation, Duration.ofSeconds(30), S);

        // Act
        federation.stanzaToSend(now);
        final List<Timed> second = of(elapse(federation, S.confirmDelay().plusSeconds(2), S), FMUCFederation.SendProbe.class);

        // Assert
        assertAll(
            () -> assertTrue(of(quiet, FMUCFederation.SendProbe.class).isEmpty(), "with nothing sent since the last answered probe there is nothing to confirm"),
            () -> assertEquals(1, second.size(), "a stanza sent after the last answered probe must be followed by a new probe"),
            () -> assertNotEquals(((FMUCFederation.SendProbe) first.get(0).action()).id(), ((FMUCFederation.SendProbe) second.get(0).action()).id(), "each probe must have an identifier of its own"));
    }

    @Test
    @Tag("fmuc-R54")
    public void testNoProbeIsSentWhileAJoinIsInProgress() {
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINING);
        federation.joinRequested(now, S);
        federation.stanzaToSend(now);

        final List<Timed> actions = elapse(federation, S.joinTimeout().minusSeconds(2), S);

        assertTrue(of(actions, FMUCFederation.SendProbe.class).isEmpty(), "no probe is sent while a join is in progress: the join timeout covers that state");
    }

    @Test
    @Tag("fmuc-R58")
    public void testIdleLinkIsProbedAfterTheProbeInterval() {
        final FMUCFederation federation = federated(Role.JOINED, S);

        final List<Timed> early = elapse(federation, S.probeInterval().minusSeconds(2), S);
        final List<Timed> late = elapse(federation, Duration.ofSeconds(4), S);

        assertAll(
            () -> assertTrue(of(early, FMUCFederation.SendProbe.class).isEmpty(), "a link is not probed before nothing has been received for the probe interval"),
            () -> assertEquals(1, of(late, FMUCFederation.SendProbe.class).size(), "a link on which nothing was received for the probe interval must be probed"));
    }

    @Test
    @Tag("fmuc-R58")
    public void testReceivingAnythingRestartsTheIdleCount() {
        final FMUCFederation federation = federated(Role.JOINED, S);
        elapse(federation, Duration.ofMinutes(3), S);
        federation.received(now, null);

        final List<Timed> early = elapse(federation, S.probeInterval().minusSeconds(2), S);
        final List<Timed> late = elapse(federation, Duration.ofSeconds(4), S);

        assertAll(
            () -> assertTrue(of(early, FMUCFederation.SendProbe.class).isEmpty(), "the probe interval counts from the last stanza received"),
            () -> assertEquals(1, of(late, FMUCFederation.SendProbe.class).size(), "the idle probe must be sent one probe interval after the last stanza received"));
    }

    // --- Failure, interruption and loss -----------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R55")
    public void testProbeThatIsNotAnsweredWithinTheProbeTimeoutIsAFailure() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINED, S);
        federation.stanzaToSend(now);
        final List<Timed> probes = of(elapse(federation, S.confirmDelay().plusSeconds(2), S), FMUCFederation.SendProbe.class);
        assertEquals(1, probes.size(), "scenario: a probe must follow the stanza");
        final Instant sentAt = probes.get(0).at();

        // Act
        final List<Timed> early = elapse(federation, Duration.between(now, sentAt.plus(S.probeTimeout()).minusSeconds(2)), S);
        final List<Timed> late = elapse(federation, Duration.ofSeconds(4), S);

        // Assert
        assertAll(
            () -> assertTrue(of(early, FMUCFederation.Interrupted.class).isEmpty(), "a probe has the whole probe timeout to be answered"),
            () -> assertEquals(1, of(late, FMUCFederation.Interrupted.class).size(), "a probe that is not answered within the probe timeout must interrupt the federation, once"),
            () -> assertEquals(Phase.INTERRUPTED, federation.getPhase(), "the joined side of a failed link is Interrupted"));
    }

    @Test
    @Tag("fmuc-R56")
    public void testFailureMakesAJoiningNodeWaitAndJoinAgain() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(60);

        // Act
        final List<Action> actions = federation.failure(FMUCCause.returnedWithError("message", "remote-server-not-found"), now, S);

        // Assert
        assertAll(
            () -> assertEquals(1, actionsOf(actions, FMUCFederation.Interrupted.class).size(), "a failure must interrupt the federation"),
            () -> assertTrue(actionsOf(actions, FMUCFederation.Send.class).isEmpty(), "no end notice or other stanza is sent because of a failure"),
            () -> assertEquals(Phase.WAITING, federation.getPhase(), "after a failure the joining node is Waiting"),
            () -> assertEquals(now.plus(S.retryInitial()), federation.getNextAttempt(), "after a failure the joining node joins again after the initial retry interval"),
            () -> assertEquals(FMUCCause.returnedWithError("message", "remote-server-not-found"), federation.getLastCause(), "the cause of the interruption must be kept"));
    }

    @Test
    @Tag("fmuc-R56")
    public void testFailureMakesAJoinedNodeInterruptedAndItNeverJoins() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINED, S);
        now = now.plusSeconds(60);

        // Act
        final List<Action> actions = federation.failure(FMUCCause.PROBE_TIMEOUT, now, S);
        final List<Timed> later = elapse(federation, S.linkTimeout().minusSeconds(5), S);

        // Assert
        assertAll(
            () -> assertEquals(1, actionsOf(actions, FMUCFederation.Interrupted.class).size(), "a failure must interrupt the federation"),
            () -> assertNull(federation.getNextAttempt(), "a joined node waits to be joined: it schedules no attempt"),
            () -> assertTrue(of(later, FMUCFederation.RetryJoin.class).isEmpty(), "a joined node never sends a join request"),
            () -> assertTrue(of(later, FMUCFederation.SendProbe.class).isEmpty(), "nothing more is sent to the peer after a failure, probes included"),
            () -> assertEquals(Phase.INTERRUPTED, federation.getPhase(), "the joined node stays Interrupted until the node joins again or the link timeout passes"));
    }

    @Test
    @Tag("fmuc-R57")
    public void testFailureSetsTheLinkDeadlineAndAJoinClearsIt() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(60);
        federation.failure(FMUCCause.PROBE_TIMEOUT, now, S);
        final Instant deadline = federation.getLinkDeadline();
        final Instant failedAt = now;

        // Act
        elapse(federation, S.retryInitial().plusSeconds(1), S);
        federation.joinCompleted(now);
        final List<Timed> later = elapse(federation, S.linkTimeout().plusSeconds(10), S);

        // Assert
        assertAll(
            () -> assertEquals(failedAt.plus(S.linkTimeout()), deadline, "after a failure the peer's occupants stay listed until the link timeout has passed since the failure"),
            () -> assertNull(federation.getLinkDeadline(), "a join that completes clears the link deadline"),
            () -> assertTrue(of(later, FMUCFederation.Lost.class).isEmpty(), "a federation that was re-established in time is not lost"));
    }

    @Test
    @Tag("fmuc-R59")
    public void testFurtherFailuresDoNotMoveTheLinkDeadline() {
        final FMUCFederation federation = federated(Role.JOINED, S);
        now = now.plusSeconds(60);
        federation.failure(FMUCCause.PROBE_TIMEOUT, now, S);
        final Instant deadline = federation.getLinkDeadline();

        federation.failure(FMUCCause.returnedWithError("message", "remote-server-not-found"), now.plusSeconds(20), S);

        assertEquals(deadline, federation.getLinkDeadline(), "the link timeout counts from the failure that interrupted the federation: a further error for the same outage must not move it");
    }

    @Test
    @Tag("fmuc-R59")
    public void testJoinedNodeLosesAndForgetsTheFederationAtTheLinkTimeout() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINED, S);
        now = now.plusSeconds(60);
        federation.failure(FMUCCause.PROBE_TIMEOUT, now, S);

        // Act
        final List<Timed> early = elapse(federation, S.linkTimeout().minusSeconds(2), S);
        final List<Timed> late = elapse(federation, Duration.ofSeconds(4), S);
        final List<Timed> after = elapse(federation, Duration.ofMinutes(10), S);

        // Assert
        assertAll(
            () -> assertTrue(of(early, FMUCFederation.Lost.class).isEmpty(), "the peer's occupants stay listed until the link timeout has passed"),
            () -> assertEquals(1, of(late, FMUCFederation.Lost.class).size(), "when the link timeout has passed without a join, the link is lost, once"),
            () -> assertEquals(Phase.NOT_FEDERATED, federation.getPhase(), "a joined node forgets a federation that is lost"),
            () -> assertTrue(after.isEmpty(), "a forgotten federation has no deadline left"));
    }

    @Test
    @Tag("fmuc-R59")
    public void testJoiningNodeLosesTheLinkAtTheLinkTimeoutAndGoesOnRetrying() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(60);
        federation.failure(FMUCCause.PROBE_TIMEOUT, now, S);

        // Act
        final List<Timed> early = elapse(federation, S.linkTimeout().minusSeconds(2), S);
        final List<Timed> late = elapse(federation, Duration.ofSeconds(4), S);
        final List<Timed> after = elapse(federation, Duration.ofMinutes(5), S);

        // Assert
        assertAll(
            () -> assertTrue(of(early, FMUCFederation.Lost.class).isEmpty(), "the peer's occupants stay listed until the link timeout has passed"),
            () -> assertFalse(of(early, FMUCFederation.SendProbe.class).isEmpty(), "the joining node tries to reach the peer again while the peer's occupants stay listed, with a probe of the link that failed"),
            () -> assertEquals(1, of(late, FMUCFederation.Lost.class).size(), "when the link timeout has passed without a join completing, the link is lost, once"),
            () -> assertNull(federation.getLinkDeadline(), "once the link is lost there is no link deadline left"),
            () -> assertTrue(of(after, FMUCFederation.Lost.class).isEmpty(), "the link is lost only once"),
            () -> assertFalse(of(after, FMUCFederation.SendProbe.class).isEmpty(), "a joining node goes on retrying after the link is lost: it goes on probing the link"));
    }

    @Test
    @Tag("fmuc-R59")
    public void testJoiningNodeLosesTheLinkAtTheLinkTimeoutAfterAnEndNotice() {
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(60);
        federation.ended(FMUCCause.ENDED_BY_JOINED_ROOM, true, true, now, S);

        final List<Timed> early = elapse(federation, S.linkTimeout().minusSeconds(2), S);
        final List<Timed> late = elapse(federation, Duration.ofSeconds(4), S);

        assertAll(
            () -> assertTrue(of(early, FMUCFederation.Lost.class).isEmpty(), "after an end notice the peer's occupants stay listed until the link timeout has passed"),
            () -> assertEquals(1, of(late, FMUCFederation.Lost.class).size(), "when the link timeout has passed since the end notice without a join completing, the link is lost"));
    }

    // --- Both sides of the grace, to the tick -----------------------------------------------------------------------

    @Test
    @Tag("fmuc-R57")
    public void testLinkTimeoutDefaultsToTenSeconds() {
        assertEquals(Duration.ofSeconds(10), FMUCSettings.defaults().linkTimeout(), "the link timeout is short by default (ten seconds), so that an outage longer than a connection that is re-made at once is shown for what it is");
    }

    @Test
    @Tag("fmuc-R57")
    @Tag("fmuc-R59")
    public void testJoiningNodeKeepsThePeersOccupantsOneTickBeforeTheLinkTimeoutAndLosesTheLinkAtIt() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(60);
        final Instant failedAt = now;
        federation.failure(FMUCCause.PROBE_TIMEOUT, now, S);

        // Act
        final List<Timed> beforeTheTimeout = elapse(federation, S.linkTimeout().minusSeconds(1), S);
        final List<Timed> atTheTimeout = elapse(federation, Duration.ofSeconds(1), S);

        // Assert
        assertAll(
            () -> assertTrue(of(beforeTheTimeout, FMUCFederation.Lost.class).isEmpty(), "one tick before the link timeout has passed since the failure, the peer's occupants are still listed"),
            () -> assertEquals(1, of(atTheTimeout, FMUCFederation.Lost.class).size(), "at the tick at which the link timeout has passed since the failure, the link is lost and the peer's occupants are removed"),
            () -> assertEquals(failedAt.plus(S.linkTimeout()), of(atTheTimeout, FMUCFederation.Lost.class).get(0).at(), "the link timeout is counted from the failure"));
    }

    @Test
    @Tag("fmuc-R57")
    @Tag("fmuc-R59")
    public void testJoinedNodeKeepsThePeersOccupantsOneTickBeforeTheLinkTimeoutAndLosesTheLinkAtIt() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINED, S);
        now = now.plusSeconds(60);
        final Instant failedAt = now;
        federation.failure(FMUCCause.PROBE_TIMEOUT, now, S);

        // Act
        final List<Timed> beforeTheTimeout = elapse(federation, S.linkTimeout().minusSeconds(1), S);
        final Phase phaseBeforeTheTimeout = federation.getPhase();
        final List<Timed> atTheTimeout = elapse(federation, Duration.ofSeconds(1), S);

        // Assert
        assertAll(
            () -> assertTrue(of(beforeTheTimeout, FMUCFederation.Lost.class).isEmpty(), "one tick before the link timeout has passed since the failure, the peer's occupants are still listed"),
            () -> assertEquals(Phase.INTERRUPTED, phaseBeforeTheTimeout, "until then the joined node waits, Interrupted, to be joined again"),
            () -> assertEquals(1, of(atTheTimeout, FMUCFederation.Lost.class).size(), "at the tick at which the link timeout has passed since the failure, the link is lost and the peer's occupants are removed"),
            () -> assertEquals(failedAt.plus(S.linkTimeout()), of(atTheTimeout, FMUCFederation.Lost.class).get(0).at(), "the link timeout is counted from the failure"),
            () -> assertEquals(Phase.NOT_FEDERATED, federation.getPhase(), "a joined node then forgets the federation"));
    }

    @Test
    @Tag("fmuc-R57")
    @Tag("fmuc-R59")
    public void testJoiningNodeKeepsThePeersOccupantsOneTickBeforeTheLinkTimeoutAfterAnEndNoticeAndLosesTheLinkAtIt() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(60);
        final Instant endedAt = now;
        federation.ended(FMUCCause.ENDED_BY_JOINED_ROOM, true, true, now, S);

        // Act
        final List<Timed> beforeTheTimeout = elapse(federation, S.linkTimeout().minusSeconds(1), S);
        final List<Timed> atTheTimeout = elapse(federation, Duration.ofSeconds(1), S);

        // Assert
        assertAll(
            () -> assertTrue(of(beforeTheTimeout, FMUCFederation.Lost.class).isEmpty(), "one tick before the link timeout has passed since the end notice, the peer's occupants are still listed"),
            () -> assertEquals(1, of(atTheTimeout, FMUCFederation.Lost.class).size(), "at the tick at which the link timeout has passed since the end notice, the link is lost"),
            () -> assertEquals(endedAt.plus(S.linkTimeout()), of(atTheTimeout, FMUCFederation.Lost.class).get(0).at(), "the link timeout is counted from the end notice"));
    }

    @Test
    @Tag("fmuc-R57")
    public void testJoinThatCompletesOneTickBeforeTheLinkTimeoutKeepsTheLink() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(60);
        federation.failure(FMUCCause.PROBE_TIMEOUT, now, S);
        final List<Timed> beforeTheJoin = elapse(federation, S.linkTimeout().minusSeconds(1), S);
        final List<Timed> probes = of(beforeTheJoin, FMUCFederation.SendProbe.class);
        assertFalse(probes.isEmpty(), "scenario: the joining node must have probed the link that failed within the link timeout");
        assertTrue(federation.probeAnswered(idOf(probes.get(0)), now), "scenario: the answered probe must make the join request due");
        federation.joinRequested(now, S);

        // Act
        federation.joinCompleted(now);
        final List<Timed> later = elapse(federation, S.linkTimeout().plusSeconds(2), S);

        // Assert
        assertAll(
            () -> assertNull(federation.getLinkDeadline(), "a join that completes within the link timeout clears the link deadline"),
            () -> assertTrue(of(later, FMUCFederation.Lost.class).isEmpty(), "a federation re-established one tick before the link timeout is not lost: the peer's occupants are never removed"),
            () -> assertEquals(Phase.FEDERATED, federation.getPhase(), "the federation is Federated again"));
    }

    @Test
    @Tag("fmuc-R59")
    @Tag("fmuc-R14")
    public void testJoinThatCompletesAfterTheLossMakesTheFederationFederatedAgain() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        now = now.plusSeconds(60);
        federation.failure(FMUCCause.PROBE_TIMEOUT, now, S);
        final List<Timed> untilTheLoss = elapse(federation, S.linkTimeout(), S);
        assertEquals(1, of(untilTheLoss, FMUCFederation.Lost.class).size(), "scenario: the link must be lost at the link timeout");
        assertEquals(Phase.WAITING, federation.getPhase(), "scenario: the room must still be Waiting when the link is lost, as its probe of the link was not answered");
        final List<Timed> probes = of(untilTheLoss, FMUCFederation.SendProbe.class);
        assertTrue(federation.probeAnswered(idOf(probes.get(probes.size() - 1)), now), "scenario: the probe, answered after the loss, must make the join request due");
        federation.joinRequested(now, S);

        // Act
        federation.joinCompleted(now);
        final List<Timed> later = elapse(federation, S.linkTimeout().plusSeconds(2), S);

        // Assert
        assertAll(
            () -> assertEquals(Phase.FEDERATED, federation.getPhase(), "a join that completes after the loss establishes the federation again"),
            () -> assertNull(federation.getLinkDeadline(), "there is no link deadline left"),
            () -> assertTrue(of(later, FMUCFederation.Lost.class).isEmpty(), "nothing more is lost: the occupants that the join admits again stay"));
    }

    @Test
    @Tag("fmuc-R54")
    public void testFederationSurvivesSerialisation() throws Exception {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        federation.received(now, Instant.parse("2026-11-28T09:59:59.500Z"));
        federation.stanzaToSend(now);
        elapse(federation, S.confirmDelay().plusSeconds(2), S);

        // Act
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(federation);
        }
        final FMUCFederation copy;
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            copy = (FMUCFederation) in.readObject();
        }

        // Assert
        assertAll(
            () -> assertEquals(federation.getPeer(), copy.getPeer(), "the peer must survive serialisation: federation state holds only serialisable data"),
            () -> assertEquals(federation.getRole(), copy.getRole(), "the role must survive serialisation"),
            () -> assertEquals(federation.getPhase(), copy.getPhase(), "the phase must survive serialisation"),
            () -> assertEquals(federation.getLink(), copy.getLink(), "the state of the link must survive serialisation"),
            () -> assertEquals(federation.getLatestStamp(), copy.getLatestStamp(), "the latest timestamp must survive serialisation"),
            () -> assertEquals(federation.getLastConfirmed(), copy.getLastConfirmed(), "the time last confirmed must survive serialisation"));
    }

    @Test
    @Tag("fmuc-R71")
    public void testCauseOfTheLastChangeOfStateSurvivesSerialisation() throws Exception {
        // Arrange
        final FMUCFederation federation = new FMUCFederation(PEER, Role.JOINING);
        federation.joinRequested(now, S);
        federation.joinFailed(FMUCCause.refused("not permitted"), now.plusSeconds(1), S);

        // Act
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(federation);
        }
        final FMUCFederation copy;
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            copy = (FMUCFederation) in.readObject();
        }

        // Assert
        assertEquals(FMUCCause.refused("not permitted"), copy.getLastCause(), "the cause, with its details, must survive serialisation, so that the admin console can show it from state shared across a cluster");
    }

    // --- A failure interrupts at once (R56) -------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R56")
    public void aFailureInterruptsAtOnce() {
        // Arrange
        final FMUCFederation joining = federated(Role.JOINING, S);
        final FMUCFederation joined = federated(Role.JOINED, S);
        joining.stanzaToSend(now);
        joined.stanzaToSend(now);

        // Act
        final List<Action> joiningActions = joining.failure(FMUCCause.returnedWithError("message", "remote-server-timeout"), now, S);
        final List<Action> joinedActions = joined.failure(FMUCCause.returnedWithError("message", "remote-server-timeout"), now, S);

        // Assert
        assertAll(
            () -> assertEquals(1, actionsOf(joiningActions, FMUCFederation.Interrupted.class).size(), "a failure interrupts the joining side at once"),
            () -> assertEquals(1, actionsOf(joinedActions, FMUCFederation.Interrupted.class).size(), "a failure interrupts the joined side at once"),
            () -> assertEquals(Phase.WAITING, joining.getPhase(), "the joining side waits to join again"),
            () -> assertEquals(Phase.INTERRUPTED, joined.getPhase(), "the joined side waits to be joined"),
            () -> assertEquals(List.of(Link.CONFIRMED, Link.CONFIRMING), List.of(Link.values()), "a link is confirmed or awaiting confirmation: no state keeps a federation standing after a failure"));
    }

    // --- A link that fails on its probe starts again on a new connection (R91) --------------------------------------

    /**
     * Sends a stanza and lets time pass until the probe that covers it is sent.
     *
     * @return when the probe was sent.
     */
    private Instant probeAfterAStanza(FMUCFederation federation) {
        federation.stanzaToSend(now);
        final List<Timed> probes = of(elapse(federation, S.confirmDelay().plusSeconds(2), S), FMUCFederation.SendProbe.class);
        assertEquals(1, probes.size(), "scenario: a probe must follow the stanza");
        pendingProbeId = idOf(probes.get(0));
        return probes.get(0).at();
    }

    /**
     * The id of the probe that {@link #probeAfterAStanza(FMUCFederation)} last had sent.
     */
    private String pendingProbeId;

    @Test
    @Tag("fmuc-R91")
    public void testProbeTimeoutClosesTheOutgoingSessionOnBothSides() {
        // Arrange
        final FMUCFederation joining = federated(Role.JOINING, S);
        final FMUCFederation joined = federated(Role.JOINED, S);
        joining.stanzaToSend(now);
        joined.stanzaToSend(now);
        final List<Timed> actions = new ArrayList<>();

        // Act
        while (joining.getPhase() == Phase.FEDERATED || joined.getPhase() == Phase.FEDERATED) {
            now = now.plusSeconds(1);
            for (final Action action : joining.tick(now, S)) {
                actions.add(new Timed(now, action));
            }
            for (final Action action : joined.tick(now, S)) {
                actions.add(new Timed(now, action));
            }
            assertTrue(now.isBefore(T0.plus(S.confirmDelay()).plus(S.probeTimeout()).plusSeconds(10)), "scenario: both probes must time out");
        }

        // Assert
        final List<Timed> probes = of(actions, FMUCFederation.SendProbe.class);
        assertEquals(2, probes.size(), "scenario: each side sends one probe: " + actions);
        final Instant sentAt = probes.get(0).at();
        final List<Timed> closes = of(actions, FMUCFederation.CloseStalledSession.class);
        assertAll(
            () -> assertEquals(2, closes.size(), "a probe timeout on either side asks for the outgoing session to the peer's server to be closed, once: " + actions),
            () -> assertEquals(sentAt, ((FMUCFederation.CloseStalledSession) closes.get(0).action()).probeSentAt(), "the request names when the unanswered probe was sent, so that a session opened since is left alone"),
            () -> assertEquals(of(actions, FMUCFederation.Interrupted.class).stream().map(Timed::at).collect(Collectors.toList()), closes.stream().map(Timed::at).collect(Collectors.toList()), "the session is closed when the link fails, before any join again"),
            () -> assertEquals(Phase.WAITING, joining.getPhase(), "the joining side waits to join again"),
            () -> assertEquals(Phase.INTERRUPTED, joined.getPhase(), "the joined side waits to be joined"));
    }

    @Test
    @Tag("fmuc-R91")
    public void testOtherFailuresDoNotCloseTheOutgoingSession() {
        // Arrange
        final FMUCFederation returned = federated(Role.JOINING, S);
        final FMUCFederation joinTimedOut = new FMUCFederation(PEER, Role.JOINING);
        joinTimedOut.joinRequested(now, S);
        final FMUCFederation lost = federated(Role.JOINED, S);
        lost.failure(FMUCCause.returnedWithError("message", "remote-server-not-found"), now, S);

        // Act
        final List<Action> onReturn = returned.failure(FMUCCause.returnedWithError("message", "remote-server-not-found"), now, S);
        final List<Timed> afterReturn = elapse(returned, S.retryInitial().plus(S.probeTimeout()).plusSeconds(5), S);
        final List<Timed> onJoinTimeout = elapse(joinTimedOut, S.joinTimeout().plus(S.probeTimeout()).plusSeconds(10), S);
        final List<Timed> onLoss = elapse(lost, S.linkTimeout().plusSeconds(5), S);

        // Assert
        assertAll(
            () -> assertTrue(actionsOf(onReturn, FMUCFederation.CloseStalledSession.class).isEmpty(), "a stanza returned undelivered closes no session: Openfire has no connection to that server already"),
            () -> assertFalse(of(afterReturn, FMUCFederation.SendProbe.class).isEmpty(), "scenario: the joining side probes before it joins again"),
            () -> assertTrue(of(afterReturn, FMUCFederation.CloseStalledSession.class).isEmpty(), "a probe that precedes a join and goes unanswered closes no session: " + afterReturn),
            () -> assertFalse(of(onJoinTimeout, FMUCFederation.JoinTimedOut.class).isEmpty(), "scenario: the join must time out"),
            () -> assertTrue(of(onJoinTimeout, FMUCFederation.CloseStalledSession.class).isEmpty(), "a join timeout closes no session: " + onJoinTimeout),
            () -> assertEquals(1, of(onLoss, FMUCFederation.Lost.class).size(), "scenario: the link timeout must pass"),
            () -> assertTrue(of(onLoss, FMUCFederation.CloseStalledSession.class).isEmpty(), "the link timeout closes no session: " + onLoss));
    }

    @Test
    @Tag("fmuc-R91")
    @Tag("fmuc-R90")
    public void testProbeTimeoutClosesTheOutgoingSessionOnlyOnceTheResumptionHoldHasEnded() {
        // Arrange: the outgoing session is detached and can be resumed, with a hold of two minutes.
        final Duration hold = Duration.ofMinutes(2);
        final FMUCSettings settings = S.withResumptionHold(hold);
        final FMUCFederation federation = federated(Role.JOINING, settings);
        now = now.plusSeconds(1);
        final List<Action> onTheDetach = federation.tick(now, settings, null, FMUCLinkCloseSource.SessionState.RESUMABLE);
        assertEquals(1, actionsOf(onTheDetach, FMUCFederation.SendProbe.class).size(), "scenario: a session found detached is probed at once");
        final Instant detachedAt = now;
        final List<Timed> actions = new ArrayList<>();

        // Act
        while (federation.getPhase() == Phase.FEDERATED && now.isBefore(detachedAt.plus(hold).plus(S.probeTimeout()).plusSeconds(5))) {
            now = now.plusSeconds(1);
            for (final Action action : federation.tick(now, settings, null, FMUCLinkCloseSource.SessionState.RESUMABLE)) {
                actions.add(new Timed(now, action));
            }
        }

        // Assert
        final List<Timed> closes = of(actions, FMUCFederation.CloseStalledSession.class);
        assertAll(
            () -> assertEquals(1, closes.size(), "once the hold has passed, the probe times out and the session is asked to be closed: " + actions),
            () -> assertFalse(closes.get(0).at().isBefore(detachedAt.plus(hold).plus(S.probeTimeout())), "nothing is closed while the hold lasts, nor before the probe timeout has passed since it ended"));
    }

    /**
     * A Federated joining side with nothing unconfirmed, whose idle link was probed: the probe awaits its answer.
     */
    private FMUCFederation federatedWithAnIdleProbePending() {
        final FMUCFederation federation = federated(Role.JOINING, S);
        final List<Timed> probes = of(elapse(federation, S.probeInterval().plusSeconds(2), S), FMUCFederation.SendProbe.class);
        assertEquals(1, probes.size(), "scenario: an idle link must be probed");
        assertEquals(Link.CONFIRMED, federation.getLink(), "scenario: nothing that the room sent is unconfirmed");
        return federation;
    }

    @Test
    @Tag("fmuc-R91")
    public void testProbeThatCoversNothingSentBeforeTheSessionWasClosedForAStallIsSentAgain() {
        // Arrange: another room's probe timed out, and this server closed the outgoing session that this room's idle
        // probe was sent over.
        final FMUCFederation federation = federatedWithAnIdleProbePending();
        now = now.plusSeconds(5);
        final Instant closedAt = now;
        now = now.plusSeconds(1);

        // Act
        final List<Action> onTheClose = federation.serverSessionClosed(now, true, closedAt, true, S);
        final List<Action> onASecondNoticeOfTheSameClose = federation.serverSessionClosed(now, true, closedAt, true, S);
        final List<Timed> later = elapse(federation, S.probeTimeout().minusSeconds(2), S);

        // Assert
        assertAll(
            () -> assertEquals(1, actionsOf(onTheClose, FMUCFederation.SendProbe.class).size(), "a probe sent over a session that this server closed for a stall is lost with it, and is sent again at once"),
            () -> assertTrue(onASecondNoticeOfTheSameClose.isEmpty(), "a probe sent after that close is not sent again on a further notice of it"),
            () -> assertEquals(Phase.FEDERATED, federation.getPhase(), "the probe sent again has the whole probe timeout to be answered"),
            () -> assertTrue(of(later, FMUCFederation.Interrupted.class).isEmpty(), "the probe that was lost is not given up: " + later));
    }

    @Test
    @Tag("fmuc-R91")
    @Tag("fmuc-R55")
    public void testStanzasUnconfirmedWhenTheSessionWasClosedForAStallInterruptTheFederation() {
        // Arrange: this room's stanza, and the probe that covers it, went over the session that another room's probe
        // found stalled.
        final FMUCFederation federation = federated(Role.JOINING, S);
        probeAfterAStanza(federation);
        now = now.plusSeconds(5);
        final Instant closedAt = now;
        now = now.plusSeconds(1);

        // Act
        final List<Action> onTheClose = federation.serverSessionClosed(now, true, closedAt, true, S);
        final List<Action> onASecondNoticeOfTheSameClose = federation.serverSessionClosed(now, true, closedAt, true, S);

        // Assert
        assertAll(
            () -> assertEquals(1, actionsOf(onTheClose, FMUCFederation.Interrupted.class).size(), "what went over the closed connection unconfirmed may be lost with it: the federation is interrupted: " + onTheClose),
            () -> assertTrue(actionsOf(onTheClose, FMUCFederation.SendProbe.class).isEmpty(), "the probe is not sent again: its answer would come over a new connection, and confirm what went over the old one"),
            () -> assertEquals(Phase.WAITING, federation.getPhase(), "the joining side joins again"),
            () -> assertTrue(onASecondNoticeOfTheSameClose.isEmpty(), "a further notice of the same close changes nothing: " + onASecondNoticeOfTheSameClose));
    }

    @Test
    @Tag("fmuc-R91")
    public void testStanzaSentAfterTheSessionWasClosedForAStallDoesNotInterruptTheFederation() {
        // Arrange: the session was closed, and the room then sent a stanza, which went over a new connection.
        final FMUCFederation federation = federated(Role.JOINING, S);
        final Instant closedAt = now;
        now = now.plusSeconds(1);
        federation.stanzaToSend(now);

        // Act: the notice of the close reaches the room late.
        final List<Action> actions = federation.serverSessionClosed(now.plusSeconds(1), true, closedAt, true, S);

        // Assert
        assertAll(
            () -> assertTrue(actionsOf(actions, FMUCFederation.Interrupted.class).isEmpty(), "nothing unconfirmed went over the closed connection: " + actions),
            () -> assertEquals(Phase.FEDERATED, federation.getPhase(), "the federation stands"));
    }

    @Test
    @Tag("fmuc-R55")
    public void testOutgoingSessionThatEndsWithAStanzaUnconfirmedInterruptsBothSides() {
        // Arrange
        final FMUCFederation joining = federated(Role.JOINING, S);
        final FMUCFederation joined = federated(Role.JOINED, S);
        joining.stanzaToSend(now);
        joined.stanzaToSend(now);
        now = now.plusSeconds(1);

        // Act
        final List<Action> onTheJoiningSide = joining.serverSessionClosed(now, true, null, true, S);
        final List<Action> onTheJoinedSide = joined.serverSessionClosed(now, true, null, true, S);

        // Assert
        assertAll(
            () -> assertEquals(1, actionsOf(onTheJoiningSide, FMUCFederation.Interrupted.class).size(), "the joining side is interrupted: " + onTheJoiningSide),
            () -> assertEquals(Phase.WAITING, joining.getPhase(), "the joining side joins again"),
            () -> assertEquals(now.plus(S.linkTimeout()), joining.getLinkDeadline(), "the peer's occupants stay listed for the link timeout, as after any failure"),
            () -> assertEquals(1, actionsOf(onTheJoinedSide, FMUCFederation.Interrupted.class).size(), "the joined side is interrupted: " + onTheJoinedSide),
            () -> assertEquals(Phase.INTERRUPTED, joined.getPhase(), "the joined side waits to be joined again"));
    }

    @Test
    @Tag("fmuc-R58")
    public void testOutgoingConnectionThatClosesWithoutTheSessionEndingDoesNotInterrupt() {
        // Arrange: Stream Management may hold what was sent, and deliver it when the session is resumed.
        final FMUCFederation federation = federated(Role.JOINING, S);
        federation.stanzaToSend(now);
        now = now.plusSeconds(1);

        // Act
        final List<Action> actions = federation.serverSessionClosed(now, true, null, false, S);

        // Assert
        assertAll(
            () -> assertEquals(Phase.FEDERATED, federation.getPhase(), "a connection that closed, of a session that has not ended, loses nothing by itself: " + actions),
            () -> assertEquals(1, actionsOf(actions, FMUCFederation.SendProbe.class).size(), "the room probes at once (R58): " + actions));
    }

    /**
     * The connection of a detached outgoing session is reported closed after the tick found the session resumable and
     * probed: the session can still be resumed and deliver the probe, so the hold stands and the probe is not replaced.
     * The same holds for a notice of another session to the same server, such as one of another service, that ended.
     */
    @Test
    @Tag("fmuc-R90")
    public void testConnectionCloseOfAResumableSessionKeepsTheHoldAndThePendingProbe() {
        // Arrange
        final FMUCSettings settings = S.withResumptionHold(Duration.ofMinutes(2));
        final FMUCFederation federation = federated(Role.JOINING, settings);
        now = now.plusSeconds(1);
        final List<Action> onTheDetach = federation.tick(now, settings, null, FMUCLinkCloseSource.SessionState.RESUMABLE);
        assertEquals(1, actionsOf(onTheDetach, FMUCFederation.SendProbe.class).size(), "scenario: a session found detached is probed at once");
        assertTrue(federation.isHeldForResumption(), "scenario: the deadlines are held while the session can be resumed");
        now = now.plusSeconds(1);

        // Act
        final List<Action> actions = federation.serverSessionClosed(now, true, null, false, settings);

        // Assert
        assertAll(
            () -> assertTrue(actions.isEmpty(), "a probe that the resumable session holds is not replaced: " + actions),
            () -> assertTrue(federation.isHeldForResumption(), "the hold stands while the session can still be resumed"));
    }

    @Test
    @Tag("fmuc-R58")
    public void testOutgoingSessionThatEndsReplacesAPendingProbeThatCoversNothing() {
        // Arrange
        final FMUCFederation federation = federatedWithAnIdleProbePending();
        now = now.plusSeconds(2);

        // Act
        final List<Action> actions = federation.serverSessionClosed(now, true, null, true, S);

        // Assert
        assertAll(
            () -> assertEquals(1, actionsOf(actions, FMUCFederation.SendProbe.class).size(), "the probe went over the session that ended: a new one is sent at once in its place: " + actions),
            () -> assertEquals(Phase.FEDERATED, federation.getPhase(), "nothing was unconfirmed, so the federation stands"));
    }

    @Test
    @Tag("fmuc-R91")
    public void testProbeSentAfterTheSessionWasClosedForAStallIsNotSentAgain() {
        // Arrange
        final FMUCFederation federation = federated(Role.JOINING, S);
        final Instant closedAt = now;
        now = now.plusSeconds(1);
        probeAfterAStanza(federation);

        // Act
        final List<Action> actions = federation.serverSessionClosed(now, true, closedAt, true, S);

        // Assert
        assertTrue(actions.isEmpty(), "a probe sent after the session was closed went over a new connection, and still awaits its answer: " + actions);
    }

    /**
     * The notice that this server closed a stalled session can reach a room after the session that replaced it was
     * found detached. The hold, and the probe that the detached session holds, belong to the replacement.
     */
    @Test
    @Tag("fmuc-R90")
    @Tag("fmuc-R91")
    public void testLateNoticeOfASessionClosedForAStallKeepsTheHoldOfTheSessionThatReplacedIt() {
        // Arrange: the stalled session was closed, and the session that replaced it was detached and found so.
        final FMUCSettings settings = S.withResumptionHold(Duration.ofMinutes(2));
        final FMUCFederation federation = federated(Role.JOINING, settings);
        final Instant closedAt = now;
        now = now.plusSeconds(1);
        final List<Action> onTheDetach = federation.tick(now, settings, null, FMUCLinkCloseSource.SessionState.RESUMABLE);
        assertEquals(1, actionsOf(onTheDetach, FMUCFederation.SendProbe.class).size(), "scenario: a session found detached is probed at once");
        assertTrue(federation.isHeldForResumption(), "scenario: the deadlines are held while the session can be resumed");
        now = now.plusSeconds(1);

        // Act: the notice of the earlier close reaches the room only now.
        final List<Action> actions = federation.serverSessionClosed(now, true, closedAt, true, settings);

        // Assert
        assertAll(
            () -> assertTrue(actions.isEmpty(), "the probe that the newer session holds is not replaced: " + actions),
            () -> assertTrue(federation.isHeldForResumption(), "the hold that the newer session began stands"));
    }

    @Test
    @Tag("fmuc-R90")
    @Tag("fmuc-R91")
    public void testSessionClosedForAStallEndsAHoldThatBeganBeforeItsClose() {
        // Arrange: the session was detached and found so, and this server then closed it for a stall.
        final FMUCSettings settings = S.withResumptionHold(Duration.ofMinutes(2));
        final FMUCFederation federation = federated(Role.JOINING, settings);
        now = now.plusSeconds(1);
        federation.tick(now, settings, null, FMUCLinkCloseSource.SessionState.RESUMABLE);
        assertTrue(federation.isHeldForResumption(), "scenario: the deadlines are held while the session can be resumed");
        now = now.plusSeconds(1);
        final Instant closedAt = now;
        now = now.plusSeconds(1);

        // Act
        final List<Action> actions = federation.serverSessionClosed(now, true, closedAt, true, settings);

        // Assert
        assertAll(
            () -> assertFalse(federation.isHeldForResumption(), "the hold of the session that was closed ends with it"),
            () -> assertEquals(1, actionsOf(actions, FMUCFederation.SendProbe.class).size(), "the probe that the closed session held is sent again: " + actions));
    }
}
