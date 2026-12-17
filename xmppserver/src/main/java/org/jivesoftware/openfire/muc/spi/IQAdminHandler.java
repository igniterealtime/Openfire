/*
 * Copyright (C) 2004-2008 Jive Software, 2017-2026 Ignite Realtime Foundation. All rights reserved.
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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.dom4j.Element;
import org.jivesoftware.openfire.SessionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.group.Group;
import org.jivesoftware.openfire.group.GroupJID;
import org.jivesoftware.openfire.group.GroupManager;
import org.jivesoftware.openfire.group.GroupNotFoundException;
import org.jivesoftware.openfire.muc.*;
import org.jivesoftware.openfire.user.UserNotFoundException;
import org.jivesoftware.util.JiveGlobals;
import org.jivesoftware.util.LocaleUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * A handler for the IQ packet with namespace http://jabber.org/protocol/muc#admin. This kind of 
 * packets are usually sent by room admins. So this handler provides the necessary functionality
 * to support administrator requirements such as: managing room members/outcasts/etc., kicking 
 * occupants and banning users.
 *
 * @author Gaston Dombiak
 */
public class IQAdminHandler {
    
    private static final Logger logger = LoggerFactory.getLogger(IQAdminHandler.class);

    private final MUCRoom room;

    private final boolean skipInvite;

    public IQAdminHandler(MUCRoom chatroom) {
        this.room = chatroom;
        this.skipInvite = JiveGlobals.getBooleanProperty("xmpp.muc.skipInvite", false);
    }

    /**
     * Handles the IQ packet sent by an owner or admin of the room. Possible actions are:
     * <ul>
     * <li>Return the list of participants</li>
     * <li>Return the list of moderators</li>
     * <li>Return the list of members</li>
     * <li>Return the list of outcasts</li>
     * <li>Change user's affiliation to member</li>
     * <li>Change user's affiliation to outcast</li>
     * <li>Change user's affiliation to none</li>
     * <li>Change occupant's affiliation to moderator</li>
     * <li>Change occupant's affiliation to participant</li>
     * <li>Change occupant's affiliation to visitor</li>
     * <li>Kick occupants from the room</li>
     * </ul>
     *
     * @param packet the IQ packet sent by an owner or admin of the room.
     * @param actorOccupant the occupant data of the user that sent the request packet.
     * @throws ForbiddenException If the user is not allowed to perform his request.
     * @throws ConflictException If the desired room nickname is already reserved for the room or
     *                           if the room was going to lose all of its owners.
     * @throws NotAllowedException Thrown if trying to ban an owner or an administrator.
     * @throws CannotBeInvitedException If the user being invited as a result of being added to a members-only room still does not have permission
     */
    public void handleIQ(@Nonnull final IQ packet, @Nullable final MUCOccupant actorOccupant) throws ForbiddenException, ConflictException,
            NotAllowedException, CannotBeInvitedException {

        final Affiliation senderAffiliation = actorOccupant != null ? actorOccupant.getAffiliation() : room.getAffiliation(packet.getFrom());
        final Role senderRole = actorOccupant != null ? actorOccupant.getRole() : null;

        IQ reply = IQ.createResultIQ(packet);
        Element element = packet.getChildElement();

        // Analyze the action to perform based on the included element
        List<Element> itemsList = element.elements("item");
        
        // A kick of an occupant known through another room of a federated room is relayed to that room, and the reply
        // waits until the occupant has left (XEP-0289), as XEP-0045 section 8.2 asks. Otherwise the reply is sent once the items are handled.
        final FMUCKickAnswer answer = new FMUCKickAnswer(reply, answered -> {
            if (answered.getTo() != null) {
                // Send a reply only if the sender of the original packet was from a real JID. (i.e. not
                // a packet generated locally)
                XMPPServer.getInstance().getPacketRouter().route(answered);
            }
        });
        if (!itemsList.isEmpty()) {
            boolean handled = false;
            try {
                handleItemsElement(senderAffiliation, senderRole, itemsList, reply, answer);
                handled = true;
            } finally {
                if (!handled) {
                    // The caller answers the request with the error; no relayed kick answers it again.
                    answer.discard();
                }
            }
        }
        else {
            // An unknown and possibly incorrect element was included in the query
            // element so answer a BAD_REQUEST error
            reply.setChildElement(packet.getChildElement().createCopy());
            reply.setError(PacketError.Condition.bad_request);
        }
        answer.release();
    }

    /**
     * Handles packets that includes item elements. Depending on the item's attributes the
     * interpretation of the request may differ. For example, an item that only contains the
     * "affiliation" attribute is requesting the list of participants or members. Whilst if the item
     * contains the affiliation together with a jid means that the client is changing the
     * affiliation of the requested jid.
     *
     * @param senderAffiliation   the room affiliation of the user that sent the request packet.
     * @param senderRole          the room orle of the user that sent the request packet.
     * @param itemsList           the list of items sent by the client.
     * @param reply               the iq packet that will be sent back as a reply to the client's request.
     * @param answer              the answer that a kick relayed to another room of a federated room waits on.
     * @throws ForbiddenException If the user is not allowed to perform his request.
     * @throws ConflictException  If the desired room nickname is already reserved for the room or if the room was going to lose all of its owners.
     * @throws NotAllowedException Thrown if trying to ban an owner or an administrator.
     * @throws CannotBeInvitedException If the user being invited as a result of being added to a members-only room still does not have permission
     */
    private void handleItemsElement(@Nonnull final Affiliation senderAffiliation, @Nullable final Role senderRole, @Nonnull final List<Element> itemsList, @Nonnull final IQ reply, @Nonnull final FMUCKickAnswer answer)
            throws ForbiddenException, ConflictException, NotAllowedException, CannotBeInvitedException {
        String affiliation;
        String roleAttribute;
        boolean hasJID = itemsList.get(0).attributeValue("jid") != null;
        boolean hasNick = itemsList.get(0).attributeValue("nick") != null;
        // Check if the client is requesting or changing the list of moderators/members/etc.
        if (!hasJID && !hasNick) {
            // The client is requesting the list of moderators/members/participants/outcasts

            // Create the result that will hold an item for each
            // moderator/member/participant/outcast
            Element result = reply.setChildElement("query", "http://jabber.org/protocol/muc#admin");

            for (final Element item : itemsList) {
                affiliation = item.attributeValue("affiliation");
                roleAttribute = item.attributeValue("role");

                Element metaData;
                if ("outcast".equals(affiliation)) {
                    // The client is requesting the list of outcasts
                    if (Affiliation.admin != senderAffiliation
                            && Affiliation.owner != senderAffiliation) {
                        throw new ForbiddenException();
                    }
                    for (JID jid : room.getOutcasts()) {
                        if (GroupJID.isGroup(jid)) {
                            try {
                                // add each group member to the result (clients don't understand groups)
                                Group group = GroupManager.getInstance().getGroup(jid);
                                for (JID groupMember : group.getAll()) {
                                    metaData = addAffiliationToResult(affiliation, result, groupMember);
                                }
                            } catch (GroupNotFoundException gnfe) {
                                logger.warn("Invalid group JID in the outcast list: " + jid);
                            }
                        } else {
                            metaData = addAffiliationToResult(affiliation, result, jid);
                        }
                    }

                } else if ("member".equals(affiliation)) {
                    // The client is requesting the list of members
                    // In a members-only room members can get the list of members
                    if (room.isMembersOnly()
                            && Affiliation.member != senderAffiliation
                            && Affiliation.admin != senderAffiliation
                            && Affiliation.owner != senderAffiliation) {
                        throw new ForbiddenException();
                    }
                    // In a semi-anonymous room the list (which exposes the real JID of each member) can only be
                    // retrieved by admins and owners
                    if (!room.canAnyoneDiscoverJID()
                            && Affiliation.admin != senderAffiliation
                            && Affiliation.owner != senderAffiliation) {
                        throw new ForbiddenException();
                    }
                    for (JID jid : room.getMembers()) {
                        if (GroupJID.isGroup(jid)) {
                            try {
                                // add each group member to the result (clients don't understand groups)
                                Group group = GroupManager.getInstance().getGroup(jid);
                                for (JID groupMember : group.getAll()) {
                                    metaData = addAffiliationToResult(affiliation, result, groupMember);
                                }
                            } catch (GroupNotFoundException gnfe) {
                                logger.warn("Invalid group JID in the member list: " + jid);
                            }
                        } else {
                            metaData = addAffiliationToResult(affiliation, result, jid);
                        }
                    }
                } else if ("moderator".equals(roleAttribute)) {
                    // The client is requesting the list of moderators
                    if (Affiliation.admin != senderAffiliation
                            && Affiliation.owner != senderAffiliation) {
                        throw new ForbiddenException();
                    }
                    for (MUCOccupant role : room.getModerators()) {
                        metaData = result.addElement("item", "http://jabber.org/protocol/muc#admin");
                        metaData.addAttribute("role", "moderator");
                        if (!role.isFmucAddressWithheld()) { // An FMUC node withheld this occupant's address (XEP-0289).
                            metaData.addAttribute("jid", role.getUserAddress().toString());
                        }
                        metaData.addAttribute("nick", role.getNickname());
                        metaData.addAttribute("affiliation", role.getAffiliation().toString());
                    }
                } else if ("participant".equals(roleAttribute)) {
                    // The client is requesting the list of participants
                    if (Role.moderator != senderRole) {
                        throw new ForbiddenException();
                    }
                    for (MUCOccupant role : room.getParticipants()) {
                        metaData = result.addElement("item", "http://jabber.org/protocol/muc#admin");
                        metaData.addAttribute("role", "participant");
                        if (!role.isFmucAddressWithheld()) { // An FMUC node withheld this occupant's address (XEP-0289).
                            metaData.addAttribute("jid", role.getUserAddress().toString());
                        }
                        metaData.addAttribute("nick", role.getNickname());
                        metaData.addAttribute("affiliation", role.getAffiliation().toString());
                    }
                } else if ("owner".equals(affiliation)) {
                    // The client is requesting the list of owners
                    if (!room.canAnyoneDiscoverJID() && Affiliation.owner != senderAffiliation) {
                        throw new ForbiddenException();
                    }

                    for (JID jid : room.getOwners()) {
                        if (GroupJID.isGroup(jid)) {
                            try {
                                // add each group member to the result (clients don't understand groups)
                                Group group = GroupManager.getInstance().getGroup(jid);
                                for (JID groupMember : group.getAll()) {
                                    metaData = addAffiliationToResult(affiliation, result, groupMember);
                                }
                            } catch (GroupNotFoundException gnfe) {
                                logger.warn("Invalid group JID in the owner list: " + jid);
                            }
                        } else {
                            metaData = addAffiliationToResult(affiliation, result, jid);
                        }
                    }
                } else if ("admin".equals(affiliation)) {
                    // The client is requesting the list of admins
                    if (!room.canAnyoneDiscoverJID() && Affiliation.owner != senderAffiliation) {
                        throw new ForbiddenException();
                    }

                    for (JID jid : room.getAdmins()) {
                        if (GroupJID.isGroup(jid)) {
                            try {
                                // add each group member to the result (clients don't understand groups)
                                Group group = GroupManager.getInstance().getGroup(jid);
                                for (JID groupMember : group.getAll()) {
                                    metaData = addAffiliationToResult(affiliation, result, groupMember);
                                }
                            } catch (GroupNotFoundException gnfe) {
                                logger.warn("Invalid group JID in the admin list: " + jid);
                            }
                        } else {
                            metaData = addAffiliationToResult(affiliation, result, jid);
                        }
                    }
                } else {
                    reply.setError(PacketError.Condition.bad_request);
                }
            }
        }
        else {
            // The client is modifying the list of moderators/members/participants/outcasts
            String nick;
            String target;
            boolean hasAffiliation;

            // Keep a registry of the updated presences
            List<Presence> presences = new ArrayList<>(itemsList.size());

            // Collect the new affiliations or roles for the specified jids
            for (final Element item : itemsList) {
                try {
                    affiliation = item.attributeValue("affiliation");
                    hasAffiliation = affiliation != null;
                    target = (hasAffiliation ? affiliation : item.attributeValue("role"));
                    List<JID> jids = new ArrayList<>();
                    // jid could be of the form "full JID" or "bare JID" depending if we are
                    // going to change a role or an affiliation
                    nick = item.attributeValue("nick");
                    if (hasJID) {
                        // could be a group JID
                        jids.add(GroupJID.fromString(item.attributeValue("jid")));
                    } else {
                        // A nickname is held by one user on one route into the room: by the sessions with which a user
                        // joined directly, or by those that one node of a federated room (XEP-0289) announced. The
                        // nickname therefore says which occupants are meant, where the user's address would not: the
                        // same user can be in the room both directly and through a node, under two nicknames.
                        final List<MUCOccupant> named = room.getOccupantsByNickname(nick);
                        if (hasAffiliation && named.stream().anyMatch(MUCOccupant::isFmucAddressWithheld)) {
                            // The node through which the occupant is known withheld its real address (XEP-0289). An
                            // affiliation is held by an address: granting one by the nickname would put the address in
                            // the room's lists, tied to the nickname, for those who may read them (R38).
                            throw new NotAllowedException();
                        }
                        if (!hasAffiliation && named.stream().anyMatch(MUCOccupant::isRemoteFmuc)) {
                            // The role of an occupant known through a node is governed by that node: a request to
                            // change it is refused, and a kick is sent to that node for the occupants named.
                            if (!"none".equals(target)) {
                                throw new NotAllowedException();
                            }
                            if (Role.moderator != senderRole) {
                                throw new ForbiddenException();
                            }
                            presences.addAll(room.kickRemoteOccupants(named, senderAffiliation, senderRole, reply.getTo(), item.elementTextTrim("reason"), answer));
                            continue;
                        }
                        // Get the JID based on the requested nick
                        for (MUCOccupant role : named) {
                            if (!jids.contains(role.getUserAddress())) {
                                jids.add(role.getUserAddress());
                            }
                        }
                    }

                    for (JID jid : jids) {
                        // The role of an occupant known through another node of a federated room (XEP-0289) is
                        // governed by that node: a request to change it is refused. A kick is sent to that node,
                        // which decides whether its user leaves it, or refused when it cannot be sent.
                        if (!hasAffiliation && !"none".equals(target) && room.isKnownOnlyThroughFmuc(jid)) {
                            throw new NotAllowedException();
                        }
                        switch (target) {
                            case "moderator":
                                // Add the user as a moderator of the room based on the full JID
                                presences.addAll(room.addModerator(jid, senderAffiliation));
                                break;

                            case "owner":
                                presences.addAll(room.addOwner(jid, senderAffiliation));
                                break;

                            case "admin":
                                presences.addAll(room.addAdmin(jid, senderAffiliation));
                                break;

                            case "participant":
                                // Add the user as a participant of the room based on the full JID
                                presences.addAll(room.addParticipant(jid,
                                    item.elementTextTrim("reason"),
                                    senderAffiliation, senderRole));
                                break;

                            case "visitor":
                                // Add the user as a visitor of the room based on the full JID
                                presences.addAll(room.addVisitor(jid, senderAffiliation, senderRole));
                                break;

                            case "member":
                                // Add the user as a member of the room based on the bare JID
                                boolean hadAffiliation = room.getAffiliation(jid) != Affiliation.none;
                                presences.addAll(room.addMember(jid, nick, senderAffiliation));
                                // If the user had an affiliation don't send an invitation. Otherwise
                                // send an invitation if the room is members-only and skipping invites
                                // are not disabled system-wide xmpp.muc.skipInvite
                                if (!skipInvite && !hadAffiliation && room.isMembersOnly()) {
                                    List<JID> invitees = new ArrayList<>();
                                    if (GroupJID.isGroup(jid)) {
                                        try {
                                            Group group = GroupManager.getInstance().getGroup(jid);
                                            invitees.addAll(group.getAll());
                                        } catch (GroupNotFoundException gnfe) {
                                            logger.error("Failed to send invitations for group members", gnfe);
                                        }
                                    } else {
                                        invitees.add(jid);
                                    }
                                    for (JID invitee : invitees) {
                                        room.sendInvitation(invitee, null, senderAffiliation, reply.getTo(), null);
                                    }
                                }
                                break;

                            case "outcast":
                                JID originator = reply.getTo();
                                if (originator != null && originator.asBareJID().equals(jid.asBareJID())) {
                                    // Admins/owners cannot ban themselves (OF-2844)
                                    final Locale localeForSession = SessionManager.getInstance().getLocaleForSession(originator);
                                    reply.setError(PacketError.Condition.conflict);
                                    reply.getError().setText(LocaleUtils.getLocalizedString("muc.room.affiliations.error_banning_self", localeForSession), localeForSession != null ? localeForSession.getLanguage() : null);
                                } else if (senderAffiliation == Affiliation.admin && room.getAffiliation(jid) == Affiliation.owner) {
                                    // Admins cannot ban owners (OF-2843)
                                    final Locale localeForSession = SessionManager.getInstance().getLocaleForSession(originator);
                                    reply.setError(PacketError.Condition.not_allowed);
                                    reply.getError().setText(LocaleUtils.getLocalizedString("muc.room.affiliations.error_banning_owner_by_admin", localeForSession), localeForSession != null ? localeForSession.getLanguage() : null);
                                } else {
                                    // Add the user as an outcast of the room based on the bare JID
                                    presences.addAll(room.addOutcast(jid, item.elementTextTrim("reason"), originator, senderAffiliation, senderRole));
                                }
                                break;

                            case "none":
                                if (hasAffiliation) {
                                    // Set that this jid has a NONE affiliation based on the bare JID
                                    presences.addAll(room.addNone(jid, senderAffiliation));
                                } else {
                                    // Kick the user from the room
                                    if (Role.moderator != senderRole) {
                                        throw new ForbiddenException();
                                    }
                                    presences.addAll(room.kickOccupant(jid, senderAffiliation, senderRole, reply.getTo(), null, item.elementTextTrim("reason"), 307, answer));
                                }
                                break;

                            default:
                                reply.setError(PacketError.Condition.bad_request);
                                break;
                        }
                    }
                }
                catch (UserNotFoundException e) {
                    // Do nothing
                }
            }

            // Send the updated presences to the room occupants
            for (Presence presence : presences) {
                room.send(presence, room.getSelfRepresentation());
            }
        }
    }

    private Element addAffiliationToResult(String affiliation, Element parent, JID jid) {
        Element result = parent.addElement("item", "http://jabber.org/protocol/muc#admin");
        result.addAttribute("affiliation", affiliation);
        result.addAttribute("jid", jid.toString());
        try {
            // An occupant whose real address a node of a federated room withheld (XEP-0289) is not tied to the address
            // in the list: its nickname and role would reveal who holds it (R38).
            room.getOccupantsByBareJID(jid).stream()
                .filter(occupant -> !occupant.isFmucAddressWithheld())
                .findFirst()
                .ifPresent(occupant -> {
                    result.addAttribute("role", occupant.getRole().toString());
                    result.addAttribute("nick", occupant.getNickname());
                });
        }
        catch (UserNotFoundException e) {
            // the JID is not currently an occupant
        }
        return result;
    }
}
