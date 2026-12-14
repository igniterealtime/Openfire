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
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.Role;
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
import java.text.ParseException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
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
     * The namespace of the element that marks a presence as a request to join a room (XEP-0045).
     */
    private static final String MUC_NAMESPACE = "http://jabber.org/protocol/muc";

    /**
     * The namespace of the element that carries an occupant's role and affiliation (XEP-0045).
     */
    private static final String MUC_USER_NAMESPACE = "http://jabber.org/protocol/muc#user";

    /**
     * The form of a UUID, which an 'origin_id' must have to be read (R28).
     */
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
            final HistoryRequest history = muc.element("history") == null ? null : new HistoryRequest(muc);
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
        final Instant delayStamp = delayed ? readInstant(delay.attributeValue("stamp")) : null;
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
     * Reads a XEP-0082 date and time, returning null when the value is missing or cannot be parsed (R49).
     */
    private static Instant readInstant(final String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String readOriginId(@Nonnull final Element fmuc) {
        final String value = fmuc.attributeValue("origin_id");
        return value != null && UUID_FORM.matcher(value).matches() ? value : null;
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
        final Presence request = strip(own);
        request.setType(null);
        request.setFrom(fromOccupant);
        request.setTo(toOccupant);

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
        if (sinceOrNull != null) {
            muc.addElement("history").addAttribute("since", XMPPDateTimeFormat.format(Date.from(sinceOrNull)));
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
     * Builds the XMPP Ping with which a room asks its peer to confirm that the link between them works.
     *
     * @param fromRoom the bare address of the local room.
     * @param toRoom the bare address of the peer room.
     * @param id the stanza identifier of the probe.
     * @return the probe.
     */
    static IQ probe(JID fromRoom, JID toRoom, String id) {
        throw new UnsupportedOperationException("Not implemented yet.");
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
        throw new UnsupportedOperationException("Not implemented yet.");
    }

    /**
     * Returns the first key by which a message is recognised: the 'origin_id' of its 'fmuc' element.
     *
     * @param message the message.
     * @return the identity of the message when it is in the form of a UUID, otherwise empty.
     */
    static Optional<String> originId(Message message) {
        throw new UnsupportedOperationException("Not implemented yet.");
    }

    /**
     * Returns the second key by which a message is recognised: the nickname of its author, its 'id' attribute and
     * its body together.
     *
     * @param message the message.
     * @return the key, or empty when the message has no 'id' attribute.
     */
    static Optional<String> fallbackKey(Message message) {
        throw new UnsupportedOperationException("Not implemented yet.");
    }

    // The methods below hold the stanza building and parsing of FMUCHandler as it was before FMUCStanzas existed. They
    // were moved here unchanged, and are replaced by the methods above as the behaviour of FMUCHandler is reworked.

    /**
     * Adds an FMUC child element to the stanza, if such an element does not yet exist.
     *
     * This method provides the functionally opposite implementation of {@link #strip(Packet)}.
     *
     * @param stanza The stanza to which an FMUC child element is to be added.
     * @param sender Representation of the originator of the stanza.
     * @param <S> Type of stanza
     * @return A copy of the stanza, with an added FMUC child element.
     */
    @SuppressWarnings("unchecked")
    static <S extends Packet> S enrichWithFMUCElement( @Nonnull S stanza, @Nonnull MUCOccupant sender )
    {
        // Defensive copy - ensure that the original stanza (that might be routed locally) is not modified).
        final S result = (S) stanza.createCopy();

        final Element fmuc = result.getElement().element(FMUC);
        if ( fmuc != null ) {
            return result;
        }

        final JID from;
        if ( sender.getOccupantJID().getResource() == null ) {
            // This role represents the room itself as the sender. Rooms do not have a 'user' address.
            from = sender.getOccupantJID();
        } else {
            from = sender.getUserAddress();
        }
        result.getElement().addElement( FMUC ).addAttribute( "from", from.toString() );

        return result;
    }

    /**
     * Adds an FMUC child element to the stanza, if such an element does not yet exist.
     *
     * This method provides the functionally opposite implementation of {@link #strip(Packet)}.
     *
     * @param stanza The stanza to which an FMUC child element is to be added.
     * @param sender Representation of the originator of the stanza.
     * @param <S> Type of stanza
     * @return A copy of the stanza, with an added FMUC child element.
     */
    @SuppressWarnings("unchecked")
    static <S extends Packet> S enrichWithFMUCElement( @Nonnull S stanza, @Nonnull JID sender )
    {
        // Defensive copy - ensure that the original stanza (that might be routed locally) is not modified).
        final S result = (S) stanza.createCopy();

        final Element fmuc = result.getElement().element(FMUC);
        if ( fmuc != null ) {
            return result;
        }

        result.getElement().addElement( FMUC ).addAttribute( "from", sender.toString() );

        return result;
    }

    /**
     * Creates a stanza that represents a room 'join' in a MUC room.
     *
     * @param occupantData Representation of the (local) user that caused the join to be initiated.
     * @param canAnyoneDiscoverJID false when the room is semi-anonymous.
     * @return A presence stanza, without addresses and without FMUC child element.
     */
    static Presence generateJoinStanza( @Nonnull MUCOccupant occupantData, final boolean canAnyoneDiscoverJID )
    {
        final Presence joinStanza = new Presence();
        joinStanza.getElement().addElement(QName.get("x", "http://jabber.org/protocol/muc"));
        final Element mucUser = joinStanza.getElement().addElement(QName.get("x", "http://jabber.org/protocol/muc#user"));
        final Element mucUserItem = mucUser.addElement("item");
        mucUserItem.addAttribute("affiliation", occupantData.getAffiliation().toString());
        mucUserItem.addAttribute("role", occupantData.getRole().toString());

        // Don't include the occupant's JID if the room is semi-anon and the new occupant is not a moderator
        if (!canAnyoneDiscoverJID) {
            if (Role.moderator == occupantData.getRole()) {
                mucUserItem.addAttribute("jid", occupantData.getUserAddress().toString());
            }
            else {
                mucUserItem.addAttribute("jid", null);
            }
        }

        return joinStanza;
    }

    /**
     * Creates the stanza with which a joined node informs a joining node that it has left the FMUC node set.
     *
     * @param fromRoom The address of the local room.
     * @param toRoom The address of the joining node.
     * @param addressToFirst true to set the 'to' address before the 'from' address, false for the opposite order. This
     *                       only affects the order of the attributes in the XML representation of the stanza.
     * @return A presence stanza with an FMUC child element that contains a 'left' element.
     */
    static Presence left( @Nonnull final JID fromRoom, @Nonnull final JID toRoom, final boolean addressToFirst )
    {
        final Presence left = new Presence();
        if ( addressToFirst ) {
            left.setTo(toRoom);
            left.setFrom(fromRoom);
        } else {
            left.setFrom(fromRoom);
            left.setTo(toRoom);
        }
        left.getElement().addElement(FMUC).addElement("left");
        return left;
    }

    /**
     * Checks if a stanza is a 'left' notification.
     *
     * @param stanza An FMUC stanza.
     * @return true if the stanza is a presence stanza of which the FMUC child element contains a 'left' element.
     */
    static boolean isFMUCLeft( @Nonnull final Packet stanza )
    {
        return stanza instanceof Presence && stanza.getElement().element(FMUC).element("left") != null;
    }

    /**
     * Creates the stanza with which a joining node informs a joined node that an occupant, which the joining node
     * contributed to the FMUC set, left the room.
     *
     * @param occupantToLeave The occupant.
     * @param peer The address of the joined node.
     * @return A presence stanza with an FMUC child element.
     */
    static Presence generateLeaveStanza( @Nonnull final MUCOccupant occupantToLeave, @Nonnull final JID peer )
    {
        final Presence leave = occupantToLeave.getPresence(); // This returns a copy. Modifications will not be applied to the original.
        leave.setType(Presence.Type.unavailable);
        leave.setTo(new JID(peer.getNode(), peer.getDomain(), occupantToLeave.getNickname()));
        leave.setFrom(occupantToLeave.getOccupantJID());

        // Change (or add) presence information about roles and affiliations
        Element childElement = leave.getChildElement("x", "http://jabber.org/protocol/muc#user");
        if ( childElement == null )
        {
            childElement = leave.addChildElement("x", "http://jabber.org/protocol/muc#user");
        }
        Element item = childElement.element("item");
        if ( item == null )
        {
            item = childElement.addElement("item");
        }
        item.addAttribute("role", "none");

        return enrichWithFMUCElement(leave, occupantToLeave.getReportedFmucAddress() != null ? occupantToLeave.getReportedFmucAddress() : occupantToLeave.getUserAddress());
    }

    /**
     * Creates a stanza that represents an occupant, which joined through a remote node that is now presumably
     * disconnected, leaving the room.
     *
     * @param occupantData The occupant.
     * @return A presence stanza with an FMUC child element.
     */
    static Presence generateDisconnectLeaveStanza( @Nonnull final MUCOccupant occupantData )
    {
        final Presence leave = new Presence();
        leave.setType(Presence.Type.unavailable);
        leave.setTo(occupantData.getOccupantJID());
        leave.setFrom(occupantData.getUserAddress());
        leave.setStatus("FMUC node disconnect");
        return enrichWithFMUCElement( leave, occupantData.getReportedFmucAddress() );
    }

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
     * Reads the role from the presence of an occupant on another FMUC node, using a default when none can be read.
     *
     * @param presence The presence stanza.
     * @return The role in the stanza, or 'participant'.
     */
    static Role parseRole( @Nonnull final Presence presence )
    {
        final Element mucUser = presence.getElement().element(QName.get("x","http://jabber.org/protocol/muc#user"));
        Role role;
        if ( mucUser != null && mucUser.element("item") != null && mucUser.element("item").attributeValue("role") != null ) {
            try {
                role = Role.valueOf(mucUser.element("item").attributeValue("role"));
            } catch ( IllegalArgumentException e ) {
                Log.info( "Cannot parse role as received in FMUC join, using default role instead: {}", presence, e );
                role = Role.participant;
            }
        } else {
            Log.info( "Cannot parse role as received in FMUC join, using default role instead: {}", presence );
            role = Role.participant;
        }
        return role;
    }

    /**
     * Reads the affiliation from the presence of an occupant on another FMUC node, using a default when none can be
     * read.
     *
     * @param presence The presence stanza.
     * @return The affiliation in the stanza, or 'none'.
     */
    static Affiliation parseAffiliation( @Nonnull final Presence presence )
    {
        final Element mucUser = presence.getElement().element(QName.get("x","http://jabber.org/protocol/muc#user"));
        Affiliation affiliation;
        if ( mucUser != null && mucUser.element("item") != null && mucUser.element("item").attributeValue("affiliation") != null ) {
            try {
                affiliation = Affiliation.valueOf(mucUser.element("item").attributeValue("affiliation"));
            } catch ( IllegalArgumentException e ) {
                Log.info( "Cannot parse affiliation as received in FMUC join, using default role instead: {}", presence, e );
                affiliation = Affiliation.none;
            }
        } else {
            Log.info( "Cannot parse affiliation as received in FMUC join, using default role instead: {}", presence );
            affiliation = Affiliation.none;
        }
        return affiliation;
    }

    /**
     * Reads the original time of a history message that was received as part of an FMUC join.
     *
     * @param message The history message.
     * @return The value of the 'stamp' attribute of the delay element, or null when there is none that can be parsed.
     */
    static Date parseDelayStamp( @Nonnull final Message message )
    {
        Date sentDate;
        final Element delay = message.getChildElement("delay", "urn:xmpp:delay");
        if (delay != null) {
            final String stamp = delay.attributeValue("stamp");
            try {
                sentDate = new XMPPDateTimeFormat().parseString(stamp);
            } catch (ParseException e) {
                Log.warn("Cannot parse 'stamp' from delay element in message as received in FMUC join: {}", message, e);
                sentDate = null;
            }
        } else {
            sentDate = null;
            Log.warn("Missing delay element in message received in FMUC join: {}", message);
        }
        return sentDate;
    }

    /**
     * Creates the stanza with which a joined node informs a joining node of one of its occupants, when it accepts a
     * join request.
     *
     * @param occupant The occupant.
     * @param joiningPeer The address of the joining node.
     * @return A presence stanza with an FMUC child element.
     */
    static Presence generateOccupantPresence( @Nonnull final MUCOccupant occupant, @Nonnull final JID joiningPeer )
    {
        // TODO can we use occupant.getPresence() for this?
        // TODO do we need to worry about who we're exposing data to?
        final Presence presence = new Presence();
        presence.setFrom( occupant.getOccupantJID() );
        presence.setTo( joiningPeer );
        final Presence enriched = enrichWithFMUCElement( presence, occupant );
        final Element xitem = enriched.addChildElement( "x", "http://jabber.org/protocol/muc#user" ).addElement( "item" );
        xitem.addAttribute( "affiliation", occupant.getAffiliation().toString() );
        xitem.addAttribute( "role", occupant.getRole().toString() );
        xitem.addAttribute( "jid", occupant.getOccupantJID().toString() );
        return enriched;
    }

    /**
     * Creates the stanza with which a joined node sends a message from its history, or its subject, to a joining
     * node, when it accepts a join request.
     *
     * @param message The message as it is stored by the room: the original stanza, with original addressing.
     * @param room The address of the local room.
     * @param joiningPeer The address of the joining node.
     * @return A message stanza with an FMUC child element.
     */
    static Message generateStoredMessage( @Nonnull final Message message, @Nonnull final JID room, @Nonnull final JID joiningPeer )
    {
        final JID originalAuthorUserAddress = message.getFrom();
        final JID originalAuthorRoleAddress = new JID( room.getNode(), room.getDomain(), originalAuthorUserAddress.getResource() );

        final Message enriched = enrichWithFMUCElement( message, originalAuthorUserAddress );

        // Correct the addressing of the stanza.
        enriched.setFrom( originalAuthorRoleAddress );
        enriched.setTo( joiningPeer );
        return enriched;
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
