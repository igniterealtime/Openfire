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

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that every reason a federation records for a change of state is one of the kinds of {@link FMUCCause}, that
 * the admin console shows each from a key of openfire_i18n.properties with its details as parameters, and that the log
 * states each in English (R71).
 *
 * @author Matthew Vivian
 */
public class FederationCauseTextTest
{
    private static final ResourceBundle BUNDLE = ResourceBundle.getBundle("openfire_i18n", Locale.ENGLISH);

    /**
     * Returns a cause of the given kind with a distinct detail for each parameter that it takes.
     */
    private static FMUCCause sample(FMUCCause.Kind kind) {
        final List<String> details = new ArrayList<>();
        for (int i = 0; i < kind.arity(); i++) {
            details.add("detail-" + i);
        }
        return FMUCCause.of(kind, details.toArray(new String[0]));
    }

    private static String shown(FMUCCause cause) {
        return MessageFormat.format(BUNDLE.getString(cause.key()), cause.parameters().toArray());
    }

    @Test
    @Tag("fmuc-R71")
    public void testEveryKindOfCauseHasAKeyInTheResourceBundle() {
        final List<String> missing = new ArrayList<>();
        for (final FMUCCause.Kind kind : FMUCCause.Kind.values()) {
            if (!BUNDLE.containsKey(sample(kind).key())) {
                missing.add(sample(kind).key());
            }
        }
        assertTrue(missing.isEmpty(), "every kind of cause must have a key in openfire_i18n.properties; missing: " + missing);
    }

    @Test
    @Tag("fmuc-R71")
    public void testEveryKeyOfACauseTakesExactlyTheParametersOfItsKind() {
        for (final FMUCCause.Kind kind : FMUCCause.Kind.values()) {
            final FMUCCause cause = sample(kind);
            final String pattern = BUNDLE.getString(cause.key());
            final String shown = shown(cause);
            assertAll(
                () -> assertEquals(kind.arity(), new MessageFormat(pattern).getFormatsByArgumentIndex().length, "the text of " + cause.key() + " takes as many parameters as " + kind + " has details"),
                () -> assertFalse(shown.isBlank(), "the text of " + cause.key() + " is not blank"),
                () -> assertFalse(shown.contains("{"), "every parameter of " + cause.key() + " is filled: " + shown),
                () -> {
                    for (final String detail : cause.parameters()) {
                        assertTrue(shown.contains(detail), "the text of " + cause.key() + " shows the detail " + detail + ": " + shown);
                    }
                });
        }
    }

    @Test
    @Tag("fmuc-R71")
    public void testNoKeyOfACauseIsLeftWithoutAKind() {
        final List<String> orphans = new ArrayList<>();
        for (final String key : BUNDLE.keySet()) {
            if (key.startsWith(FMUCCause.KEY_PREFIX)) {
                final String name = key.substring(FMUCCause.KEY_PREFIX.length()).toUpperCase(Locale.ROOT);
                try {
                    FMUCCause.Kind.valueOf(name);
                } catch (IllegalArgumentException e) {
                    orphans.add(key);
                }
            }
        }
        assertTrue(orphans.isEmpty(), "every key of a cause in openfire_i18n.properties belongs to a kind of cause: " + orphans);
    }

    @Test
    @Tag("fmuc-R71")
    public void testEveryCauseIsStatedInEnglishInTheLogWithItsDetails() {
        for (final FMUCCause.Kind kind : FMUCCause.Kind.values()) {
            final FMUCCause cause = sample(kind);
            final String logged = cause.toString();
            assertAll(
                () -> assertFalse(logged.isBlank(), kind + " is stated in the log"),
                () -> assertFalse(logged.contains("%"), kind + " leaves no placeholder in the log: " + logged),
                () -> {
                    for (final String detail : cause.parameters()) {
                        assertTrue(logged.contains(detail), kind + " states the detail " + detail + " in the log: " + logged);
                    }
                });
        }
    }

    @Test
    @Tag("fmuc-R71")
    public void testReasonsWithDetailsAreShownWithTheirDetails() {
        assertAll(
            () -> assertEquals("A presence came back with the error 'remote-server-not-found'.", shown(FMUCCause.returnedWithError("presence", "remote-server-not-found")), "an error that came back names what came back and the condition"),
            () -> assertEquals("A probe came back with the error 'remote-server-timeout'.", shown(FMUCCause.returnedWithError("probe", "remote-server-timeout")), "a probe that came back is named as such"),
            () -> assertEquals("The room to federate with was changed to orchard@rooms.north.example.", shown(FMUCCause.outboundPeerChanged("orchard@rooms.north.example")), "a changed outbound peer names the new one"),
            () -> assertEquals("The join request was refused: No entry", shown(FMUCCause.refused("No entry")), "a refusal shows the reason that the other room gave"),
            () -> assertEquals("The join request was refused.", shown(FMUCCause.refused(" ")), "a refusal without a reason says only that"),
            () -> assertEquals("The answer to the join request announced more than 1000 occupants.", shown(FMUCCause.tooManyOccupants(1000)), "the limit of occupants is shown"),
            () -> assertEquals("More than 100 live stanzas arrived during the join.", shown(FMUCCause.tooManyLiveStanzas(100)), "the limit of live stanzas is shown"));
    }

    @Test
    @Tag("fmuc-R71")
    public void testTheLogStatesTheCausesAsBefore() {
        assertAll(
            () -> assertEquals("a probe was not answered within the probe timeout", FMUCCause.PROBE_TIMEOUT.toString(), "a cause without details is stated as a phrase"),
            () -> assertEquals("a presence came back with the error 'remote-server-not-found'", FMUCCause.returnedWithError("presence", "remote-server-not-found").toString(), "an error that came back names what came back and the condition"),
            () -> assertEquals("refused: No entry", FMUCCause.refused("No entry").toString(), "a refusal states the reason that the other room gave"),
            () -> assertEquals("refused", FMUCCause.refused(null).toString(), "a refusal without a reason says only that"),
            () -> assertEquals("refused: 100%s {0}", FMUCCause.refused("100%s {0}").toString(), "the other room's reason is stated as it is, never read as a pattern"));
    }

    @Test
    @Tag("fmuc-R71")
    public void testRefusalReasonThatLooksLikeAnotherReasonIsShownAsTheOtherRoomGaveIt() {
        // Arrange: the other room gives, as its reason, the text of one of this server's own reasons.
        final FMUCCause cause = FMUCCause.refused(FMUCCause.STOPPED_BY_ADMINISTRATOR.toString());

        // Assert
        assertAll(
            () -> assertEquals(FMUCCause.Kind.REFUSED_WITH_REASON, cause.kind(), "the cause is still a refusal"),
            () -> assertEquals(List.of(FMUCCause.STOPPED_BY_ADMINISTRATOR.toString()), cause.parameters(), "the other room's reason is a detail of the refusal"));
    }

    @Test
    @Tag("fmuc-R71")
    public void testEveryKindWithoutDetailsHasAConstantOfTheSameName() throws Exception {
        for (final FMUCCause.Kind kind : FMUCCause.Kind.values()) {
            if (kind.arity() == 0) {
                final Field field = FMUCCause.class.getDeclaredField(kind.name());
                assertTrue(Modifier.isStatic(field.getModifiers()) && Modifier.isFinal(field.getModifiers()), kind + " is a constant");
                assertEquals(kind, ((FMUCCause) field.get(null)).kind(), "the constant " + kind + " is of the kind of its name");
            }
        }
    }

    @Test
    @Tag("fmuc-R71")
    public void testACauseWithTheWrongNumberOfDetailsIsRefused() {
        assertAll(
            () -> assertThrows(IllegalArgumentException.class, () -> FMUCCause.of(FMUCCause.Kind.PROBE_TIMEOUT, "extra"), "a kind without details takes none"),
            () -> assertThrows(IllegalArgumentException.class, () -> FMUCCause.of(FMUCCause.Kind.RETURNED_WITH_ERROR, "presence"), "a kind with two details needs both"),
            () -> assertThrows(NullPointerException.class, () -> FMUCCause.of(FMUCCause.Kind.REFUSED_WITH_REASON, (String) null), "a detail is never null"));
    }

    @Test
    @Tag("fmuc-R71")
    public void testCauseSurvivesSerialisation() throws Exception {
        for (final FMUCCause.Kind kind : FMUCCause.Kind.values()) {
            final FMUCCause cause = sample(kind);
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
                out.writeObject(cause);
            }
            final FMUCCause copy;
            try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                copy = (FMUCCause) in.readObject();
            }
            assertAll(
                () -> assertEquals(cause, copy, kind + " survives serialisation: federation state holds only serialisable data"),
                () -> assertSame(kind, copy.kind(), "the kind of " + kind + " is the same constant after serialisation"));
        }
    }
}
