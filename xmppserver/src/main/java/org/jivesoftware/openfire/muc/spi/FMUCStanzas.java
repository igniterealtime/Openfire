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
import org.jivesoftware.openfire.muc.HistoryRequest;
import org.jivesoftware.openfire.muc.Role;
import org.jivesoftware.util.SAXReaderUtil;
import org.jivesoftware.util.XMPPDateTimeFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import javax.annotation.Nonnull;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Date;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;

/**
 * The wire format of Federated MUC (XEP-0289) as Openfire sends and reads it: every element and attribute of the
 * 'fmuc' payload, a builder for each stanza that one FMUC node sends to another, and a parser that classifies a
 * stanza received from another node.
 *
 * This class holds no state and performs no I/O, so that the wire format can be tested without a running server.
 *
 * @author Matthew Vivian
 * @see <a href="https://xmpp.org/extensions/xep-0289.html">XEP-0289: Federated MUC for Constrained Environments</a>
 */
final class FMUCStanzas
{
    // The code in this class was moved from FMUCHandler. It logs as FMUCHandler, so that log output is unchanged.
    private static final Logger Log = LoggerFactory.getLogger( FMUCHandler.class );

    /**
     * Qualified name of the element that denotes FMUC functionality, as specified by XEP-0289.
     */
    static final QName FMUC = QName.get("fmuc", "http://isode.com/protocol/fmuc");

    /**
     * Namespace of the delayed-delivery element (XEP-0203), also used by the legacy 'x' element of the XEP's examples.
     */
    private static final String DELAY_NAMESPACE = "urn:xmpp:delay";

    /**
     * The namespace of the legacy delayed-delivery element of XEP-0091.
     */
    private static final String LEGACY_DELAY_NAMESPACE = "jabber:x:delay";

    /**
     * The element in which a room gives a message its unique and stable identifier (XEP-0359).
     */
    private static final QName STANZA_ID = QName.get("stanza-id", "urn:xmpp:sid:0");

    /**
     * The element that carries an occupant's identifier in a room (XEP-0421).
     */
    static final QName OCCUPANT_ID = QName.get("occupant-id", "urn:xmpp:occupant-id:0");

    /**
     * Characters that end a line in some log viewers although they are not control characters.
     */
    private static final char LINE_SEPARATOR = (char) 0x2028;
    private static final char PARAGRAPH_SEPARATOR = (char) 0x2029;

    /**
     * The namespace of the element that marks a presence as a request to join a room (XEP-0045).
     */
    private static final String MUC_NAMESPACE = "http://jabber.org/protocol/muc";

    /**
     * The name and namespace of the element of an XMPP Ping (XEP-0199), which is what a probe is (R54).
     */
    private static final String PING_ELEMENT = "ping";
    private static final String PING_NAMESPACE = "urn:xmpp:ping";

    /**
     * The start of the stanza identifier of every probe that a room sends, by which the MUC service recognises an answer
     * to one without looking up a room.
     */
    static final String PROBE_ID_PREFIX = "fmuc-probe-";

    /**
     * The start of the stanza identifier of every join request, each of which has an identifier of its own (R7).
     */
    static final String JOIN_REQUEST_ID_PREFIX = "fmuc-join-";

    /**
     * The namespace of the element that carries an occupant's role and affiliation (XEP-0045).
     */
    private static final String MUC_USER_NAMESPACE = "http://jabber.org/protocol/muc#user";

    /**
     * The form of a UUID, which an 'origin_id' must have to be read (R28).
     */
    /**
     * The legacy form of the time of a delayed-delivery element (XEP-0091), which the examples of XEP-0289 use.
     */
    private static final Pattern LEGACY_DELAY_FORM = Pattern.compile("\\d{8}T\\d{2}:\\d{2}:\\d{2}");

    /**
     * Reads the legacy form of the time of a delayed-delivery element (XEP-0091), which is in UTC.
     */
    private static final DateTimeFormatter LEGACY_DELAY_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HH:mm:ss");

    private static final Pattern UUID_FORM = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private FMUCStanzas() {
    }

    /**
     * What a stanza received from another FMUC node is.
     */
    enum Kind
    {
        /**
         * A presence with which a room asks to federate (it carries the 'muc' element that marks a join).
         */
        JOIN_REQUEST,

        /**
         * A presence with which the joined node refuses a join request.
         */
        REJECT,

        /**
         * A presence between the bare addresses of two rooms that ends their federation ('left' or 'stop').
         */
        END_NOTICE,

        /**
         * An available presence of an occupant of the other node: a join or an update.
         */
        PRESENCE_AVAILABLE,

        /**
         * An unavailable presence of an occupant of the other node: a leave.
         */
        PRESENCE_UNAVAILABLE,

        /**
         * An unavailable presence with status code 303, which announces a new nickname for an occupant.
         */
        NICK_CHANGE,

        /**
         * A groupchat message with a body.
         */
        MESSAGE,

        /**
         * A groupchat message that carries a subject and no body.
         */
        SUBJECT,

        /**
         * A message addressed to one occupant.
         */
        PRIVATE_MESSAGE,

        /**
         * A presence error with the condition 'conflict': the other node refuses an occupant for its nickname.
         */
        COLLISION,

        /**
         * Any other error stanza.
         */
        ERROR,

        /**
         * An IQ stanza.
         */
        IQ,

        /**
         * A stanza that is not one of the forms of the wire format. It is dropped.
         */
        MALFORMED
    }

    /**
     * The result of parsing a stanza received from another FMUC node. Components that do not apply to the kind of
     * stanza are null (or false).
     *
     * @param kind what the stanza is.
     * @param peer the bare address of the room that sent the stanza.
     * @param author the address of the user that the stanza is from or about (the 'from' attribute of the 'fmuc' element).
     * @param nickname the nickname of that user in the sending room (the resource of the stanza's 'from' address).
     * @param role the role announced for the author in a presence.
     * @param affiliation the affiliation announced for the author in a presence.
     * @param stamp the timestamp ('sync_stamp') that the sending node put on the stanza.
     * @param originId the identity of a message ('origin_id'), when it is in the form of a UUID.
     * @param initial true when a join request carries the first-join marker.
     * @param delayed true when the stanza carries a delayed-delivery element.
     * @param delayStamp the original time of a delayed stanza.
     * @param history the amount of history requested in a join request.
     * @param text the human-readable text of a refusal.
     * @param error the condition of an error stanza.
     * @param malformedReason why the stanza is malformed.
     */
    record Parsed(Kind kind, JID peer, JID author, String nickname, Role role, Affiliation affiliation, Instant stamp, String originId, boolean initial, boolean delayed, Instant delayStamp, HistoryRequest history, String text, PacketError.Condition error, String malformedReason) {}

    /**
     * Classifies a stanza received from another FMUC node and extracts what the handler needs from it. This method
     * never throws: a stanza that is not one of the forms of the wire format is returned as {@link Kind#MALFORMED}
     * with the reason.
     *
     * @param stanza the stanza that was received.
     * @param now the current time.
     * @return the parsed representation of the stanza (never null).
     */
    static Parsed parse(Packet stanza, Instant now) {
        if (stanza == null) {
            return malformed(null, "there is no stanza");
        }
        try {
            return doParse(stanza);
        } catch (RuntimeException e) {
            return malformed(null, "the stanza cannot be read: " + e.getMessage());
        }
    }

    private static Parsed doParse(@Nonnull final Packet stanza) {
        final JID from = stanza.getFrom();
        final JID peer = from == null ? null : from.asBareJID();

        if (stanza instanceof IQ) {
            return new Parsed(Kind.IQ, peer, null, null, null, null, null, null, false, false, null, null, null, null, null);
        }

        if (from == null || from.getNode() == null) {
            return malformed(peer, "the stanza is not from a room (its sender has no node-part)");
        }

        final Element element = stanza.getElement();
        final List<Element> fmucs = element.elements(FMUC);
        final Element fmuc = fmucs.size() == 1 ? fmucs.get(0) : null;

        if (isError(stanza)) {
            final PacketError.Condition condition = stanza.getError() == null ? null : stanza.getError().getCondition();
            final JID author = fmuc == null ? null : readAddress(fmuc.attributeValue("from"));
            if (stanza instanceof Presence && condition == PacketError.Condition.conflict && author != null) {
                return new Parsed(Kind.COLLISION, peer, author, from.getResource(), null, null, null, null, false, false, null, null, null, condition, null);
            }
            return new Parsed(Kind.ERROR, peer, author, from.getResource(), null, null, null, null, false, false, null, null, null, condition, null);
        }

        if (fmucs.isEmpty()) {
            return malformed(peer, "the stanza has no 'fmuc' element");
        }
        if (fmucs.size() > 1) {
            return malformed(peer, "the stanza has more than one 'fmuc' element");
        }

        final Instant stamp = readInstant(fmuc.attributeValue("sync_stamp"));
        final String fromValue = fmuc.attributeValue("from");
        final JID author = readAddress(fromValue);
        if (fromValue != null && author == null) {
            return malformed(peer, "the 'from' attribute of the 'fmuc' element is not a valid address");
        }

        if (stanza instanceof Presence) {
            return parsePresence((Presence) stanza, fmuc, peer, author, stamp);
        }
        if (stanza instanceof Message) {
            return parseMessage((Message) stanza, fmuc, peer, author, stamp);
        }
        return malformed(peer, "the stanza is of an unknown kind");
    }

    private static Parsed parsePresence(@Nonnull final Presence presence, @Nonnull final Element fmuc, @Nonnull final JID peer, final JID author, final Instant stamp) {
        final JID from = presence.getFrom();
        final Presence.Type type = presence.getType();
        if (type != null && type != Presence.Type.unavailable) {
            return malformed(peer, "a presence of type '" + type + "' is not one of the forms of the wire format");
        }

        if (fmuc.element("reject") != null) {
            return new Parsed(Kind.REJECT, peer, author, from.getResource(), null, null, stamp, null, false, false, null, null, fmuc.elementText("reject"), null, null);
        }
        if (from.getResource() == null) {
            if (fmuc.element("left") != null || fmuc.element("stop") != null) {
                return new Parsed(Kind.END_NOTICE, peer, author, null, null, null, stamp, null, false, false, null, null, null, null, null);
            }
            return malformed(peer, "a presence from the bare address of a room is neither a refusal nor an end notice");
        }
        if (author == null) {
            return malformed(peer, "the 'fmuc' element of an occupant's presence has no 'from' attribute");
        }

        final Element mucUserItem = mucUserItem(presence);
        final Affiliation affiliation = readAffiliation(mucUserItem);
        final boolean unavailable = type == Presence.Type.unavailable;
        Role role = readRole(mucUserItem);
        if (role == null || (role == Role.none && !unavailable)) {
            role = Role.participant;
        }

        final Element muc = presence.getElement().element(QName.get("x", "http://jabber.org/protocol/muc"));
        if (muc != null && !unavailable) {
            final boolean initial = "true".equals(fmuc.attributeValue("initial"));
            final HistoryRequest history = muc.element("history") == null ? null : readHistoryRequest(muc);
            return new Parsed(Kind.JOIN_REQUEST, peer, author, from.getResource(), role, affiliation, stamp, null, initial, false, null, history, null, null, null);
        }
        if (unavailable && hasStatusCode(presence, "303")) {
            return new Parsed(Kind.NICK_CHANGE, peer, author, from.getResource(), role, affiliation, stamp, null, false, false, null, null, null, null, null);
        }
        final Kind kind = unavailable ? Kind.PRESENCE_UNAVAILABLE : Kind.PRESENCE_AVAILABLE;
        return new Parsed(kind, peer, author, from.getResource(), role, affiliation, stamp, null, false, false, null, null, null, null, null);
    }

    private static Parsed parseMessage(@Nonnull final Message message, @Nonnull final Element fmuc, @Nonnull final JID peer, final JID author, final Instant stamp) {
        final JID from = message.getFrom();
        final Element delay = delayElement(message);
        final boolean delayed = delay != null;
        final Instant delayStamp = delayed ? readDelayInstant(delay.attributeValue("stamp")) : null;
        final String originId = readOriginId(fmuc);

        if (message.getType() == Message.Type.groupchat) {
            if (message.getElement().element("body") != null) {
                if (from.getResource() == null) {
                    return malformed(peer, "a groupchat message from the bare address of a room names no author");
                }
                if (author == null) {
                    return malformed(peer, "the 'fmuc' element of a message has no 'from' attribute");
                }
                return new Parsed(Kind.MESSAGE, peer, author, from.getResource(), null, null, stamp, originId, false, delayed, delayStamp, null, null, null, null);
            }
            if (message.getElement().element("subject") != null) {
                if (from.getResource() != null && author == null) {
                    return malformed(peer, "the 'fmuc' element of an occupant's subject change has no 'from' attribute");
                }
                return new Parsed(Kind.SUBJECT, peer, author, from.getResource(), null, null, stamp, null, false, delayed, delayStamp, null, null, null, null);
            }
            return malformed(peer, "a groupchat message without body or subject");
        }

        final JID to = message.getTo();
        if (to != null && to.getResource() != null && from.getResource() != null && message.getElement().element("body") != null) {
            if (author == null) {
                return malformed(peer, "the 'fmuc' element of a private message has no 'from' attribute");
            }
            return new Parsed(Kind.PRIVATE_MESSAGE, peer, author, from.getResource(), null, null, stamp, null, false, delayed, delayStamp, null, null, null, null);
        }
        return malformed(peer, "a message of type '" + message.getType() + "' is not one of the forms of the wire format");
    }

    /**
     * Reads the 'history' element of a join request without logging an error for a value that cannot be read (R43,
     * R72): a 'since' time that cannot be parsed, or that a date cannot hold, is left out, so that the request asks for
     * all history, and this is logged at DEBUG. The other attributes are read as for a user's join, which ignores a
     * value that is not a number.
     */
    private static HistoryRequest readHistoryRequest(@Nonnull final Element muc) {
        final Element copy = muc.createCopy();
        final Element history = copy.element("history");
        final String since = history.attributeValue("since");
        if (since != null) {
            final Instant instant = readInstant(since);
            String normalised = null;
            if (instant != null) {
                try {
                    normalised = XMPPDateTimeFormat.format(Date.from(instant));
                } catch (RuntimeException e) {
                    normalised = null;
                }
            }
            if (normalised == null) {
                Log.debug("Ignoring the 'since' value of the history requested in an FMUC join request, as it is not a date and time that can be read: {}", printable(since, 100));
                history.remove(history.attribute("since"));
            } else {
                history.addAttribute("since", normalised);
            }
        }
        return new HistoryRequest(copy);
    }

    /**
     * Returns text that another node supplied in a form that is safe to log and to keep: control characters (line
     * breaks among them, which would let the text forge log lines) are replaced by spaces, and text longer than the
     * given length is cut short.
     *
     * @param text the text, or null.
     * @param maxLength the largest number of characters to keep.
     * @return the safe text, or null when there was none.
     */
    static String printable(final String text, final int maxLength) {
        if (text == null) {
            return null;
        }
        final StringBuilder result = new StringBuilder(Math.min(text.length(), maxLength + 1));
        for (int i = 0; i < text.length() && result.length() < maxLength; i++) {
            final char c = text.charAt(i);
            result.append(Character.isISOControl(c) || c == LINE_SEPARATOR || c == PARAGRAPH_SEPARATOR ? ' ' : c);
        }
        if (text.length() > maxLength) {
            result.append("...");
        }
        return result.toString();
    }

    private static Parsed malformed(final JID peer, @Nonnull final String reason) {
        return new Parsed(Kind.MALFORMED, peer, null, null, null, null, null, null, false, false, null, null, null, null, reason);
    }

    private static boolean isError(@Nonnull final Packet stanza) {
        if (stanza instanceof Presence) {
            return ((Presence) stanza).getType() == Presence.Type.error;
        }
        if (stanza instanceof Message) {
            return ((Message) stanza).getType() == Message.Type.error;
        }
        return false;
    }

    private static Element mucUserItem(@Nonnull final Presence presence) {
        final Element mucUser = presence.getElement().element(QName.get("x", "http://jabber.org/protocol/muc#user"));
        return mucUser == null ? null : mucUser.element("item");
    }

    private static boolean hasStatusCode(@Nonnull final Presence presence, @Nonnull final String code) {
        final Element mucUser = presence.getElement().element(QName.get("x", "http://jabber.org/protocol/muc#user"));
        if (mucUser == null) {
            return false;
        }
        for (final Element status : mucUser.elements("status")) {
            if (code.equals(status.attributeValue("code"))) {
                return true;
            }
        }
        return false;
    }

    private static Role readRole(final Element item) {
        final String value = item == null ? null : item.attributeValue("role");
        if (value == null) {
            return null;
        }
        for (final Role role : Role.values()) {
            if (role.toString().equals(value)) {
                return role;
            }
        }
        return null;
    }

    private static Affiliation readAffiliation(final Element item) {
        final String value = item == null ? null : item.attributeValue("affiliation");
        if (value != null) {
            for (final Affiliation affiliation : Affiliation.values()) {
                if (affiliation.toString().equals(value)) {
                    return affiliation;
                }
            }
        }
        return Affiliation.none;
    }

    private static Element delayElement(@Nonnull final Message message) {
        final Element delay = message.getChildElement("delay", DELAY_NAMESPACE);
        return delay != null ? delay : message.getChildElement("x", DELAY_NAMESPACE);
    }

    /**
     * Reads an address, returning null when the value is missing or is not a valid address.
     */
    private static JID readAddress(final String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            final JID address = new JID(value);
            if (address.getDomain() == null || address.getDomain().isEmpty() || address.getDomain().contains("@")) {
                return null;
            }
            if (value.contains("@") && (address.getNode() == null || address.getNode().isEmpty())) {
                return null;
            }
            return address;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Reads the time of a delayed-delivery element: a XEP-0082 date and time, or the legacy XEP-0091 form
     * (CCYYMMDDThh:mm:ss, in UTC) that the examples of XEP-0289 use. Returns null when the value is missing or cannot be
     * parsed.
     */
    private static Instant readDelayInstant(final String value) {
        final Instant instant = readInstant(value);
        if (instant != null || value == null || !LEGACY_DELAY_FORM.matcher(value).matches()) {
            return instant;
        }
        try {
            return LocalDateTime.parse(value, LEGACY_DELAY_FORMAT).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * The earliest time that a timestamp from another node may state: the start of the epoch.
     */
    private static final Instant EARLIEST_TIMESTAMP = Instant.EPOCH;

    /**
     * The latest time that a timestamp from another node may state: the last second that XEP-0082 (four-digit years)
     * and {@link Date} can both express.
     */
    private static final Instant LATEST_TIMESTAMP = Instant.parse("9999-12-31T23:59:59Z");

    /**
     * Reads a XEP-0082 date and time, returning null when the value is missing, cannot be parsed, or states a time
     * outside the years 1970 to 9999, which no honest node sends and which a date cannot hold (R43, R49). A time is read
     * to the millisecond, the precision to which the room stores it, so that a time compares the same before and after
     * it is stored: a subject sent again with a finer time would otherwise count as later than itself (R33).
     */
    private static Instant readInstant(final String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            final Instant instant = OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().truncatedTo(ChronoUnit.MILLIS);
            if (instant.isBefore(EARLIEST_TIMESTAMP) || instant.isAfter(LATEST_TIMESTAMP)) {
                return null;
            }
            return instant;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * Builds the message with which a node sends a message that its room holds to another node: as history in the
     * answer to a join request (R35), as a message sent back after a join (R63), or as history passed on (R36). It is
     * a groupchat message from its author's occupant address in the local room, with its original time as one
     * delayed-delivery element from the local room, and an 'fmuc' element that names its author and carries the time
     * at which the local room accepted it and, when the room has it, its identity.
     *
     * @param stored the message as the room holds it, with a delayed-delivery element that states its original time.
     * @param room the bare address of the local room.
     * @param to the address to send it to.
     * @param author the real address of its author, or its occupant address where the room did not record that.
     * @param acceptedAt the time at which the local room accepted it.
     * @param identityOrNull the identity of the message, or null when the room has none.
     * @return the message to send.
     */
    static Message storedMessage(@Nonnull final Message stored, @Nonnull final JID room, @Nonnull final JID to, @Nonnull final JID author,
                                 @Nonnull final Instant acceptedAt, final String identityOrNull) {
        final Instant original = delayStamp(stored);
        final Message result = strip(stored);
        result.setType(Message.Type.groupchat);
        result.setFrom(new JID(room.getNode(), room.getDomain(), stored.getFrom() == null ? null : stored.getFrom().getResource()));
        result.setTo(to);
        withDelay(result, original == null ? acceptedAt : original, room);
        return enrich(result, author, acceptedAt, identityOrNull);
    }

    /**
     * Removes every delayed-delivery element from a message: that of XEP-0203, the 'x' form in its namespace that the
     * examples of XEP-0289 use, and the legacy XEP-0091 form.
     *
     * A client may put such an element on a message or subject change that it sends to its room. A live stanza that is
     * passed on to another node must not carry it: a node takes a delayed message as history and a delayed subject as
     * the end of the answer to its join request (R10), dated by whatever the client stated.
     *
     * @param message the message, which is changed.
     */
    static void withoutDelay(@Nonnull final Message message) {
        message.getElement().elements(QName.get("delay", DELAY_NAMESPACE)).forEach(message.getElement()::remove);
        message.getElement().elements(QName.get("x", DELAY_NAMESPACE)).forEach(message.getElement()::remove);
        message.getElement().elements(QName.get("x", LEGACY_DELAY_NAMESPACE)).forEach(message.getElement()::remove);
    }

    /**
     * Gives a message one delayed-delivery element (XEP-0203), from a room, in place of every such element that it
     * carries (the legacy form included).
     *
     * @param message the message, which is changed.
     * @param stamp the time to state.
     * @param room the address of the room that the element is from.
     */
    static void withDelay(@Nonnull final Message message, @Nonnull final Instant stamp, @Nonnull final JID room) {
        withoutDelay(message);
        message.getElement().addElement(QName.get("delay", DELAY_NAMESPACE))
            .addAttribute("from", room.toBareJID())
            .addAttribute("stamp", XMPPDateTimeFormat.format(Date.from(stamp)));
    }

    /**
     * Returns the time stated by the delayed-delivery element (XEP-0203, or the legacy form) of a message.
     *
     * @param message the message.
     * @return the time, or null when the message has no such element or its time cannot be read.
     */
    static Instant delayStamp(@Nonnull final Message message) {
        final Element delay = delayElement(message);
        return delay == null ? null : readDelayInstant(delay.attributeValue("stamp"));
    }

    /**
     * Returns the time at which a room accepted a message of its own history, as far as the message itself tells it:
     * the time of its last delayed-delivery element. A message that the room stored carries one, the time it was
     * stored; one reloaded from the conversation log after a restart carries the delay elements of the stanza that was
     * logged (for history merged from another node, its original time) followed by the one that the reload adds, which
     * states the time it was logged, that is, accepted.
     *
     * @param stored a message of the room's history.
     * @return the time, or null when the message has no delayed-delivery element whose time can be read.
     */
    static Instant acceptedStamp(@Nonnull final Message stored) {
        final List<Element> delays = stored.getElement().elements(QName.get("delay", DELAY_NAMESPACE));
        return delays.isEmpty() ? delayStamp(stored) : readDelayInstant(delays.get(delays.size() - 1).attributeValue("stamp"));
    }

    private static String readOriginId(@Nonnull final Element fmuc) {
        final String value = fmuc.attributeValue("origin_id");
        return value != null && UUID_FORM.matcher(value).matches() ? value : null;
    }

    /**
     * Returns whether the subject that completes an answer to a join request echoes the id of a join request other
     * than the latest one that the room sent (R84): its id is that of a join request, as {@link #joinRequest} gives
     * every request, and not the latest request's. A subject without an id, or with an id that is not that of a join
     * request, comes from a peer that does not echo the id, and is not taken for the answer to an earlier request.
     *
     * @param subject the subject message that would complete the answer.
     * @param latestRequestId the id of the latest join request that the room sent, or null when it is not known.
     * @return true when the subject completes the answer to an earlier request.
     */
    static boolean answersAnEarlierJoinRequest(@Nonnull final Packet subject, final String latestRequestId) {
        final String id = subject.getID();
        return latestRequestId != null && id != null && id.startsWith(JOIN_REQUEST_ID_PREFIX) && !id.equals(latestRequestId);
    }

    /**
     * Builds the presence with which a joining node asks to federate: the occupant's own presence, with the 'muc'
     * element, the 'muc#user' item and an 'fmuc' element that carries the first-join marker.
     *
     * @param fromOccupant the address of the occupant in the local room.
     * @param toOccupant the address of the same nickname in the peer room.
     * @param own the occupant's own presence.
     * @param realAddress the real address of the occupant.
     * @param stamp the time at which the local room accepted the presence.
     * @param sinceOrNull the time since which history is requested, or null to request all history that the peer holds.
     * @param includeRealJid true when the real address may be included in the 'muc#user' item.
     * @return the join request.
     */
    static Presence joinRequest(JID fromOccupant, JID toOccupant, Presence own, JID realAddress, Instant stamp, Instant sinceOrNull, boolean includeRealJid) {
        return joinRequest(fromOccupant, toOccupant, own, realAddress, stamp, sinceOrNull, null, includeRealJid);
    }

    /**
     * Builds the presence with which a joining node asks to federate, as {@link #joinRequest(JID, JID, Presence, JID,
     * Instant, Instant, boolean)} does, with a limit on the number of history messages that it asks for (R7).
     *
     * @param fromOccupant the address of the occupant in the local room.
     * @param toOccupant the address of the same nickname in the peer room.
     * @param own the occupant's own presence.
     * @param realAddress the real address of the occupant.
     * @param stamp the time at which the local room accepted the presence.
     * @param sinceOrNull the time since which history is requested, or null for no 'since'.
     * @param maxStanzasOrNull the largest number of history messages requested, or null for no 'maxstanzas'.
     * @param includeRealJid true when the real address may be included in the 'muc#user' item.
     * @return the join request.
     */
    static Presence joinRequest(JID fromOccupant, JID toOccupant, Presence own, JID realAddress, Instant stamp, Instant sinceOrNull, Integer maxStanzasOrNull, boolean includeRealJid) {
        final Presence request = strip(own);
        request.setType(null);
        request.setFrom(fromOccupant);
        request.setTo(toOccupant);
        // A fresh identifier, never the one that the occupant's client gave its presence: a request repeated after a
        // failure is then told apart from the one before it, by this room and by a peer that reflects it.
        request.setID(JOIN_REQUEST_ID_PREFIX + UUID.randomUUID());

        // One 'muc#user' element, holding only the item: its role and affiliation as the occupant's presence states them.
        final List<Element> mucUsers = request.getElement().elements(QName.get("x", MUC_USER_NAMESPACE));
        final Element oldItem = mucUsers.isEmpty() ? null : mucUsers.get(0).element("item");
        final String role = oldItem == null ? null : oldItem.attributeValue("role");
        final String affiliation = oldItem == null ? null : oldItem.attributeValue("affiliation");
        mucUsers.forEach(request.getElement()::remove);
        request.getElement().elements(QName.get("x", MUC_NAMESPACE)).forEach(request.getElement()::remove);

        final Element fmuc = request.getElement().addElement(FMUC);
        fmuc.addAttribute("from", realAddress.toString());
        fmuc.addAttribute("initial", "true");
        if (stamp != null) {
            fmuc.addAttribute("sync_stamp", XMPPDateTimeFormat.format(Date.from(stamp)));
        }

        final Element muc = request.getElement().addElement(QName.get("x", MUC_NAMESPACE));
        if (sinceOrNull != null || maxStanzasOrNull != null) {
            final Element history = muc.addElement("history");
            if (maxStanzasOrNull != null) {
                history.addAttribute("maxstanzas", Integer.toString(maxStanzasOrNull));
            }
            if (sinceOrNull != null) {
                history.addAttribute("since", XMPPDateTimeFormat.format(Date.from(sinceOrNull)));
            }
        }

        final Element item = request.getElement().addElement(QName.get("x", MUC_USER_NAMESPACE)).addElement("item");
        item.addAttribute("affiliation", affiliation == null ? Affiliation.none.toString() : affiliation);
        item.addAttribute("role", role == null ? Role.participant.toString() : role);
        if (includeRealJid) {
            item.addAttribute("jid", realAddress.toString());
        }
        return request;
    }

    /**
     * Builds the presence with which a joined node refuses a join request.
     *
     * @param fromRoom the address of the local room.
     * @param toRoom the address of the room that asked to join.
     * @param reason a human-readable explanation, or null.
     * @return the refusal.
     */
    static Presence reject(JID fromRoom, JID toRoom, String reason) {
        final Presence rejection = new Presence();
        rejection.setTo( toRoom );
        rejection.setFrom( fromRoom );
        final Element rejectEl = rejection.addChildElement( FMUC.getName(), FMUC.getNamespaceURI() ).addElement("reject");
        if ( reason != null && !reason.trim().isEmpty() ) {
            rejectEl.setText( reason );
        }
        return rejection;
    }

    /**
     * Builds the presence that ends a federation.
     *
     * @param fromRoom the bare address of the local room.
     * @param toRoom the bare address of the peer room.
     * @param fromJoinedNode true when the local room is the joined node of this federation.
     * @return the end notice.
     */
    static Presence endNotice(JID fromRoom, JID toRoom, boolean fromJoinedNode) {
        final Presence notice = new Presence();
        notice.setFrom(fromRoom.asBareJID());
        notice.setTo(toRoom.asBareJID());
        final Element fmuc = notice.getElement().addElement(FMUC);
        if (fromJoinedNode) {
            fmuc.addElement("left");
        }
        fmuc.addElement("stop");
        return notice;
    }

    /**
     * Builds the presence with which a node tells another node that one of its occupants left the room: an
     * unavailable presence with role 'none'.
     *
     * @param from the address of the occupant in the local room.
     * @param to the address to send it to (the occupant's nickname in a joined room, or a joining room's bare address).
     * @param author the real address of the occupant.
     * @param stamp the timestamp to send, or null.
     * @return the leave.
     */
    static Presence leave(JID from, JID to, JID author, Instant stamp) {
        final Presence leave = new Presence(Presence.Type.unavailable);
        leave.setFrom(from);
        leave.setTo(to);
        leave.getElement().addElement(QName.get("x", MUC_USER_NAMESPACE)).addElement("item")
            .addAttribute("affiliation", Affiliation.none.toString())
            .addAttribute("role", Role.none.toString());
        return enrich(leave, author, stamp, null);
    }

    /**
     * Returns a copy of a stanza that carries an 'fmuc' element naming its author, the time at which the local room
     * accepted it and, on a message, its identity.
     *
     * The copy carries no 'stanza-id' and no 'occupant-id': they are identifiers that the sending room gave for its own
     * use, the receiving room gives its own, and a message's identity travels as 'origin_id' (R28).
     *
     * @param stanza the stanza to copy.
     * @param author the real address of the user that the stanza is from or about.
     * @param stamp the timestamp to send.
     * @param originIdOrNull the identity of a message, or null.
     * @param <S> the type of stanza.
     * @return an enriched copy of the stanza.
     */
    @SuppressWarnings("unchecked")
    static <S extends Packet> S enrich(S stanza, JID author, Instant stamp, String originIdOrNull) {
        final S result = strip(stanza);
        result.getElement().elements(STANZA_ID).forEach(result.getElement()::remove);
        result.getElement().elements(OCCUPANT_ID).forEach(result.getElement()::remove);
        final Element fmuc = result.getElement().addElement(FMUC);
        fmuc.addAttribute("from", author.toString());
        if (stamp != null) {
            fmuc.addAttribute("sync_stamp", XMPPDateTimeFormat.format(Date.from(stamp)));
        }
        if (originIdOrNull != null && result instanceof Message) {
            fmuc.addAttribute("origin_id", originIdOrNull);
        }
        return result;
    }

    /**
     * Returns a copy of a stanza from which every 'fmuc' element is removed.
     *
     * @param stanza the stanza to copy.
     * @param <S> the type of stanza.
     * @return a copy of the stanza, without 'fmuc' child elements.
     */
    @SuppressWarnings("unchecked")
    static <S extends Packet> S strip(S stanza) {
        final S result = (S) stanza.createCopy();
        final Iterator<Element> elementIterator = result.getElement().elementIterator(FMUC);
        while (elementIterator.hasNext()) {
            elementIterator.next();
            elementIterator.remove();
        }
        return result;
    }

    /**
     * The name of the service property that lists the presence extensions that are removed from the presence a room of
     * the service relays to a peer (R85).
     */
    static final String STRIPPED_PRESENCE_EXTENSIONS_PROPERTY = "fmuc.relay.presence.strip";

    /**
     * The namespaces of the elements that a presence relayed to a peer needs, whatever the setting of R85 lists.
     */
    private static final List<String> NEVER_STRIPPED = List.of(FMUC.getNamespaceURI(), "http://jabber.org/protocol/muc", "http://jabber.org/protocol/muc#user");

    /**
     * Returns a presence without the extensions that a service's setting lists (R85), so that a narrow link does not
     * carry what the other side's clients do not need, such as entity capabilities and the avatar hash. A stanza that is
     * not a presence is returned as it is, as is a presence when the setting lists nothing.
     *
     * The setting is a comma-separated list. An entry is the namespace of an extension, which removes every child
     * element of the presence in that namespace, or {@code {namespace}name}, which removes only the elements of that
     * name in that namespace. Blank entries are ignored. The elements of the room (XEP-0045) and of the federation are
     * never removed, whatever is listed.
     *
     * @param stanza the stanza to relay.
     * @param setting the value of the setting, or null.
     * @param <S> the type of stanza.
     * @return the stanza itself when nothing is removed, otherwise a copy without the listed extensions.
     */
    @SuppressWarnings("unchecked")
    static <S extends Packet> S withoutListedExtensions(S stanza, String setting) {
        if (!(stanza instanceof Presence) || setting == null || setting.isBlank()) {
            return stanza;
        }
        final List<String> entries = Arrays.stream(setting.split(","))
            .map(String::trim)
            .filter(entry -> !entry.isEmpty())
            .toList();
        if (entries.isEmpty()) {
            return stanza;
        }
        final S result = (S) stanza.createCopy();
        for (final Element child : List.copyOf(result.getElement().elements())) {
            final String namespace = child.getNamespaceURI();
            if (NEVER_STRIPPED.contains(namespace)) {
                continue;
            }
            for (final String entry : entries) {
                if (entry.equals(namespace) || entry.equals("{" + namespace + "}" + child.getName())) {
                    result.getElement().remove(child);
                    break;
                }
            }
        }
        return result;
    }

    /**
     * Builds the XMPP Ping with which a room asks its peer to confirm that the link between them works.
     *
     * @param fromRoom the bare address of the local room.
     * @param toRoom the bare address of the peer room.
     * @param id the stanza identifier of the probe.
     * @return the probe.
     */
    static IQ probe(JID fromRoom, JID toRoom, String id) {
        final IQ probe = new IQ(IQ.Type.get, id);
        probe.setFrom(fromRoom.asBareJID());
        probe.setTo(toRoom.asBareJID());
        probe.setChildElement(PING_ELEMENT, PING_NAMESPACE);
        return probe;
    }

    /**
     * Builds the presence error with which a room returns an announced occupant whose nickname is taken.
     *
     * @param refused the presence that announced the occupant.
     * @param fromOccupant the address of that nickname in the local room.
     * @param toRoom the bare address of the room that announced the occupant.
     * @return the presence error, which keeps the 'fmuc' element of the refused presence.
     */
    static Presence collision(Presence refused, JID fromOccupant, JID toRoom) {
        // Only the 'fmuc' element is returned (R24): it names the refused user, which is all its node needs to find the
        // occupant, and nothing else the peer put on its presence is sent back to it.
        final Presence collision = new Presence(Presence.Type.error);
        collision.setFrom(fromOccupant);
        collision.setTo(toRoom.asBareJID());
        final Element fmuc = refused.getElement().element(FMUC);
        if (fmuc != null) {
            collision.getElement().add(fmuc.createCopy());
        }
        collision.setError(new PacketError(PacketError.Condition.conflict, PacketError.Type.cancel));
        return collision;
    }

    /**
     * Returns the first key by which a message is recognised: the 'origin_id' of its 'fmuc' element.
     *
     * @param message the message.
     * @return the identity of the message when it is in the form of a UUID, otherwise empty.
     */
    static Optional<String> originId(Message message) {
        if (message == null) {
            return Optional.empty();
        }
        final List<Element> fmucs = message.getElement().elements(FMUC);
        if (fmucs.size() != 1) {
            return Optional.empty();
        }
        return Optional.ofNullable(readOriginId(fmucs.get(0)));
    }

    /**
     * Returns the second key by which a message is recognised: the nickname of its author, its 'id' attribute and
     * its body together, as a SHA-256 digest in hexadecimal, so that remembering a message (R28) costs the same
     * whatever the size of its body.
     *
     * @param message the message.
     * @return the key, or empty when the message has no 'id' attribute.
     */
    static Optional<String> fallbackKey(Message message) {
        if (message == null || message.getID() == null || message.getFrom() == null || message.getFrom().getResource() == null) {
            return Optional.empty();
        }
        final String nickname = message.getFrom().getResource();
        final String id = message.getID();
        final String body = message.getBody() == null ? "" : message.getBody();
        // Each part is preceded by its length, so that no two different triples give the same key.
        final String triple = nickname.length() + ":" + nickname + "|" + id.length() + ":" + id + "|" + body.length() + ":" + body;
        try {
            final byte[] digest = MessageDigest.getInstance(FALLBACK_KEY_DIGEST).digest(triple.getBytes(StandardCharsets.UTF_8));
            return Optional.of(HexFormat.of().formatHex(digest));
        } catch (NoSuchAlgorithmException e) {
            // Every Java platform provides SHA-256; should one not, the message is not recognised by this key.
            Log.debug("{} is not available; a message is not remembered by its second key.", FALLBACK_KEY_DIGEST, e);
            return Optional.empty();
        }
    }

    /**
     * Rebuilds a stanza from XML that FMUC holds as text (the stanzas of an answer to a join request, when the answer
     * is read from its serial form): a message, presence or IQ, as {@link Packet#toXML()} wrote it.
     *
     * The text is parsed by SAXReaderUtil, whose readers refuse document type declarations and external entities
     * (OF-2094). The calling thread waits for the parse, which takes no lock. Should the parser pool refuse the task
     * because it is busy, the stanza cannot be rebuilt, and null is returned.
     *
     * @param xml the stanza, as XML.
     * @return the stanza, or null when the text is not a message, presence or IQ that can be parsed.
     */
    static Packet fromXml(@Nonnull String xml) {
        final Element element;
        try {
            element = SAXReaderUtil.readRootElement(xml);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            Log.debug("Interrupted while parsing a held FMUC stanza: {}", xml, e);
            return null;
        } catch (final ExecutionException | RuntimeException e) {
            Log.debug("Could not parse a held FMUC stanza: {}", xml, e);
            return null;
        }
        try {
            switch (element.getName()) {
                case "message":
                    return new Message(element, true);
                case "presence":
                    return new Presence(element, true);
                case "iq":
                    return new IQ(element, true);
                default:
                    return null;
            }
        } catch (final RuntimeException e) {
            Log.debug("Could not rebuild a held FMUC stanza: {}", xml, e);
            return null;
        }
    }

    /**
     * The digest of the second key of a message (R28).
     */
    private static final String FALLBACK_KEY_DIGEST = "SHA-256";

    /**
     * Returns the identity that a room gave a message as the 'id' of its own stanza-id (XEP-0359), when that is in the
     * form of a UUID.
     *
     * @param message the message.
     * @param room the bare address of the room.
     * @return the identity, or null when the message carries none of the room's own, or one that is not a UUID.
     */
    static String ownStanzaId(@Nonnull final Message message, @Nonnull final JID room) {
        final String by = room.toBareJID();
        for (final Element sid : message.getElement().elements(STANZA_ID)) {
            if (by.equals(sid.attributeValue("by"))) {
                final String id = sid.attributeValue("id");
                return id != null && UUID_FORM.matcher(id).matches() ? id : null;
            }
        }
        return null;
    }

    /**
     * Sets the stanza-id (XEP-0359) of a room on a message: every stanza-id of that room is removed, and one with the
     * given identity is added when there is one (R28). A stanza-id of another entity is left as it is.
     *
     * @param message the message, which is changed.
     * @param room the bare address of the room.
     * @param identityOrNull the identity of the message, or null to leave the message without a stanza-id of the room.
     */
    static void setOwnStanzaId(@Nonnull final Message message, @Nonnull final JID room, final String identityOrNull) {
        final String by = room.toBareJID();
        final Iterator<Element> sids = message.getElement().elementIterator(STANZA_ID);
        while (sids.hasNext()) {
            if (by.equals(sids.next().attributeValue("by"))) {
                sids.remove();
            }
        }
        if (identityOrNull != null) {
            final Element sid = message.getElement().addElement(STANZA_ID);
            sid.addAttribute("id", identityOrNull);
            sid.addAttribute("by", by);
        }
    }

    // The methods below hold the stanza building and parsing of FMUCHandler as it was before FMUCStanzas existed. They
    // were moved here unchanged, and are replaced by the methods above as the behaviour of FMUCHandler is reworked.

    /**
     * Creates an error response to an IQ request that cannot be processed.
     *
     * @param request The IQ request.
     * @return An IQ error response with condition 'service-unavailable'.
     */
    static IQ serviceUnavailable( @Nonnull final IQ request )
    {
        final IQ errorResult = IQ.createResultIQ( request );
        errorResult.setError(PacketError.Condition.service_unavailable);
        return errorResult;
    }

    /**
     * Parses the JID from an FMUC stanza.
     *
     * More specifically, this method returns the JID representation of the 'from' attribute value of the 'fmuc' child
     * element in the stanza. A runtime exception is thrown when no such value exists, or when that value is not a
     * valid JID.
     *
     * @param stanza An FMUC stanza
     * @return A JID.
     * @throws RuntimeException when no valid JID value is found in the 'from' attribute of the FMUC child element.
     */
    static JID getFMUCFromJID( @Nonnull final Packet stanza )
    {
        final Element fmuc = stanza.getElement().element(FMUC);
        if ( fmuc == null ) {
            throw new IllegalArgumentException( "Argument 'stanza' should be an FMUC stanza, but it does not appear to be: it is missing the FMUC child element." );
        }

        final String fromValue = fmuc.attributeValue( "from" );

        if ( fromValue == null ) {
            throw new IllegalArgumentException( "Argument 'stanza' should be a valid FMUC stanza, but it does not appear to be: it is missing a 'from' attribute value in the FMUC child element." );
        }

        final JID userJID = new JID( fromValue );
        return userJID;
    }

    /**
     * Creates the subject stanza of a room that has no subject.
     *
     * @param room The address of the local room.
     * @return A message stanza with an empty subject.
     */
    static Message generateEmptySubject( @Nonnull final JID room )
    {
        // 7.2.15 If there is no subject set, the room MUST return an empty <subject/> element.
        final Message roomSubject = new Message();
        roomSubject.setFrom( room );
        roomSubject.setType( Message.Type.groupchat );
        roomSubject.setID( UUID.randomUUID().toString() );
        roomSubject.getElement().addElement( "subject" );
        return roomSubject;
    }

    static boolean isSubject( @Nonnull final Packet stanza )
    {
        final Element fmuc = stanza.getElement().element(FMUC);
        if (fmuc == null) {
            throw new IllegalArgumentException( "Provided stanza must have an 'fmuc' child element (but does not).");
        }

        final boolean result = stanza instanceof Message && stanza.getElement().element("subject") != null;
        Log.trace( "Stanza from '{}' was determined to {} a stanza containing a MUC subject.", stanza.getFrom(), result ? "be" : "not be" );
        return result;
    }

    static boolean isFMUCReject( @Nonnull final Packet stanza )
    {
        final Element fmuc = stanza.getElement().element(FMUC);
        if (fmuc == null) {
            throw new IllegalArgumentException( "Provided stanza must have an 'fmuc' child element (but does not).");
        }

        final boolean result = stanza instanceof Presence && fmuc.element("reject") != null;
        Log.trace( "Stanza from '{}' was determined to {} a stanza containing a FMUC join reject.", stanza.getFrom(), result ? "be" : "not be" );
        return result;
    }

    static boolean isFMUCJoinRequest( @Nonnull Packet stanza )
    {
        final Element fmuc = stanza.getElement().element(FMUC);
        if (fmuc == null) {
            throw new IllegalArgumentException( "Provided stanza must have an 'fmuc' child element (but does not).");
        }

        final boolean result =
            (stanza instanceof Presence) &&
                stanza.getElement().element( QName.get( "x", "http://jabber.org/protocol/muc") ) != null &&
                stanza.getElement().element( QName.get( "x", "http://jabber.org/protocol/muc#user") ) != null;

        Log.trace( "Stanza from '{}' was determined to {} a stanza containing a FMUC join request.", stanza.getFrom(), result ? "be" : "not be" );
        return result;
    }
}
