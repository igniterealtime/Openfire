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
import org.dom4j.QName;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.Role;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.DELAY_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.FMUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.MUC_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.MUC_USER_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.PING_NS;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.fmuc;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.fmucAttribute;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.fmucs;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.iq;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.item;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.message;
import static org.jivesoftware.openfire.muc.spi.FMUCTestHarness.presence;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests of {@link FMUCStanzas}: the wire format of the FMUC profile
 * (doc/plans/2026-11-28-fmuc-federated-muc-rework.md, "Wire format"), example by example, for what Openfire builds
 * and for what it reads.
 *
 * The rooms and users are those of the profile's examples: harbour@talk.south.example joins
 * orchard@rooms.north.example; Ada is in harbour and Ben in orchard.
 *
 * Each test is tagged with the rule that it proves ("fmuc-R7") and with any other rule that it cannot pass without
 * ("fmuc-needs-R26").
 *
 * @author Matthew Vivian
 */
public class FMUCStanzasTest
{
    private static final JID HARBOUR = new JID("harbour@talk.south.example");
    private static final JID ORCHARD = new JID("orchard@rooms.north.example");
    private static final JID ADA = new JID("ada@south.example/laptop");
    private static final Instant NOW = Instant.parse("2026-11-28T10:15:30.120Z");
    private static final String XEP_0082_WITH_MILLISECONDS = "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z";
    private static final String UUID_1 = "6f1c2a9e-4b7d-4c1a-9e52-0d3b8a7f1c46";

    private static Presence adasOwnPresence() {
        return presence("<presence from='harbour@talk.south.example/Ada'><show>away</show><status>Back soon</status>"
            + "<c xmlns='http://jabber.org/protocol/caps' hash='sha-1' node='https://example.org/client' ver='abc'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item jid='ada@south.example/laptop' affiliation='none' role='participant'/></x></presence>");
    }

    private static Presence buildJoinRequest(Instant sinceOrNull, boolean includeRealJid) {
        return FMUCStanzas.joinRequest(new JID("harbour@talk.south.example/Ada"), new JID("orchard@rooms.north.example/Ada"),
            adasOwnPresence(), ADA, NOW, sinceOrNull, includeRealJid);
    }

    // --- What Openfire builds ---------------------------------------------------------------------------------------

    @Test
    @Tag("fmuc-R7")
    public void testJoinRequestIsAddressedFromTheOccupantToTheSameNicknameInThePeerRoom() {
        final Presence request = buildJoinRequest(null, true);

        assertAll(
            () -> assertEquals(new JID("harbour@talk.south.example/Ada"), request.getFrom(), "a join request must come from the occupant's address in the local room"),
            () -> assertEquals(new JID("orchard@rooms.north.example/Ada"), request.getTo(), "a join request must go to the same nickname in the peer room"),
            () -> assertNull(request.getType(), "a join request must be an available presence"));
    }

    @Test
    @Tag("fmuc-R7")
    public void testJoinRequestCarriesTheMucElementTheItemAndTheMarker() {
        // Act
        final Presence request = buildJoinRequest(null, true);

        // Assert
        final Element fmuc = fmuc(request);
        final Element item = item(request);
        assertAll(
            () -> assertNotNull(request.getChildElement("x", MUC_NS), "a join request must carry the 'muc' element that marks a join"),
            () -> assertEquals(1, fmucs(request).size(), "a join request must carry exactly one 'fmuc' element"),
            () -> assertEquals("ada@south.example/laptop", fmuc.attributeValue("from"), "the 'fmuc' element must name the user's real address"),
            () -> assertEquals("true", fmuc.attributeValue("initial"), "a join request must carry the first-join marker"),
            () -> assertEquals(1, request.getElement().elements(org.dom4j.QName.get("x", MUC_USER_NS)).size(), "a join request must carry exactly one 'muc#user' element"),
            () -> assertNotNull(item, "a join request must carry the 'muc#user' item"),
            () -> assertEquals("none", item.attributeValue("affiliation"), "the item must state the occupant's affiliation"),
            () -> assertEquals("participant", item.attributeValue("role"), "the item must state the occupant's role"));
    }

    @Test
    @Tag("fmuc-R7")
    public void testJoinRequestIsTheOccupantsOwnPresenceWithItsPayloads() {
        final Presence request = buildJoinRequest(null, true);

        assertAll(
            () -> assertEquals(Presence.Show.away, request.getShow(), "a join request must keep the 'show' of the occupant's own presence"),
            () -> assertEquals("Back soon", request.getStatus(), "a join request must keep the 'status' of the occupant's own presence"),
            () -> assertNotNull(request.getChildElement("c", "http://jabber.org/protocol/caps"), "a join request must keep the other payloads of the occupant's own presence"));
    }

    @Test
    @Tag("fmuc-R7")
    public void testJoinRequestLeavesTheOccupantsOwnPresenceUnchanged() {
        final Presence own = adasOwnPresence();
        final String before = own.toXML();

        FMUCStanzas.joinRequest(new JID("harbour@talk.south.example/Ada"), new JID("orchard@rooms.north.example/Ada"), own, ADA, NOW, null, true);

        assertEquals(before, own.toXML(), "building a join request must not modify the presence it is built from");
    }

    @Test
    @Tag("fmuc-R7")
    public void testJoinRequestIncludesTheRealAddressInTheItemWhenAllowed() {
        final Presence request = buildJoinRequest(null, true);

        assertEquals("ada@south.example/laptop", item(request).attributeValue("jid"), "the item must carry the real address when the room is not semi-anonymous");
    }

    @Test
    @Tag("fmuc-R7")
    public void testJoinRequestWithholdsTheRealAddressFromTheItemWhenNotAllowed() {
        final Presence request = buildJoinRequest(null, false);

        assertAll(
            () -> assertNull(item(request).attributeValue("jid"), "the item must not carry the real address when the room is semi-anonymous"),
            () -> assertEquals("ada@south.example/laptop", fmucAttribute(request, "from"), "the 'fmuc' element always carries the real address between nodes"));
    }

    @Test
    @Tag("fmuc-R7")
    @Tag("fmuc-needs-R26")
    public void testJoinRequestCarriesItsTimestampInUtcWithMilliseconds() {
        final Presence request = buildJoinRequest(null, true);

        final String stamp = fmucAttribute(request, "sync_stamp");
        assertAll(
            () -> assertNotNull(stamp, "a join request must carry 'sync_stamp'"),
            () -> assertTrue(stamp.matches(XEP_0082_WITH_MILLISECONDS), "'sync_stamp' must be XEP-0082 UTC with milliseconds, but was: " + stamp),
            () -> assertEquals(NOW, Instant.parse(stamp), "'sync_stamp' must be the time that the room accepted the presence"));
    }

    @Test
    @Tag("fmuc-R62")
    public void testJoinRequestAsksForHistorySinceTheGivenTime() {
        final Instant since = Instant.parse("2026-11-28T09:58:02Z");

        final Presence request = buildJoinRequest(since, true);

        final Element history = request.getChildElement("x", MUC_NS).element("history");
        assertAll(
            () -> assertNotNull(history, "a join request with a 'since' time must carry a 'history' element in its 'muc' element"),
            () -> assertEquals(since, Instant.parse(history.attributeValue("since")), "the 'history' element must ask for history since the given time"));
    }

    @Test
    @Tag("fmuc-R62")
    public void testJoinRequestWithoutSinceCarriesNoSince() {
        final Presence request = buildJoinRequest(null, true);

        // R7 has every request carry a 'history' element with 'maxstanzas', which the handler knows and this builder's
        // signature does not, so only the absence of 'since' is asserted here (see FMUCHandlerTest for 'maxstanzas').
        final Element history = request.getChildElement("x", MUC_NS).element("history");
        assertTrue(history == null || history.attribute("since") == null, "a join request without a 'since' time must not carry 'since'");
    }

    @Test
    @Tag("fmuc-R4")
    public void testRefusalGoesBetweenBareAddressesWithItsReason() {
        final Presence refusal = FMUCStanzas.reject(ORCHARD, HARBOUR, "This room does not permit harbour@talk.south.example to join it.");

        assertAll(
            () -> assertEquals(ORCHARD, refusal.getFrom(), "a refusal must come from the bare address of the room that refuses"),
            () -> assertEquals(HARBOUR, refusal.getTo(), "a refusal must go to the bare address of the room that asked"),
            () -> assertEquals(1, fmucs(refusal).size(), "a refusal must carry exactly one 'fmuc' element"),
            () -> assertNotNull(fmuc(refusal).element("reject"), "a refusal must carry a 'reject' element"),
            () -> assertEquals("This room does not permit harbour@talk.south.example to join it.", fmuc(refusal).elementText("reject"), "a refusal must carry its reason as text"));
    }

    @Test
    @Tag("fmuc-R50")
    public void testEndNoticeOfAJoinedNodeCarriesLeftAndStop() {
        final Presence notice = FMUCStanzas.endNotice(ORCHARD, HARBOUR, true);

        assertAll(
            () -> assertEquals(ORCHARD, notice.getFrom(), "an end notice must come from the bare address of the room"),
            () -> assertEquals(HARBOUR, notice.getTo(), "an end notice must go to the bare address of the peer room"),
            () -> assertNotNull(fmuc(notice).element("left"), "the end notice of a joined node must carry 'left', which the published XEP defines"),
            () -> assertNotNull(fmuc(notice).element("stop"), "every end notice must carry 'stop'"));
    }

    @Test
    @Tag("fmuc-R51")
    public void testEndNoticeOfAJoiningNodeCarriesStopOnly() {
        final Presence notice = FMUCStanzas.endNotice(HARBOUR, ORCHARD, false);

        assertAll(
            () -> assertEquals(HARBOUR, notice.getFrom(), "an end notice must come from the bare address of the room"),
            () -> assertEquals(ORCHARD, notice.getTo(), "an end notice must go to the bare address of the peer room"),
            () -> assertNotNull(fmuc(notice).element("stop"), "every end notice must carry 'stop'"),
            () -> assertNull(fmuc(notice).element("left"), "'left' is what a joined node says; a joining node must not send it"));
    }

    @Test
    @Tag("fmuc-R26")
    public void testEnrichedMessageNamesItsAuthorAndTheTimeItWasAccepted() {
        // Arrange
        final Message original = message("<message from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example' type='groupchat' id='m-9'><body>Hello from the south site</body></message>");

        // Act
        final Message enriched = FMUCStanzas.enrich(original, ADA, NOW, null);

        // Assert
        final String stamp = fmucAttribute(enriched, "sync_stamp");
        assertAll(
            () -> assertEquals(1, fmucs(enriched).size(), "an enriched stanza must carry exactly one 'fmuc' element"),
            () -> assertEquals("ada@south.example/laptop", fmucAttribute(enriched, "from"), "the 'fmuc' element must name the author's real address"),
            () -> assertNotNull(stamp, "the 'fmuc' element must carry 'sync_stamp'"),
            () -> assertTrue(stamp.matches(XEP_0082_WITH_MILLISECONDS), "'sync_stamp' must be XEP-0082 UTC with milliseconds, but was: " + stamp),
            () -> assertEquals(NOW, Instant.parse(stamp), "'sync_stamp' must be the given time"),
            () -> assertEquals("Hello from the south site", enriched.getBody(), "enriching must keep the body"),
            () -> assertEquals("m-9", enriched.getID(), "enriching must keep the 'id' attribute"),
            () -> assertEquals(original.getFrom(), enriched.getFrom(), "enriching must keep the sender"),
            () -> assertEquals(original.getTo(), enriched.getTo(), "enriching must keep the addressee"));
    }

    @Test
    @Tag("fmuc-R26")
    @Tag("fmuc-R28")
    @Tag("fmuc-R44")
    public void relayedMessageCarriesNoStanzaIdOrOccupantId() {
        // Arrange: a message as the room holds it, with the identifiers that the room gave it for its own users.
        final Message original = message("<message from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example' type='groupchat' id='m-71'><body>Is anyone from the south site here?</body>"
            + "<stanza-id xmlns='urn:xmpp:sid:0' by='orchard@rooms.north.example' id='6f1c2a9e-4b7d-4c1a-9e52-0d3b8a7f1c46'/>"
            + "<occupant-id xmlns='urn:xmpp:occupant-id:0' id='Q7s0nK2m'/></message>");

        // Act
        final Message enriched = FMUCStanzas.enrich(original, ADA, NOW, "6f1c2a9e-4b7d-4c1a-9e52-0d3b8a7f1c46");

        // Assert
        assertAll(
            () -> assertNull(enriched.getElement().element(QName.get("stanza-id", "urn:xmpp:sid:0")), "a relayed message must not carry the stanza-id of the room that sends it: the receiving room adds its own"),
            () -> assertNull(enriched.getElement().element(QName.get("occupant-id", "urn:xmpp:occupant-id:0")), "a relayed message must not carry the occupant-id that the sending room gave its author: the receiving room adds its own"),
            () -> assertEquals("6f1c2a9e-4b7d-4c1a-9e52-0d3b8a7f1c46", fmucAttribute(enriched, "origin_id"), "the identity of the message travels as 'origin_id', whatever is stripped"),
            () -> assertEquals("Is anyone from the south site here?", enriched.getBody(), "the body must be kept"),
            () -> assertNotNull(original.getElement().element(QName.get("stanza-id", "urn:xmpp:sid:0")), "the original must keep its stanza-id"));
    }

    @Test
    @Tag("fmuc-R26")
    @Tag("fmuc-R44")
    public void relayedPresenceCarriesNoOccupantId() {
        // Arrange
        final Presence original = presence("<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'><status>In a meeting</status>"
            + "<occupant-id xmlns='urn:xmpp:occupant-id:0' id='Q7s0nK2m'/></presence>");

        // Act
        final Presence enriched = FMUCStanzas.enrich(original, ADA, NOW, null);

        // Assert
        assertAll(
            () -> assertNull(enriched.getElement().element(QName.get("occupant-id", "urn:xmpp:occupant-id:0")), "a relayed presence must not carry the occupant-id that the sending room gave its occupant: the receiving room adds its own"),
            () -> assertEquals("In a meeting", enriched.getStatus(), "the status must be kept"),
            () -> assertNotNull(original.getElement().element(QName.get("occupant-id", "urn:xmpp:occupant-id:0")), "the original must keep its occupant-id"));
    }

    @Test
    @Tag("fmuc-R85")
    public void listedPresenceExtensionIsNotRelayed() {
        // Arrange: a presence with entity capabilities, an avatar hash and an extension that is not listed.
        final Presence original = presence("<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'><status>In a meeting</status>"
            + "<c xmlns='http://jabber.org/protocol/caps' hash='sha-1' node='https://client.example' ver='QgayPKawpkPSDYmwT/WM94uAlu0='/>"
            + "<x xmlns='vcard-temp:x:update'><photo>b1a7ff3d0c</photo></x>"
            + "<x xmlns='urn:example:unlisted'/></presence>");

        // Act
        final Presence relayed = FMUCStanzas.withoutListedExtensions(original, "http://jabber.org/protocol/caps, {vcard-temp:x:update}x");

        // Assert
        assertAll(
            () -> assertNull(relayed.getElement().element(QName.get("c", "http://jabber.org/protocol/caps")), "an extension listed by its namespace must not be relayed"),
            () -> assertNull(relayed.getElement().element(QName.get("x", "vcard-temp:x:update")), "an extension listed by its namespace and element name must not be relayed"),
            () -> assertNotNull(relayed.getElement().element(QName.get("x", "urn:example:unlisted")), "an extension that is not listed must be relayed"),
            () -> assertEquals("In a meeting", relayed.getStatus(), "the status must be kept"),
            () -> assertNotNull(original.getElement().element(QName.get("c", "http://jabber.org/protocol/caps")), "the original must keep its extensions"));
    }

    @Test
    @Tag("fmuc-R85")
    public void listedElementNameOnlyStripsThatElementOfTheNamespace() {
        // Arrange
        final Presence original = presence("<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'>"
            + "<x xmlns='urn:example:pair'/><y xmlns='urn:example:pair'/></presence>");

        // Act
        final Presence relayed = FMUCStanzas.withoutListedExtensions(original, "{urn:example:pair}x");

        // Assert
        assertAll(
            () -> assertNull(relayed.getElement().element(QName.get("x", "urn:example:pair")), "the listed element must not be relayed"),
            () -> assertNotNull(relayed.getElement().element(QName.get("y", "urn:example:pair")), "another element of the same namespace must be relayed"));
    }

    @Test
    @Tag("fmuc-R85")
    public void emptySettingRelaysPresenceUnchanged() {
        // Arrange
        final Presence original = presence("<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'><status>In a meeting</status>"
            + "<c xmlns='http://jabber.org/protocol/caps' hash='sha-1' node='https://client.example' ver='QgayPKawpkPSDYmwT/WM94uAlu0='/></presence>");

        // Act
        final Presence unset = FMUCStanzas.withoutListedExtensions(original, null);
        final Presence empty = FMUCStanzas.withoutListedExtensions(original, "");
        final Presence blank = FMUCStanzas.withoutListedExtensions(original, " , ,");

        // Assert
        assertAll(
            () -> assertEquals(original.toXML(), unset.toXML(), "a setting that is not set must leave the presence as it is"),
            () -> assertEquals(original.toXML(), empty.toXML(), "an empty setting must leave the presence as it is"),
            () -> assertEquals(original.toXML(), blank.toXML(), "a setting with no entries must leave the presence as it is"));
    }

    @Test
    @Tag("fmuc-R85")
    public void federationAndRoomElementsAreNeverStripped() {
        // Arrange: a presence that carries what the federation depends on, listed by mistake.
        final Presence original = presence("<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='member' role='participant'/></x>"
            + "<x xmlns='" + MUC_NS + "'/>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ada@example.org/laptop'/></presence>");

        // Act
        final Presence relayed = FMUCStanzas.withoutListedExtensions(original, MUC_USER_NS + "," + MUC_NS + "," + FMUC_NS);

        // Assert
        assertEquals(original.toXML(), relayed.toXML(), "the elements of the room and of the federation must be relayed whatever the setting lists");
    }

    @Test
    @Tag("fmuc-R85")
    public void messagesAreNotAffectedByThePresenceSetting() {
        // Arrange
        final Message original = message("<message from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example' type='groupchat'><body>Hello</body>"
            + "<active xmlns='http://jabber.org/protocol/chatstates'/></message>");

        // Act
        final Message relayed = FMUCStanzas.withoutListedExtensions(original, "http://jabber.org/protocol/chatstates");

        // Assert
        assertEquals(original.toXML(), relayed.toXML(), "the setting lists presence extensions only: a message must be relayed as it is");
    }

    @Test
    @Tag("fmuc-R26")
    public void testEnrichingLeavesTheOriginalStanzaUnchanged() {
        final Message original = message("<message from='harbour@talk.south.example/Ada' type='groupchat' id='m-9'><body>Hello</body></message>");

        FMUCStanzas.enrich(original, ADA, NOW, UUID_1);

        assertTrue(fmucs(original).isEmpty(), "enriching must work on a copy: the stanza that local occupants are sent must not gain an 'fmuc' element");
    }

    @Test
    @Tag("fmuc-R26")
    public void testEnrichingReplacesAnFmucElementThatIsAlreadyThere() {
        final Message original = message("<message from='harbour@talk.south.example/Ben' type='groupchat' id='m-9'><body>Hello</body>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk' sync_stamp='2026-11-28T10:00:00.000Z'/></message>");

        final Message enriched = FMUCStanzas.enrich(original, new JID("ben@north.example/desk"), NOW, null);

        assertAll(
            () -> assertEquals(1, fmucs(enriched).size(), "a stanza must never leave with two 'fmuc' elements"),
            () -> assertEquals(NOW, Instant.parse(fmucAttribute(enriched, "sync_stamp")), "the 'fmuc' element must carry the new time, not the one it arrived with"));
    }

    @Test
    @Tag("fmuc-R28")
    public void testEnrichedMessageCarriesItsIdentity() {
        final Message original = message("<message from='harbour@talk.south.example/Ada' type='groupchat' id='m-9'><body>Hello</body></message>");

        final Message enriched = FMUCStanzas.enrich(original, ADA, NOW, UUID_1);

        assertEquals(UUID_1, fmucAttribute(enriched, "origin_id"), "the identity of a message must travel as 'origin_id' of the 'fmuc' element");
    }

    @Test
    @Tag("fmuc-R28")
    public void testEnrichedMessageWithoutIdentityHasNoOriginId() {
        final Message original = message("<message from='harbour@talk.south.example/Ada' type='groupchat' id='m-9'><body>Hello</body></message>");

        final Message enriched = FMUCStanzas.enrich(original, ADA, NOW, null);

        assertNull(fmucAttribute(enriched, "origin_id"), "a message for which the room has no identity must be sent without 'origin_id'");
    }

    @Test
    @Tag("fmuc-R19")
    public void testEnrichedPresenceNamesItsAuthorAndKeepsItsPayloads() {
        final Presence original = presence("<presence from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example/Ada'><show>dnd</show>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant'/></x></presence>");

        final Presence enriched = FMUCStanzas.enrich(original, ADA, NOW, null);

        assertAll(
            () -> assertEquals(1, fmucs(enriched).size(), "an enriched presence must carry exactly one 'fmuc' element"),
            () -> assertEquals("ada@south.example/laptop", fmucAttribute(enriched, "from"), "the 'fmuc' element must name the user's real address"),
            () -> assertNull(fmucAttribute(enriched, "origin_id"), "a presence has no identity"),
            () -> assertEquals(Presence.Show.dnd, enriched.getShow(), "enriching must keep the payloads of the presence"));
    }

    @Test
    @Tag("fmuc-R11")
    public void testStrippingRemovesEveryFmucElementAndNothingElse() {
        final Message original = message("<message from='orchard@rooms.north.example/Ben' type='groupchat' id='m-71'><body>Hi</body>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk'/><fmuc xmlns='" + FMUC_NS + "' from='x@north.example/y'/></message>");

        final Message stripped = FMUCStanzas.strip(original);

        assertAll(
            () -> assertTrue(fmucs(stripped).isEmpty(), "no 'fmuc' element may be passed through to local clients"),
            () -> assertEquals("Hi", stripped.getBody(), "stripping must keep the body"),
            () -> assertEquals("m-71", stripped.getID(), "stripping must keep the 'id' attribute"),
            () -> assertEquals(2, fmucs(original).size(), "stripping must work on a copy"));
    }

    @Test
    @Tag("fmuc-R54")
    public void testProbeIsAPingBetweenBareAddressesWithoutFmucElement() {
        // Act
        final IQ probe = FMUCStanzas.probe(HARBOUR, ORCHARD, "fmuc-probe-41");

        // Assert
        assertAll(
            () -> assertEquals(IQ.Type.get, probe.getType(), "a probe must be an IQ request"),
            () -> assertEquals(HARBOUR, probe.getFrom(), "a probe must come from the bare address of the room"),
            () -> assertEquals(ORCHARD, probe.getTo(), "a probe must go to the bare address of the peer room"),
            () -> assertEquals("fmuc-probe-41", probe.getID(), "a probe must carry the given identifier"),
            () -> assertNotNull(probe.getChildElement(), "a probe must carry a 'ping' element"),
            () -> assertEquals("ping", probe.getChildElement().getName(), "a probe must be an XMPP Ping"),
            () -> assertEquals(PING_NS, probe.getChildElement().getNamespaceURI(), "a probe must be an XMPP Ping"),
            () -> assertFalse(probe.toXML().contains(FMUC_NS), "a probe must not carry an 'fmuc' element"));
    }

    @Test
    @Tag("fmuc-R24")
    public void testCollisionIsAPresenceErrorWithConflictThatKeepsTheFmucElement() {
        // Arrange
        final Presence refused = presence("<presence from='orchard@rooms.north.example/Cy' to='harbour@talk.south.example'><show>away</show>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='cy@north.example/phone' sync_stamp='2026-11-28T10:20:00.000Z'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant' jid='cy@north.example/phone'/></x></presence>");

        // Act
        final Presence collision = FMUCStanzas.collision(refused, new JID("harbour@talk.south.example/Cy"), ORCHARD);

        // Assert
        assertAll(
            () -> assertEquals(Presence.Type.error, collision.getType(), "a collision must be returned as a presence error"),
            () -> assertEquals(new JID("harbour@talk.south.example/Cy"), collision.getFrom(), "a collision must come from the refused nickname in the local room"),
            () -> assertEquals(ORCHARD, collision.getTo(), "a collision must go to the bare address of the room that announced the occupant"),
            () -> assertNotNull(collision.getError(), "a collision must carry an error"),
            () -> assertEquals(PacketError.Condition.conflict, collision.getError().getCondition(), "a collision must carry the condition 'conflict'"),
            () -> assertEquals(1, fmucs(collision).size(), "a collision must keep the 'fmuc' element of the refused presence"),
            () -> assertEquals("cy@north.example/phone", fmucAttribute(collision, "from"), "a collision must name the refused user, so that its node can find the occupant"));
    }

    // --- The two keys by which a message is recognised (R28) --------------------------------------------------------

    private static Message benSays(String from, String id, String body, String originId) {
        return message("<message from='" + from + "' type='groupchat'" + (id == null ? "" : " id='" + id + "'") + "><body>" + body + "</body>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk'" + (originId == null ? "" : " origin_id='" + originId + "'") + "/></message>");
    }

    @Test
    @Tag("fmuc-R28")
    public void testFirstKeyIsTheOriginIdWhenItIsAUuid() {
        final Optional<String> key = FMUCStanzas.originId(benSays("orchard@rooms.north.example/Ben", "m-71", "Hi", UUID_1));

        assertEquals(Optional.of(UUID_1), key, "the first key of a message must be its 'origin_id'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"m-71", "", "6f1c2a9e-4b7d-4c1a-9e52", "not a uuid", "6f1c2a9e4b7d4c1a9e520d3b8a7f1c46zz"})
    @Tag("fmuc-R28")
    public void testOriginIdThatIsNotAUuidIsTreatedAsAbsent(String originId) {
        final Optional<String> key = FMUCStanzas.originId(benSays("orchard@rooms.north.example/Ben", "m-71", "Hi", originId));

        assertEquals(Optional.empty(), key, "an 'origin_id' that is not in the form of a UUID must be treated as absent: " + originId);
    }

    @Test
    @Tag("fmuc-R28")
    public void testMessageWithoutOriginIdHasNoFirstKey() {
        assertAll(
            () -> assertEquals(Optional.empty(), FMUCStanzas.originId(benSays("orchard@rooms.north.example/Ben", "m-71", "Hi", null)), "a message without 'origin_id' must have no first key"),
            () -> assertEquals(Optional.empty(), FMUCStanzas.originId(message("<message type='groupchat' id='m-1'><body>Hi</body></message>")), "a message without 'fmuc' element must have no first key"));
    }

    @Test
    @Tag("fmuc-R28")
    public void testSecondKeyIsTheSameForTheSameNicknameIdAndBody() {
        final Optional<String> live = FMUCStanzas.fallbackKey(benSays("orchard@rooms.north.example/Ben", "m-71", "Is anyone here?", null));
        final Optional<String> again = FMUCStanzas.fallbackKey(benSays("orchard@rooms.north.example/Ben", "m-71", "Is anyone here?", UUID_1));

        assertAll(
            () -> assertTrue(live.isPresent(), "a message with an 'id' attribute must have a second key"),
            () -> assertEquals(live, again, "the second key must not depend on whether the message carries 'origin_id'"));
    }

    @Test
    @Tag("fmuc-R28")
    public void testSecondKeyDoesNotDependOnTheRoomOrTheAuthorsAddress() {
        final Optional<String> asSentByTheNode = FMUCStanzas.fallbackKey(benSays("orchard@rooms.north.example/Ben", "m-71", "Is anyone here?", null));
        final Message asStoredLocally = message("<message from='harbour@talk.south.example/Ben' type='groupchat' id='m-71'><body>Is anyone here?</body></message>");

        assertEquals(asSentByTheNode, FMUCStanzas.fallbackKey(asStoredLocally), "the second key is the nickname, the 'id' attribute and the body: the author's address and the room are no part of it");
    }

    @Test
    @Tag("fmuc-R28")
    public void testSecondKeyDiffersWhenNicknameIdOrBodyDiffers() {
        final Optional<String> key = FMUCStanzas.fallbackKey(benSays("orchard@rooms.north.example/Ben", "m-71", "Hi", null));

        assertAll(
            () -> assertNotEquals(key, FMUCStanzas.fallbackKey(benSays("orchard@rooms.north.example/Bea", "m-71", "Hi", null)), "another nickname must give another key"),
            () -> assertNotEquals(key, FMUCStanzas.fallbackKey(benSays("orchard@rooms.north.example/Ben", "m-72", "Hi", null)), "another 'id' attribute must give another key"),
            () -> assertNotEquals(key, FMUCStanzas.fallbackKey(benSays("orchard@rooms.north.example/Ben", "m-71", "Ho", null)), "another body must give another key"));
    }

    @Test
    @Tag("fmuc-R28")
    public void testSecondKeyKeepsNicknameIdAndBodyApart() {
        final Optional<String> first = FMUCStanzas.fallbackKey(benSays("orchard@rooms.north.example/Be", "nm-1", "Hi", null));
        final Optional<String> second = FMUCStanzas.fallbackKey(benSays("orchard@rooms.north.example/Ben", "m-1", "Hi", null));
        final Optional<String> third = FMUCStanzas.fallbackKey(benSays("orchard@rooms.north.example/Ben", "m-", "1Hi", null));

        assertAll(
            () -> assertNotEquals(first, second, "moving a character from the 'id' attribute to the nickname must give another key"),
            () -> assertNotEquals(second, third, "moving a character from the 'id' attribute to the body must give another key"));
    }

    @Test
    @Tag("fmuc-R28")
    public void testMessageWithoutIdHasNoSecondKey() {
        final Optional<String> key = FMUCStanzas.fallbackKey(benSays("orchard@rooms.north.example/Ben", null, "Hi", null));

        assertEquals(Optional.empty(), key, "a message without an 'id' attribute must have no second key, so that it is always new");
    }

    // --- What Openfire reads ----------------------------------------------------------------------------------------

    private static FMUCStanzas.Parsed parse(String xml) {
        return FMUCStanzas.parse(FMUCTestHarness.parse(xml), NOW);
    }

    private static final String JOIN_REQUEST = "<presence from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example/Ada'><show>away</show>"
        + "<fmuc xmlns='" + FMUC_NS + "' from='ada@south.example/laptop' initial='true' sync_stamp='2026-11-28T10:15:30.120Z'/>"
        + "<x xmlns='" + MUC_NS + "'><history since='2026-11-28T09:58:02.000Z'/></x>"
        + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant' jid='ada@south.example/laptop'/></x></presence>";

    @Test
    @Tag("fmuc-R7")
    public void testParsesTheJoinRequestOfTheProfile() {
        final FMUCStanzas.Parsed parsed = parse(JOIN_REQUEST);

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.JOIN_REQUEST, parsed.kind(), "a presence with the 'muc' element must be read as a join request"),
            () -> assertEquals(HARBOUR, parsed.peer(), "the peer must be the bare address of the room that sent the stanza"),
            () -> assertEquals(ADA, parsed.author(), "the author must be taken from the 'from' of the 'fmuc' element"),
            () -> assertEquals("Ada", parsed.nickname(), "the nickname must be the resource of the stanza's 'from' address"),
            () -> assertEquals(Role.participant, parsed.role(), "the announced role must be read"),
            () -> assertEquals(Affiliation.none, parsed.affiliation(), "the announced affiliation must be read"),
            () -> assertNull(parsed.malformedReason(), "a well-formed stanza must have no reason for being malformed"));
    }

    @Test
    @Tag("fmuc-R15")
    public void testParsesTheFirstJoinMarker() {
        assertTrue(parse(JOIN_REQUEST).initial(), "initial='true' must be read as the first-join marker");
    }

    @Test
    @Tag("fmuc-R16")
    public void testParsesAJoinRequestWithoutTheMarker() {
        final FMUCStanzas.Parsed parsed = parse("<presence from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example/Ada'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ada@south.example/laptop'/><x xmlns='" + MUC_NS + "'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant'/></x></presence>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.JOIN_REQUEST, parsed.kind(), "a join request of the published XEP, without marker, must be read as a join request"),
            () -> assertFalse(parsed.initial(), "a join request without the attribute must not be read as carrying the marker"));
    }

    @Test
    @Tag("fmuc-R35")
    public void testParsesTheHistoryRequestOfAJoinRequest() {
        final FMUCStanzas.Parsed parsed = parse(JOIN_REQUEST);

        assertAll(
            () -> assertNotNull(parsed.history(), "the 'history' element of a join request must be read"),
            () -> assertEquals(Instant.parse("2026-11-28T09:58:02Z"), parsed.history().getSince().toInstant(), "'since' of the 'history' element must be read"));
    }

    @Test
    @Tag("fmuc-R35")
    public void testParsesTheLimitsOfAHistoryRequest() {
        final FMUCStanzas.Parsed parsed = parse("<presence from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example/Ada'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ada@south.example/laptop' initial='true'/><x xmlns='" + MUC_NS + "'><history maxstanzas='3' maxchars='500' seconds='120'/></x>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant'/></x></presence>");

        assertAll(
            () -> assertNotNull(parsed.history(), "the 'history' element of a join request must be read"),
            () -> assertEquals(3, parsed.history().getMaxStanzas(), "'maxstanzas' must be read"),
            () -> assertEquals(500, parsed.history().getMaxChars(), "'maxchars' must be read"),
            () -> assertEquals(120, parsed.history().getSeconds(), "'seconds' must be read"));
    }

    @Test
    @Tag("fmuc-R13")
    public void testParsesARefusalWithItsText() {
        final FMUCStanzas.Parsed parsed = parse("<presence from='orchard@rooms.north.example' to='harbour@talk.south.example'>"
            + "<fmuc xmlns='" + FMUC_NS + "'><reject>This room does not permit harbour@talk.south.example to join it.</reject></fmuc></presence>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.REJECT, parsed.kind(), "a presence whose 'fmuc' element holds 'reject' must be read as a refusal"),
            () -> assertEquals(ORCHARD, parsed.peer(), "the peer must be the room that refused"),
            () -> assertEquals("This room does not permit harbour@talk.south.example to join it.", parsed.text(), "the text of a refusal must be read"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"<left/><stop/>", "<stop/>", "<left/>"})
    @Tag("fmuc-R52")
    public void testParsesEndNotices(String children) {
        final FMUCStanzas.Parsed parsed = parse("<presence from='orchard@rooms.north.example' to='harbour@talk.south.example'><fmuc xmlns='" + FMUC_NS + "'>" + children + "</fmuc></presence>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.END_NOTICE, parsed.kind(), "a presence between bare addresses whose 'fmuc' element holds " + children + " must be read as an end notice"),
            () -> assertEquals(ORCHARD, parsed.peer(), "the peer must be the room that sent the notice"));
    }

    @Test
    @Tag("fmuc-R18")
    public void testParsesAnAvailablePresenceOfAnOccupant() {
        // Act
        final FMUCStanzas.Parsed parsed = parse("<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'><status>In a meeting</status>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk' sync_stamp='2026-11-28T10:15:30.410Z'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='owner' role='moderator' jid='ben@north.example/desk'/></x></presence>");

        // Assert
        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.PRESENCE_AVAILABLE, parsed.kind(), "an available presence without the 'muc' element must be read as an occupant's presence"),
            () -> assertEquals(ORCHARD, parsed.peer(), "the peer must be the bare address of the room that sent the stanza"),
            () -> assertEquals(new JID("ben@north.example/desk"), parsed.author(), "the author must be taken from the 'from' of the 'fmuc' element"),
            () -> assertEquals("Ben", parsed.nickname(), "the nickname must be the resource of the stanza's 'from' address"),
            () -> assertEquals(Role.moderator, parsed.role(), "the announced role must be read"),
            () -> assertEquals(Affiliation.owner, parsed.affiliation(), "the announced affiliation must be read"),
            () -> assertFalse(parsed.initial(), "a presence without the marker must not be read as carrying it"));
    }

    @Test
    @Tag("fmuc-R49")
    public void testParsesTheTimestampOfAPresence() {
        final FMUCStanzas.Parsed parsed = parse("<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk' sync_stamp='2026-11-28T10:15:30.410Z'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='owner' role='moderator'/></x></presence>");

        assertEquals(Instant.parse("2026-11-28T10:15:30.410Z"), parsed.stamp(), "'sync_stamp' of a presence must be read");
    }

    @Test
    @Tag("fmuc-R18")
    public void testParsesAnUnavailablePresenceOfAnOccupant() {
        final FMUCStanzas.Parsed parsed = parse("<presence from='orchard@rooms.north.example/Cy' to='harbour@talk.south.example' type='unavailable'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='cy@north.example/phone' sync_stamp='2026-11-28T10:30:00.000Z'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='none'/></x></presence>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.PRESENCE_UNAVAILABLE, parsed.kind(), "an unavailable presence must be read as a leave"),
            () -> assertEquals(new JID("cy@north.example/phone"), parsed.author(), "the author must be taken from the 'from' of the 'fmuc' element"),
            () -> assertEquals("Cy", parsed.nickname(), "the nickname must be the resource of the stanza's 'from' address"));
    }

    @Test
    @Tag("fmuc-R20")
    public void testParsesAnUnavailablePresenceWithStatus303AsANicknameChange() {
        final FMUCStanzas.Parsed parsed = parse("<presence from='orchard@rooms.north.example/Cy' to='harbour@talk.south.example' type='unavailable'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='cy@north.example/phone'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant' nick='Cyrus'/><status code='303'/></x></presence>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.NICK_CHANGE, parsed.kind(), "an unavailable presence with status code 303 must be read as a nickname change"),
            () -> assertEquals("Cy", parsed.nickname(), "the nickname must be the old one: the resource of the stanza's 'from' address"),
            () -> assertEquals(new JID("cy@north.example/phone"), parsed.author(), "the author must be taken from the 'from' of the 'fmuc' element"));
    }

    @Test
    @Tag("fmuc-R27")
    public void testParsesALiveMessage() {
        // Act
        final FMUCStanzas.Parsed parsed = parse("<message from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example' type='groupchat' id='m-9'>"
            + "<body>Hello from the south site</body><stanza-id xmlns='urn:xmpp:sid:0' by='harbour@talk.south.example' id='a2e7c5d0-8f31-4b6e-b2a4-7c9d1e0f3a58'/>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ada@south.example/laptop' sync_stamp='2026-11-28T10:22:05.300Z' origin_id='a2e7c5d0-8f31-4b6e-b2a4-7c9d1e0f3a58'/></message>");

        // Assert
        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.MESSAGE, parsed.kind(), "a groupchat message with a body must be read as a message"),
            () -> assertEquals(HARBOUR, parsed.peer(), "the peer must be the bare address of the room that sent the stanza"),
            () -> assertEquals(ADA, parsed.author(), "the author must be taken from the 'from' of the 'fmuc' element"),
            () -> assertEquals("Ada", parsed.nickname(), "the nickname must be the resource of the stanza's 'from' address"),
            () -> assertEquals(Instant.parse("2026-11-28T10:22:05.300Z"), parsed.stamp(), "'sync_stamp' must be read"),
            () -> assertFalse(parsed.delayed(), "a message without delayed-delivery element is live"));
    }

    @Test
    @Tag("fmuc-R28")
    public void testParsesTheIdentityOfAMessage() {
        final FMUCStanzas.Parsed parsed = parse("<message from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example' type='groupchat' id='m-9'><body>Hello</body>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ada@south.example/laptop' origin_id='" + UUID_1 + "'/></message>");

        assertEquals(UUID_1, parsed.originId(), "'origin_id' must be read as the identity of the message");
    }

    @Test
    @Tag("fmuc-R28")
    public void testParsingIgnoresAnOriginIdThatIsNotAUuid() {
        final FMUCStanzas.Parsed parsed = parse("<message from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example' type='groupchat' id='m-9'><body>Hello</body>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ada@south.example/laptop' origin_id='m-9'/></message>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.MESSAGE, parsed.kind(), "a message whose 'origin_id' is not a UUID is still a message"),
            () -> assertNull(parsed.originId(), "an 'origin_id' that is not in the form of a UUID must be treated as absent"));
    }

    @Test
    @Tag("fmuc-R36")
    public void testParsesAHistoryMessageWithItsOriginalTime() {
        final FMUCStanzas.Parsed parsed = parse("<message from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example' type='groupchat' id='m-71'>"
            + "<body>Is anyone from the south site here?</body>"
            + "<delay xmlns='" + DELAY_NS + "' from='orchard@rooms.north.example' stamp='2026-11-28T10:02:11.900Z'/>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk' sync_stamp='2026-11-28T10:02:11.900Z' origin_id='" + UUID_1 + "'/></message>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.MESSAGE, parsed.kind(), "a history message is a message"),
            () -> assertTrue(parsed.delayed(), "a message with a delayed-delivery element must be read as history"),
            () -> assertEquals(Instant.parse("2026-11-28T10:02:11.900Z"), parsed.delayStamp(), "the original time must be read from the delayed-delivery element"),
            () -> assertEquals(UUID_1, parsed.originId(), "the identity of a history message must be read"));
    }

    @Test
    @Tag("fmuc-R36")
    public void testParsesTheLegacyDelayElement() {
        final FMUCStanzas.Parsed parsed = parse("<message from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example' type='groupchat' id='m-71'>"
            + "<body>Hi</body><x xmlns='" + DELAY_NS + "' from='orchard@rooms.north.example' stamp='2026-11-28T10:02:11Z'/>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk'/></message>");

        assertAll(
            () -> assertTrue(parsed.delayed(), "the legacy delay element of the published XEP's examples (an 'x' element in the delay namespace) must mark a message as history too"),
            () -> assertEquals(Instant.parse("2026-11-28T10:02:11Z"), parsed.delayStamp(), "the original time must be read from the legacy delay element"));
    }

    @Test
    @Tag("fmuc-R32")
    public void testParsesALiveSubjectChange() {
        final FMUCStanzas.Parsed parsed = parse("<message from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example' type='groupchat'>"
            + "<subject>Site link trials, week 2</subject><fmuc xmlns='" + FMUC_NS + "' from='ada@south.example/laptop' sync_stamp='2026-11-28T10:23:00.000Z'/></message>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.SUBJECT, parsed.kind(), "a groupchat message with a subject and no body must be read as a subject change"),
            () -> assertEquals(ADA, parsed.author(), "the author must be taken from the 'from' of the 'fmuc' element"),
            () -> assertEquals("Ada", parsed.nickname(), "the nickname must be the resource of the stanza's 'from' address"),
            () -> assertFalse(parsed.delayed(), "a subject change without delayed-delivery element is live"));
    }

    @Test
    @Tag("fmuc-R33")
    public void testParsesTheTimeOfASubjectChange() {
        final FMUCStanzas.Parsed parsed = parse("<message from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example' type='groupchat'>"
            + "<subject>Site link trials, week 2</subject><fmuc xmlns='" + FMUC_NS + "' from='ada@south.example/laptop' sync_stamp='2026-11-28T10:23:00.000Z'/></message>");

        assertEquals(Instant.parse("2026-11-28T10:23:00Z"), parsed.stamp(), "the time at which a subject was set must be read from 'sync_stamp'");
    }

    @Test
    @Tag("fmuc-R33")
    public void testReadsTimesToTheMillisecondThatTheRoomStores() {
        // Arrange
        final String micros = "2026-11-28T10:23:00.123456Z";

        // Act
        final FMUCStanzas.Parsed parsed = parse("<message from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example' type='groupchat'>"
            + "<subject>Site link trials, week 2</subject><delay xmlns='" + DELAY_NS + "' from='harbour@talk.south.example' stamp='" + micros + "'/>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ada@south.example/laptop' sync_stamp='" + micros + "'/></message>");

        // Assert: the room stores a time to the millisecond, so a subject sent again with the same finer time must
        // compare as equal to the one it holds, not as later.
        assertAll(
            () -> assertEquals(Instant.parse("2026-11-28T10:23:00.123Z"), parsed.stamp(), "'sync_stamp' must be read to the millisecond"),
            () -> assertEquals(Instant.parse("2026-11-28T10:23:00.123Z"), parsed.delayStamp(), "a delay stamp must be read to the millisecond"));
    }

    @Test
    @Tag("fmuc-R10")
    public void testParsesTheSubjectThatCompletesAJoin() {
        final FMUCStanzas.Parsed parsed = parse("<message from='orchard@rooms.north.example' to='harbour@talk.south.example' type='groupchat'><subject>Site link trials</subject>"
            + "<delay xmlns='" + DELAY_NS + "' from='orchard@rooms.north.example' stamp='2026-11-27T16:40:00.000Z'/>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='orchard@rooms.north.example' sync_stamp='2026-11-27T16:40:00.000Z'/></message>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.SUBJECT, parsed.kind(), "the subject of a join answer must be read as a subject"),
            () -> assertEquals(ORCHARD, parsed.peer(), "the peer must be the room that sent the subject"),
            () -> assertNull(parsed.nickname(), "a subject from the bare address of the room names no occupant"),
            () -> assertTrue(parsed.delayed(), "the subject of a join answer carries a delayed-delivery element"),
            () -> assertNull(parsed.malformedReason(), "the subject of a join answer is well-formed"));
    }

    @Test
    @Tag("fmuc-R10")
    public void testParsesAnEmptySubjectAsASubject() {
        final FMUCStanzas.Parsed parsed = parse("<message from='orchard@rooms.north.example' to='harbour@talk.south.example' type='groupchat'><subject/>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='orchard@rooms.north.example'/></message>");

        assertEquals(FMUCStanzas.Kind.SUBJECT, parsed.kind(), "a joined node that has no subject sends an empty one, which must be read as a subject");
    }

    @Test
    @Tag("fmuc-R30")
    public void testParsesAPrivateMessage() {
        final FMUCStanzas.Parsed parsed = parse("<message from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example/Ben' type='chat'><body>A word in private</body>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ada@south.example/laptop' sync_stamp='2026-11-28T10:24:00.000Z'/></message>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.PRIVATE_MESSAGE, parsed.kind(), "a message addressed to one occupant must be read as a private message"),
            () -> assertEquals(HARBOUR, parsed.peer(), "the peer must be the bare address of the room that sent the stanza"),
            () -> assertEquals(ADA, parsed.author(), "the author must be taken from the 'from' of the 'fmuc' element"),
            () -> assertEquals("Ada", parsed.nickname(), "the nickname must be that of the sender"));
    }

    @Test
    @Tag("fmuc-R24")
    public void testParsesAReturnedCollision() {
        final FMUCStanzas.Parsed parsed = parse("<presence from='harbour@talk.south.example/Cy' to='orchard@rooms.north.example' type='error'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='cy@north.example/phone'/><error type='cancel'><conflict xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></presence>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.COLLISION, parsed.kind(), "a presence error with 'conflict' must be read as a collision"),
            () -> assertEquals(HARBOUR, parsed.peer(), "the peer must be the room that returned the collision"),
            () -> assertEquals(new JID("cy@north.example/phone"), parsed.author(), "the refused user must be taken from the 'fmuc' element"),
            () -> assertEquals("Cy", parsed.nickname(), "the nickname must be the refused one"),
            () -> assertEquals(PacketError.Condition.conflict, parsed.error(), "the condition must be read"));
    }

    @Test
    @Tag("fmuc-R55")
    public void testParsesAnErrorReturnedWithoutFmucElement() {
        final FMUCStanzas.Parsed parsed = parse("<message from='orchard@rooms.north.example' to='harbour@talk.south.example/Ada' type='error' id='m-9'><body>Hello</body>"
            + "<error type='cancel'><remote-server-not-found xmlns='urn:ietf:params:xml:ns:xmpp-stanzas'/></error></message>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.ERROR, parsed.kind(), "an error stanza must be read as an error, also without 'fmuc' element, which is how an undeliverable stanza comes back"),
            () -> assertEquals(ORCHARD, parsed.peer(), "the peer must be the room that the stanza was sent to"),
            () -> assertEquals(PacketError.Condition.remote_server_not_found, parsed.error(), "the condition must be read"));
    }

    @Test
    @Tag("fmuc-R31")
    public void testParsesAnIq() {
        final FMUCStanzas.Parsed parsed = parse("<iq from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example/Ben' type='get' id='v1'>"
            + "<vCard xmlns='vcard-temp'/><fmuc xmlns='" + FMUC_NS + "' from='ada@south.example/laptop'/></iq>");

        assertEquals(FMUCStanzas.Kind.IQ, parsed.kind(), "an IQ stanza must be read as an IQ");
    }

    // --- Malformed stanzas (R43) ------------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
        // no 'fmuc' element where one is required
        "<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'><x xmlns='http://jabber.org/protocol/muc#user'><item affiliation='none' role='participant'/></x></presence>",
        "<message from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example' type='groupchat' id='m-1'><body>Hi</body></message>",
        // more than one 'fmuc' element
        "<message from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example' type='groupchat' id='m-1'><body>Hi</body><fmuc xmlns='http://isode.com/protocol/fmuc' from='ben@north.example/desk'/><fmuc xmlns='http://isode.com/protocol/fmuc' from='ada@south.example/laptop'/></message>",
        "<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'><fmuc xmlns='http://isode.com/protocol/fmuc' from='ben@north.example/desk'/><fmuc xmlns='http://isode.com/protocol/fmuc' from='ben@north.example/desk'/></presence>",
        // 'fmuc from' missing
        "<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'><fmuc xmlns='http://isode.com/protocol/fmuc'/><x xmlns='http://jabber.org/protocol/muc#user'><item affiliation='none' role='participant'/></x></presence>",
        "<message from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example' type='groupchat' id='m-1'><body>Hi</body><fmuc xmlns='http://isode.com/protocol/fmuc'/></message>",
        "<presence from='harbour@talk.south.example/Ada' to='orchard@rooms.north.example/Ada'><fmuc xmlns='http://isode.com/protocol/fmuc' initial='true'/><x xmlns='http://jabber.org/protocol/muc'/></presence>",
        // 'fmuc from' not a valid address
        "<message from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example' type='groupchat' id='m-1'><body>Hi</body><fmuc xmlns='http://isode.com/protocol/fmuc' from='ben@@north.example'/></message>",
        "<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'><fmuc xmlns='http://isode.com/protocol/fmuc' from='@'/></presence>",
        "<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'><fmuc xmlns='http://isode.com/protocol/fmuc' from=''/></presence>",
        // not one of the forms of the wire format
        "<presence from='orchard@rooms.north.example' to='harbour@talk.south.example'><fmuc xmlns='http://isode.com/protocol/fmuc' from='ben@north.example/desk'/></presence>",
        "<message to='harbour@talk.south.example' type='groupchat' id='m-1'><body>Hi</body><fmuc xmlns='http://isode.com/protocol/fmuc' from='ben@north.example/desk'/></message>",
        "<presence to='harbour@talk.south.example'><fmuc xmlns='http://isode.com/protocol/fmuc' from='ben@north.example/desk'/></presence>"
    })
    @Tag("fmuc-R43")
    public void testStanzaThatIsNotInTheWireFormatIsMalformedWithAReason(String xml) {
        final FMUCStanzas.Parsed parsed = parse(xml);

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.MALFORMED, parsed.kind(), "this stanza is not one of the forms of the wire format and must be read as malformed: " + xml),
            () -> assertNotNull(parsed.malformedReason(), "a malformed stanza must come with the reason, for the log"),
            () -> assertFalse(parsed.malformedReason().isBlank(), "the reason for a malformed stanza must say something"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<presence from='orchard@rooms.north.example' to='harbour@talk.south.example'><fmuc xmlns='http://isode.com/protocol/fmuc'><reject>No.</reject></fmuc></presence>",
        "<presence from='orchard@rooms.north.example' to='harbour@talk.south.example'><fmuc xmlns='http://isode.com/protocol/fmuc'><left/></fmuc></presence>",
        "<message from='orchard@rooms.north.example' to='harbour@talk.south.example' type='groupchat'><subject>Trials</subject><delay xmlns='urn:xmpp:delay' stamp='2026-11-27T16:40:00.000Z'/><fmuc xmlns='http://isode.com/protocol/fmuc'/></message>"
    })
    @Tag("fmuc-R43")
    public void testFmucFromIsNotRequiredOnARefusalAnEndNoticeOrTheSubjectOfAJoin(String xml) {
        final FMUCStanzas.Parsed parsed = parse(xml);

        assertNotEquals(FMUCStanzas.Kind.MALFORMED, parsed.kind(), "'fmuc from' is not required on a refusal, an end notice or the subject at a join: " + xml);
    }

    @Test
    @Tag("fmuc-R43")
    public void testUnknownAttributesAndChildrenOfFmucAreIgnored() {
        final FMUCStanzas.Parsed parsed = parse("<message from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example' type='groupchat' id='m-1'><body>Hi</body>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk' priority='high' xmlns:other='urn:example:other' other:thing='1'><future/><other:thing/></fmuc></message>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.MESSAGE, parsed.kind(), "unknown attributes and child elements of 'fmuc' must be ignored"),
            () -> assertEquals(new JID("ben@north.example/desk"), parsed.author(), "the author must still be read"));
    }

    @Test
    @Tag("fmuc-R38")
    public void testAuthorIsTakenFromFmucFromWhateverTheItemSays() {
        final FMUCStanzas.Parsed withOtherJid = parse("<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk'/><x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant' jid='someone@else.example/x'/></x></presence>");
        final FMUCStanzas.Parsed withoutJid = parse("<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk'/><x xmlns='" + MUC_USER_NS + "'><item affiliation='none' role='participant'/></x></presence>");

        assertAll(
            () -> assertEquals(new JID("ben@north.example/desk"), withOtherJid.author(), "the author is always taken from 'fmuc from', never from the item's 'jid'"),
            () -> assertEquals(new JID("ben@north.example/desk"), withoutJid.author(), "the author is taken from 'fmuc from' when the item has no 'jid'"));
    }

    // --- Roles and affiliations (R47) -------------------------------------------------------------------------------

    private static FMUCStanzas.Parsed parseBenWithItem(String itemAttributes) {
        return parse("<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'><fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk'/>"
            + "<x xmlns='" + MUC_USER_NS + "'><item " + itemAttributes + "/></x></presence>");
    }

    @ParameterizedTest
    @ValueSource(strings = {"affiliation='none'", "affiliation='none' role='superuser'", "affiliation='none' role=''", "affiliation='none' role='none'"})
    @Tag("fmuc-R47")
    public void testMissingUnknownOrNoneRoleOnAnAvailablePresenceIsReadAsParticipant(String itemAttributes) {
        final FMUCStanzas.Parsed parsed = parseBenWithItem(itemAttributes);

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.PRESENCE_AVAILABLE, parsed.kind(), "a presence with an odd role is still a presence"),
            () -> assertEquals(Role.participant, parsed.role(), "a missing or unknown role, and role 'none' on an available presence, must be read as participant: " + itemAttributes));
    }

    @ParameterizedTest
    @ValueSource(strings = {"role='participant'", "role='participant' affiliation='superuser'", "role='participant' affiliation=''"})
    @Tag("fmuc-R47")
    public void testMissingOrUnknownAffiliationIsReadAsNone(String itemAttributes) {
        final FMUCStanzas.Parsed parsed = parseBenWithItem(itemAttributes);

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.PRESENCE_AVAILABLE, parsed.kind(), "a presence with an odd affiliation is still a presence"),
            () -> assertEquals(Affiliation.none, parsed.affiliation(), "a missing or unknown affiliation must be read as none: " + itemAttributes));
    }

    @Test
    @Tag("fmuc-R47")
    public void testPresenceWithoutItemIsReadAsParticipantWithoutAffiliation() {
        final FMUCStanzas.Parsed parsed = parse("<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'><fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk'/></presence>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.PRESENCE_AVAILABLE, parsed.kind(), "a presence without 'muc#user' item is still a presence"),
            () -> assertEquals(Role.participant, parsed.role(), "a missing role must be read as participant"),
            () -> assertEquals(Affiliation.none, parsed.affiliation(), "a missing affiliation must be read as none"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"moderator", "participant", "visitor"})
    @Tag("fmuc-R47")
    public void testKnownRolesAreReadAsAnnounced(String role) {
        final FMUCStanzas.Parsed parsed = parseBenWithItem("affiliation='member' role='" + role + "'");

        assertAll(
            () -> assertEquals(Role.valueOf(role), parsed.role(), "a known role must be read as announced"),
            () -> assertEquals(Affiliation.member, parsed.affiliation(), "a known affiliation must be read as announced"));
    }

    // --- Timestamps (R49) -------------------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"yesterday", "", "2026-13-45T99:00:00Z", "1764324930", "2026-11-28"})
    @Tag("fmuc-R49")
    public void testTimestampThatCannotBeParsedIsTreatedAsAbsent(String stamp) {
        final FMUCStanzas.Parsed parsed = parse("<message from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example' type='groupchat' id='m-1'><body>Hi</body>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk' sync_stamp='" + stamp + "'/></message>");

        assertAll(
            () -> assertEquals(FMUCStanzas.Kind.MESSAGE, parsed.kind(), "a 'sync_stamp' that cannot be parsed must not make the stanza malformed: " + stamp),
            () -> assertNull(parsed.stamp(), "a 'sync_stamp' that cannot be parsed must be treated as absent: " + stamp));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-11-28T10:15:30.410Z", "2026-11-28T10:15:30Z", "2026-11-28T11:15:30.410+01:00", "2026-11-28T05:15:30.41-05:00"})
    @Tag("fmuc-R49")
    public void testAnyXep0082FormOfTimestampIsAccepted(String stamp) {
        final FMUCStanzas.Parsed parsed = parse("<message from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example' type='groupchat' id='m-1'><body>Hi</body>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk' sync_stamp='" + stamp + "'/></message>");

        assertNotNull(parsed.stamp(), "every XEP-0082 form of 'sync_stamp' must be read: " + stamp);
        assertEquals(Instant.parse("2026-11-28T10:15:30Z").getEpochSecond(), parsed.stamp().getEpochSecond(), "'sync_stamp' must be read as the instant it states: " + stamp);
    }

    @Test
    @Tag("fmuc-R49")
    public void testMessageWithoutTimestampHasNone() {
        final FMUCStanzas.Parsed parsed = parse("<message from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example' type='groupchat' id='m-1'><body>Hi</body>"
            + "<fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk'/></message>");

        assertNull(parsed.stamp(), "a stanza without 'sync_stamp' has no timestamp: the parser must not invent one");
    }

    @Test
    @Tag("fmuc-R84")
    public void testSubjectEchoingAnotherJoinRequestIsAnAnswerToAnEarlierRequest() {
        // Arrange
        final String latest = FMUCStanzas.JOIN_REQUEST_ID_PREFIX + "latest";
        final String subject = "<message from='orchard@rooms.north.example' to='harbour@talk.south.example' type='groupchat'%s><subject>Site link trials</subject></message>";

        // Act and assert
        assertAll(
            () -> assertTrue(FMUCStanzas.answersAnEarlierJoinRequest(message(String.format(subject, " id='" + FMUCStanzas.JOIN_REQUEST_ID_PREFIX + "earlier'")), latest), "a subject that echoes the id of another join request answers an earlier request"),
            () -> assertFalse(FMUCStanzas.answersAnEarlierJoinRequest(message(String.format(subject, " id='" + latest + "'")), latest), "a subject that echoes the latest request's id answers that request"),
            () -> assertFalse(FMUCStanzas.answersAnEarlierJoinRequest(message(String.format(subject, "")), latest), "a subject without an id, from a peer that does not echo, is not taken for an earlier answer"),
            () -> assertFalse(FMUCStanzas.answersAnEarlierJoinRequest(message(String.format(subject, " id='subject-7'")), latest), "a subject whose id is not that of a join request is not taken for an earlier answer"),
            () -> assertFalse(FMUCStanzas.answersAnEarlierJoinRequest(message(String.format(subject, " id='" + FMUCStanzas.JOIN_REQUEST_ID_PREFIX + "earlier'")), null), "with no request id to compare, no subject is taken for an earlier answer"));
    }

    @Test
    @Tag("fmuc-R43")
    public void testParsingNeverThrowsAndNeverReturnsNull() {
        // Act
        final List<String> odd = List.of(
            "<message/>",
            "<presence/>",
            "<iq type='get' id='1'/>",
            "<message type='error'/>",
            "<presence type='subscribe' from='ben@north.example' to='harbour@talk.south.example'><fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk'/></presence>",
            "<message from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example' type='groupchat'><body/><subject/><fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk' sync_stamp='' origin_id=''/></message>",
            "<presence from='orchard@rooms.north.example/Ben' to='harbour@talk.south.example'><fmuc xmlns='" + FMUC_NS + "' from='ben@north.example/desk'><reject/><left/><stop/></fmuc><x xmlns='" + MUC_USER_NS + "'/></presence>");

        // Assert
        for (final String xml : odd) {
            final FMUCStanzas.Parsed parsed = parse(xml);
            assertNotNull(parsed, "parsing must return a result for every stanza: " + xml);
            assertNotNull(parsed.kind(), "parsing must classify every stanza: " + xml);
        }
    }

    @Test
    @Tag("fmuc-R1")
    public void testNamespaceOfTheProtocolIsUnchanged() {
        assertAll(
            () -> assertEquals("fmuc", FMUCStanzas.FMUC.getName(), "the element of the protocol is 'fmuc'"),
            () -> assertEquals(FMUC_NS, FMUCStanzas.FMUC.getNamespaceURI(), "Openfire keeps the namespace of the protocol"),
            () -> assertNotNull(iq("<iq type='get' id='1'><fmuc xmlns='" + FMUC_NS + "'/></iq>").getElement().element(FMUCStanzas.FMUC), "the qualified name must match an 'fmuc' element"));
    }
}
