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

import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.PacketRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.Affiliation;
import org.jivesoftware.openfire.muc.ForbiddenException;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.Role;
import org.jivesoftware.openfire.user.UserNotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests that verify the implementation of {@link IQAdminHandler}.
 *
 * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3452">OF-3452</a>
 */
@ExtendWith(MockitoExtension.class)
public class IQAdminHandlerTest
{
    private static final JID MEMBER = new JID("member", "example.org", null);

    @Mock
    private MUCRoom room;

    @Mock
    private MUCOccupant actor;

    @Mock
    private XMPPServer xmppServer;

    @Mock
    private PacketRouter packetRouter;

    /**
     * Sets up an Openfire home directory and disables database persistence, so that configuration can be read.
     */
    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    /**
     * Installs a server instance that routes replies to a mock, so that they can be inspected.
     */
    @BeforeEach
    public void setUp() {
        lenient().when(xmppServer.getPacketRouter()).thenReturn(packetRouter);
        //noinspection deprecation
        XMPPServer.setInstance(xmppServer);
    }

    /**
     * Removes the server instance that was installed for the test.
     */
    @AfterEach
    public void tearDown() {
        //noinspection deprecation
        XMPPServer.setInstance(null);
        Fixtures.clearExistingProperties();
    }

    /**
     * Verifies that in a semi-anonymous room, a member cannot retrieve the member list, as that list contains the real
     * JID of each member.
     */
    @Test
    public void testMemberCannotRetrieveMemberListInSemiAnonymousRoom() {
        // Setup test fixture.
        when(room.canAnyoneDiscoverJID()).thenReturn(false);
        when(actor.getAffiliation()).thenReturn(Affiliation.member);
        final IQAdminHandler handler = new IQAdminHandler(room);

        // Execute system under test & Verify result.
        assertThrows(ForbiddenException.class, () -> handler.handleIQ(createMemberListRequest(), actor), "A member should not be able to retrieve the member list of a semi-anonymous room.");
        verify(room, never().description("The members of a semi-anonymous room should not be read for a member that is refused the member list.")).getMembers();
    }

    /**
     * Verifies that in a semi-anonymous room, a user that has no affiliation with the room cannot retrieve the member
     * list.
     */
    @Test
    public void testUnaffiliatedUserCannotRetrieveMemberListInSemiAnonymousRoom() {
        // Setup test fixture.
        when(room.canAnyoneDiscoverJID()).thenReturn(false);
        when(actor.getAffiliation()).thenReturn(Affiliation.none);
        final IQAdminHandler handler = new IQAdminHandler(room);

        // Execute system under test & Verify result.
        assertThrows(ForbiddenException.class, () -> handler.handleIQ(createMemberListRequest(), actor), "A user without an affiliation should not be able to retrieve the member list of a semi-anonymous room.");
        verify(room, never().description("The members of a semi-anonymous room should not be read for an unaffiliated user that is refused the member list.")).getMembers();
    }

    /**
     * Verifies that in a room that is both members-only and semi-anonymous, a member cannot retrieve the member list,
     * even though a members-only room otherwise allows members to retrieve it.
     */
    @Test
    public void testMemberCannotRetrieveMemberListInMembersOnlySemiAnonymousRoom() {
        // Setup test fixture.
        when(room.isMembersOnly()).thenReturn(true);
        when(room.canAnyoneDiscoverJID()).thenReturn(false);
        when(actor.getAffiliation()).thenReturn(Affiliation.member);
        final IQAdminHandler handler = new IQAdminHandler(room);

        // Execute system under test & Verify result.
        assertThrows(ForbiddenException.class, () -> handler.handleIQ(createMemberListRequest(), actor), "A member should not be able to retrieve the member list of a room that is both members-only and semi-anonymous.");
        verify(room, never().description("The members of a members-only, semi-anonymous room should not be read for a member that is refused the member list.")).getMembers();
    }

    /**
     * Verifies that in a semi-anonymous room, an admin can retrieve the member list, including the real JID of each
     * member.
     */
    @Test
    public void testAdminCanRetrieveMemberListInSemiAnonymousRoom() throws Exception {
        // Setup test fixture.
        lenient().when(room.canAnyoneDiscoverJID()).thenReturn(false);
        when(room.getMembers()).thenReturn(List.of(MEMBER));
        when(room.getOccupantsByBareJID(MEMBER)).thenThrow(new UserNotFoundException());
        when(actor.getAffiliation()).thenReturn(Affiliation.admin);
        final IQAdminHandler handler = new IQAdminHandler(room);

        // Execute system under test.
        handler.handleIQ(createMemberListRequest(), actor);

        // Verify result.
        assertEquals(List.of(MEMBER.toString()), getJidsInReply(), "An admin should receive the member list, including the real JID of each member, of a semi-anonymous room.");
    }

    /**
     * Verifies that in a semi-anonymous room, an owner can retrieve the member list, including the real JID of each
     * member.
     */
    @Test
    public void testOwnerCanRetrieveMemberListInSemiAnonymousRoom() throws Exception {
        // Setup test fixture.
        lenient().when(room.canAnyoneDiscoverJID()).thenReturn(false);
        when(room.getMembers()).thenReturn(List.of(MEMBER));
        when(room.getOccupantsByBareJID(MEMBER)).thenThrow(new UserNotFoundException());
        when(actor.getAffiliation()).thenReturn(Affiliation.owner);
        final IQAdminHandler handler = new IQAdminHandler(room);

        // Execute system under test.
        handler.handleIQ(createMemberListRequest(), actor);

        // Verify result.
        assertEquals(List.of(MEMBER.toString()), getJidsInReply(), "An owner should receive the member list, including the real JID of each member, of a semi-anonymous room.");
    }

    /**
     * Verifies that in a non-anonymous room, a member can still retrieve the member list.
     */
    @Test
    public void testMemberCanRetrieveMemberListInNonAnonymousRoom() throws Exception {
        // Setup test fixture.
        lenient().when(room.canAnyoneDiscoverJID()).thenReturn(true);
        when(room.getMembers()).thenReturn(List.of(MEMBER));
        when(room.getOccupantsByBareJID(MEMBER)).thenThrow(new UserNotFoundException());
        when(actor.getAffiliation()).thenReturn(Affiliation.member);
        lenient().when(actor.getRole()).thenReturn(Role.participant);
        final IQAdminHandler handler = new IQAdminHandler(room);

        // Execute system under test.
        handler.handleIQ(createMemberListRequest(), actor);

        // Verify result.
        assertEquals(List.of(MEMBER.toString()), getJidsInReply(), "A member should receive the member list of a non-anonymous room.");
    }

    /**
     * Creates a request for the member list of the room.
     */
    private static IQ createMemberListRequest() {
        final IQ request = new IQ(IQ.Type.get);
        request.setFrom(new JID("requester", "example.org", "desktop"));
        request.setTo(new JID("room", "conference.example.org", null));
        request.setChildElement("query", "http://jabber.org/protocol/muc#admin").addElement("item").addAttribute("affiliation", "member");
        return request;
    }

    /**
     * Returns the 'jid' attribute values of the items in the reply that was routed by the handler.
     */
    private List<String> getJidsInReply() {
        final ArgumentCaptor<IQ> captor = ArgumentCaptor.forClass(IQ.class);
        verify(packetRouter, description("The handler should have routed a reply to the request for the member list.")).route(captor.capture());
        final IQ reply = captor.getValue();
        assertEquals(IQ.Type.result, reply.getType(), "The request for the member list should have been answered with a result.");
        return reply.getChildElement().elements("item").stream().map(item -> item.attributeValue("jid")).toList();
    }
}
