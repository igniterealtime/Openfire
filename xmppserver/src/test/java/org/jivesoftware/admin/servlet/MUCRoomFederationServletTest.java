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
package org.jivesoftware.admin.servlet;

import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.jivesoftware.openfire.muc.spi.FMUCServiceSettings;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.xmpp.packet.JID;

import javax.servlet.RequestDispatcher;
import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.Lock;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests of the Federation page of a room: settings are changed only by a form that is posted with the page's
 * CSRF token, and while holding the room's lock.
 *
 * @author Matthew Vivian
 */
public class MUCRoomFederationServletTest
{
    private static final JID ROOM = new JID("lounge", "conference.example.org", null);

    private final MUCRoom room = mock(MUCRoom.class);
    private final Lock lock = mock(Lock.class);
    private final MultiUserChatService service = mock(MultiUserChatService.class);
    private final FMUCServiceSettings settings = mock(FMUCServiceSettings.class);
    private final HttpServletResponse response = mock(HttpServletResponse.class);

    private MUCRoomFederationServlet servlet() {
        when(room.getJID()).thenReturn(ROOM);
        when(room.getFmucInboundNodes()).thenReturn(Set.of());
        when(service.getChatRoom("lounge")).thenReturn(room);
        when(service.getChatRoomLock("lounge")).thenReturn(lock);
        when(service.getServiceName()).thenReturn("conference");
        return new MUCRoomFederationServlet(address -> service, name -> settings) {
            @Override
            protected void logEvent(final HttpServletRequest request, final HttpServletResponse response, final String summary, final String details) {
                // Not written in a unit test.
            }
        };
    }

    private static HttpServletRequest request(final String method, final String csrfCookie, final Map<String, String> parameters) {
        final HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn(method);
        when(request.getCookies()).thenReturn(csrfCookie == null ? null : new Cookie[] {new Cookie("csrf", csrfCookie)});
        when(request.getParameter(anyString())).thenAnswer(invocation -> parameters.get(invocation.<String>getArgument(0)));
        when(request.getRequestDispatcher(anyString())).thenReturn(mock(RequestDispatcher.class));
        when(request.getServerName()).thenReturn("localhost");
        return request;
    }

    private static Map<String, String> saveForm(final String csrf) {
        final Map<String, String> parameters = new HashMap<>();
        parameters.put("roomJID", ROOM.toBareJID());
        parameters.put("save", "true");
        parameters.put("csrf", csrf);
        parameters.put("fmuc-enabled", "on");
        parameters.put("roomconfig_fmuc_outbound_jid", "");
        return parameters;
    }

    @Test
    @Tag("fmuc-R70")
    public void postWithTheTokenSavesTheSettingsWhileHoldingTheRoomsLock() throws Exception {
        // Arrange
        final MUCRoomFederationServlet servlet = servlet();
        final HttpServletRequest request = request("POST", "token", saveForm("token"));

        // Act
        servlet.doPost(request, response);

        // Assert
        // The room's lock is taken before its settings change and released once they are stored. (Mockito does not take a
        // description in an InOrder verification.)
        final InOrder order = inOrder(lock, room);
        order.verify(lock).lock();
        order.verify(room).setFmucEnabled(true);
        order.verify(room).saveToDB();
        order.verify(lock).unlock();
        verify(response, times(1).description("the page reports success")).sendRedirect("muc-room-federation.jsp?success=true&roomJID=lounge%40conference.example.org");
    }

    @Test
    @Tag("fmuc-R70")
    public void postWithoutTheTokenChangesNothing() throws Exception {
        // Arrange
        final MUCRoomFederationServlet servlet = servlet();
        final HttpServletRequest request = request("POST", "token", saveForm("forged"));

        // Act
        servlet.doPost(request, response);

        // Assert
        verify(room, never().description("nothing may be saved without the page's CSRF token")).setFmucEnabled(anyBoolean());
        verify(service, never().description("no federation may be stopped without the page's CSRF token")).syncChatRoom(any());
        verify(request, times(1).description("the page is shown again, with the CSRF error")).setAttribute(eq("errors"), argThat(errors -> ((Map<?, ?>) errors).containsKey("csrf")));
        verify(response, never().description("a refused post is not redirected as if it succeeded")).sendRedirect(anyString());
    }

    @Test
    @Tag("fmuc-R70")
    public void saveThatFailsLeavesTheRoomsSettingsAsTheyWere() throws Exception {
        // Arrange: the room does not federate and permits no room; storing the room fails.
        final MUCRoomFederationServlet servlet = servlet();
        when(room.isFmucEnabled()).thenReturn(false);
        when(room.getFmucOutboundNode()).thenReturn(null);
        org.mockito.Mockito.doThrow(new IllegalStateException("database unavailable")).when(room).saveToDB();
        final Map<String, String> parameters = saveForm("token");
        parameters.put("roomconfig_fmuc_inbound_jids", "lounge@conference.north.example");
        parameters.put("fmuc-remote-kicks", "false");
        final HttpServletRequest request = request("POST", "token", parameters);

        // Act
        servlet.doPost(request, response);

        // Assert
        final InOrder order = inOrder(room);
        order.verify(room).setFmucEnabled(true);
        order.verify(room).setFmucEnabled(false);
        verify(room, times(1).description("the permitted rooms that were set are put back")).setFmucInboundNodes(Set.of());
        verify(settings, never().description("the kick setting, which is stored at once, is not changed by a save that fails")).setRoomRemoteKicks(anyString(), any());
        verify(service, never().description("a failed save is not passed to other cluster nodes")).syncChatRoom(any());
        verify(request, times(1).description("the page is shown again, with the error")).setAttribute(eq("errors"), argThat(errors -> ((Map<?, ?>) errors).containsKey("fmuchandler")));
    }

    @Test
    @Tag("fmuc-R70")
    public void formWithAnErrorIsShownAgainAsEntered() throws Exception {
        // Arrange: the room has no settings; the form permits two rooms, one of them not a room's address.
        final MUCRoomFederationServlet servlet = servlet();
        final Map<String, String> parameters = saveForm("token");
        parameters.put("roomconfig_fmuc_outbound_jid", "lounge@conference.south.example");
        parameters.put("roomconfig_fmuc_inbound_jids", "lounge@conference.north.example\nnot a room");
        parameters.put("fmuc-remote-kicks", "false");
        final HttpServletRequest request = request("POST", "token", parameters);

        // Act
        servlet.doPost(request, response);

        // Assert
        verify(room, never().description("a form with an error changes nothing")).setFmucEnabled(anyBoolean());
        verify(request, times(1).description("the room to join is shown as entered")).setAttribute("fmucOutboundJID", "lounge@conference.south.example");
        verify(request, times(1).description("the permitted rooms are shown as entered, so that one wrong line need not be typed again")).setAttribute("fmucInboundJIDs", "lounge@conference.north.example\nnot a room");
        verify(request, times(1).description("the federation box is shown as ticked")).setAttribute("fmucEnabledShown", true);
        verify(request, times(1).description("the kick setting is shown as chosen")).setAttribute("roomRemoteKicks", "false");
    }

    @Test
    @Tag("fmuc-R71")
    public void getWithTheTokenNeitherSavesNorStops() throws Exception {
        // Arrange
        final MUCRoomFederationServlet servlet = servlet();
        final Map<String, String> parameters = saveForm("token");
        parameters.put("stopSession", "lounge@conference.north.example");
        final HttpServletRequest request = request("GET", "token", parameters);

        // Act
        servlet.doGet(request, response);

        // Assert
        verify(room, never().description("settings are changed only by a form that is posted")).setFmucEnabled(anyBoolean());
        verify(lock, never().description("a federation is stopped only by a form that is posted")).lock();
        verify(request, times(1).description("the page is shown again, with the error")).setAttribute(eq("errors"), eq(Map.of("csrf", "Not a POST request")));
    }
}
