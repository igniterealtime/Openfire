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

import com.google.common.annotations.VisibleForTesting;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.jivesoftware.openfire.muc.spi.FMUCConfigurationCheck;
import org.jivesoftware.openfire.muc.spi.FMUCMode;
import org.jivesoftware.openfire.muc.spi.FMUCServiceCoordinator;
import org.jivesoftware.openfire.muc.spi.FMUCServiceSettings;
import org.jivesoftware.openfire.muc.spi.RoomFederationForm;
import org.jivesoftware.util.CookieUtils;
import org.jivesoftware.util.ParamUtils;
import org.jivesoftware.util.StringUtils;
import org.jivesoftware.util.WebManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import javax.servlet.ServletException;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The Federation page of a group chat room (federated MUC, XEP-0289): the room's FMUC settings (whether it federates,
 * the room it joins, the rooms permitted to join it and its setting for kicks announced by federated rooms), and the
 * state of each of its federations, each of which an administrator can stop.
 *
 * Settings are changed, and a federation is stopped, only by a form that is posted with the page's CSRF token. Both
 * are done while holding the room's lock, as for any other change to the room's federation.
 *
 * @author Matthew Vivian
 */
@WebServlet(value = "/muc-room-federation.jsp")
public class MUCRoomFederationServlet extends HttpServlet
{
    private static final Logger Log = LoggerFactory.getLogger(MUCRoomFederationServlet.class);

    private static final String PAGE = "muc-room-federation.jsp";
    private static final String VIEW = "muc-room-federation-page.jsp";
    private static final String SUMMARY_PAGE = "muc-room-summary.jsp";

    static final String PARAM_ROOM = "roomJID";
    static final String PARAM_CSRF = "csrf";
    static final String PARAM_SAVE = "save";
    static final String PARAM_STOP = "stopSession";
    static final String FIELD_ENABLED = "fmuc-enabled";
    static final String FIELD_OUTBOUND = "roomconfig_fmuc_outbound_jid";
    static final String FIELD_PERMITTED = "roomconfig_fmuc_inbound_jids";
    static final String FIELD_REMOTE_KICKS = "fmuc-remote-kicks";

    private final Function<JID, MultiUserChatService> serviceOf;
    private final Function<String, FMUCServiceSettings> settingsOf;

    public MUCRoomFederationServlet()
    {
        this(room -> XMPPServer.getInstance().getMultiUserChatManager().getMultiUserChatService(room), FMUCServiceSettings::of);
    }

    /**
     * Constructs a servlet with its collaborators supplied. Exposed for test use only.
     *
     * @param serviceOf returns the group chat service of a room's address, or null when there is none.
     * @param settingsOf returns the FMUC settings of a group chat service, by its name.
     */
    @VisibleForTesting
    MUCRoomFederationServlet(@Nonnull final Function<JID, MultiUserChatService> serviceOf, @Nonnull final Function<String, FMUCServiceSettings> settingsOf)
    {
        this.serviceOf = serviceOf;
        this.settingsOf = settingsOf;
    }

    @Override
    protected void doGet(final HttpServletRequest request, final HttpServletResponse response) throws ServletException, IOException
    {
        handle(request, response);
    }

    @Override
    protected void doPost(final HttpServletRequest request, final HttpServletResponse response) throws ServletException, IOException
    {
        handle(request, response);
    }

    private void handle(@Nonnull final HttpServletRequest request, @Nonnull final HttpServletResponse response) throws ServletException, IOException
    {
        // Get parameters
        final JID roomJID = parseRoom(ParamUtils.getParameter(request, PARAM_ROOM));
        if (roomJID == null) {
            response.sendRedirect(SUMMARY_PAGE);
            return;
        }
        final String roomName = roomJID.getNode();
        final String outboundJoinPeerString = ParamUtils.getParameter(request, FIELD_OUTBOUND, true);
        // Null when the form does not include the field, which leaves the list of permitted rooms unchanged.
        final String permittedRoomsString = request.getParameter(FIELD_PERMITTED);
        final boolean fmucEnabled = ParamUtils.getBooleanParameter(request, FIELD_ENABLED);
        // The room's own setting for whether it carries out kicks that federated rooms announce for its occupants: blank
        // for the service's setting. Null when
        // the form does not include the field, which leaves the setting unchanged.
        final String remoteKicksString = request.getParameter(FIELD_REMOTE_KICKS);
        final String stopSessionString = ParamUtils.getParameter(request, PARAM_STOP, true);
        JID stopSession = null;
        boolean stopRequested = stopSessionString != null && !stopSessionString.isEmpty();
        if (stopRequested) {
            try {
                stopSession = new JID(stopSessionString).asBareJID();
            } catch (IllegalArgumentException e) {
                stopSession = null;
            }
        }

        final Cookie csrfCookie = CookieUtils.getCookie(request, PARAM_CSRF);
        String csrfParam = ParamUtils.getParameter(request, PARAM_CSRF);
        boolean save = ParamUtils.getBooleanParameter(request, PARAM_SAVE);

        final Map<String, String> errors = new LinkedHashMap<>();

        if (save || stopRequested) {
            if (csrfCookie == null || csrfParam == null || !csrfCookie.getValue().equals(csrfParam)) {
                save = false;
                stopRequested = false;
                errors.put("csrf", "CSRF Failure!");
            }
        }
        // Settings are changed, and a federation is stopped, only by a form that is posted.
        if ((save || stopRequested) && !"POST".equalsIgnoreCase(request.getMethod())) {
            save = false;
            stopRequested = false;
            errors.put("csrf", "Not a POST request");
        }
        csrfParam = StringUtils.randomString(15);
        CookieUtils.setCookie(request, response, PARAM_CSRF, csrfParam, -1);
        request.setAttribute("csrf", csrfParam);

        // Load the room object
        final MultiUserChatService service = serviceOf.apply(roomJID);
        final MUCRoom room = service == null ? null : service.getChatRoom(roomName);
        if (room == null) {
            // The requested room name does not exist so return to the list of the existing rooms
            response.sendRedirect(SUMMARY_PAGE + "?roomJID=" + URLEncoder.encode(roomJID.toBareJID(), StandardCharsets.UTF_8));
            return;
        }
        final String roomParam = URLEncoder.encode(room.getJID().toBareJID(), StandardCharsets.UTF_8);
        // Null for a service that has no FMUC coordinator, whose rooms do not federate.
        final FMUCServiceCoordinator fmuc = FMUCServiceCoordinator.of(service);

        if (stopRequested)
        {
            // An administrator's stop: the federation ends now, and a joining room, which retries, may establish it again.
            // The room's lock is held, as for any other change to the room's federation.
            boolean stoppedSomething = false;
            if (stopSession != null) {
                final Lock lock = service.getChatRoomLock(roomName);
                lock.lock();
                try {
                    stoppedSomething = fmuc != null && fmuc.stopFederation(room, stopSession);
                    if (stoppedSomething) {
                        service.syncChatRoom(room);
                    }
                } finally {
                    lock.unlock();
                }
            }
            if (stoppedSomething) {
                logEvent(request, response, "Stopped the FMUC federation of MUC room " + roomName + " with " + stopSession, null);
                response.sendRedirect(PAGE + "?closeSuccess=true&roomJID=" + roomParam);
            } else {
                response.sendRedirect(PAGE + "?closeError=true&roomJID=" + roomParam);
            }
            return;
        }

        if (save)
        {
            // Validate input: the addresses must be bare room addresses, other than this room's own
            final RoomFederationForm form = RoomFederationForm.parse(room.getJID(), outboundJoinPeerString, permittedRoomsString, room.getFmucInboundNodes());
            errors.putAll(form.getErrors());
            final Boolean remoteKicks = remoteKicksString == null || remoteKicksString.isEmpty() ? null : Boolean.valueOf("true".equals(remoteKicksString));
            if (remoteKicksString != null && !remoteKicksString.isEmpty() && !"true".equals(remoteKicksString) && !"false".equals(remoteKicksString)) {
                errors.put("remote_kicks", null);
            }
            if (remoteKicks != null && roomName.length() > FMUCServiceSettings.MAX_ROOM_NAME_LENGTH) {
                errors.put("remote_kicks_room_name", null);
            }

            // Apply changes (if there are no errors)
            if (errors.isEmpty()) {
                final Lock lock = service.getChatRoomLock(roomName);
                lock.lock();
                // The settings as they were, so that a save that fails part way leaves the room as it was: in memory,
                // in the database and in the kick setting, which is stored at once and so is changed last.
                final boolean wasEnabled = room.isFmucEnabled();
                final JID wasOutbound = room.getFmucOutboundNode();
                final FMUCMode wasMode = room.getFmucOutboundMode();
                final Set<JID> wasPermitted = room.getFmucInboundNodes();
                try {
                    room.setFmucEnabled(fmucEnabled);
                    room.setFmucOutboundNode(form.getOutboundPeer());
                    room.setFmucOutboundMode(FMUCMode.MasterMaster); // We currently do not support another mode than master-master.
                    if (form.getPermittedRooms() != null) {
                        room.setFmucInboundNodes(form.getPermittedRooms());
                    }
                    if (fmuc != null) {
                        fmuc.applyConfigurationChanges(room);
                    }
                    room.saveToDB();
                    if (remoteKicksString != null && roomName.length() <= FMUCServiceSettings.MAX_ROOM_NAME_LENGTH) {
                        settingsOf.apply(service.getServiceName()).setRoomRemoteKicks(roomName, remoteKicks);
                    }
                    service.syncChatRoom(room);
                } catch (Exception e) {
                    Log.warn("An exception occurred while trying to apply an FMUC config change to room {}. The previous settings are restored.", roomJID, e);
                    errors.put("fmuchandler", e.getMessage());
                    restore(room, fmuc, wasEnabled, wasOutbound, wasMode, wasPermitted);
                } finally {
                    lock.unlock();
                }
            }

            if (errors.isEmpty()) {
                // Log the event
                final Set<JID> permitted = room.getFmucInboundNodes();
                logEvent(request, response, "Updated FMUC settings for MUC room " + roomName, "FMUC enabled = " + room.isFmucEnabled()
                    + ",\noutbound peer = " + (room.getFmucOutboundNode() == null ? "(none)" : room.getFmucOutboundNode())
                    + ",\noutbound mode = " + (room.getFmucOutboundMode() == null ? "(none)" : room.getFmucOutboundMode())
                    + ",\npermitted rooms = " + (permitted == null || permitted.isEmpty() ? "(none)" : permitted.stream().map(JID::toString).collect(Collectors.joining(", ")))
                    + ",\nkicks from federated rooms = " + (remoteKicksString == null ? "(unchanged)" : remoteKicks == null ? "(service setting)" : remoteKicks));
                response.sendRedirect(PAGE + "?success=true&roomJID=" + roomParam);
                return;
            }
        }

        final Set<JID> permittedRooms = room.getFmucInboundNodes();
        request.setAttribute("killSwitchEnabled", !FMUCServiceCoordinator.FMUC_ENABLED.getValue());
        // The settings that keep the room from federating, each with what to change, so that a room that does not federate
        // says why.
        request.setAttribute("configurationWarnings", FMUCConfigurationCheck.of(room));
        // The room's maximum counts only the occupants that join it on this server: those known through a federated room
        // are counted by the room that they joined.
        final long directOccupants = room.getOccupants().stream().filter(occupant -> !occupant.isRemoteFmuc()).count();
        request.setAttribute("directOccupants", directOccupants);
        request.setAttribute("federatedOccupants", room.getOccupantsCount() - directOccupants);
        final Boolean roomRemoteKicks = roomName.length() > FMUCServiceSettings.MAX_ROOM_NAME_LENGTH ? null : settingsOf.apply(service.getServiceName()).getRoomRemoteKicks(roomName);
        // A form that was not saved is shown again as entered, so that the administrator corrects it rather than typing it
        // again; otherwise the form shows the room's settings.
        final boolean asEntered = save && !errors.isEmpty();
        request.setAttribute("roomRemoteKicks", asEntered && remoteKicksString != null ? remoteKicksString : roomRemoteKicks == null ? "" : roomRemoteKicks.toString());
        request.setAttribute("fmucEnabledShown", asEntered ? fmucEnabled : room.isFmucEnabled());
        request.setAttribute("errors", errors);
        request.setAttribute("room", room);
        request.setAttribute("roomJIDBare", roomJID.toBareJID());
        request.setAttribute("roomJIDEncoded", URLEncoder.encode(roomJID.toBareJID(), StandardCharsets.UTF_8));
        request.setAttribute("fmucOutboundJID", asEntered ? (outboundJoinPeerString == null ? "" : outboundJoinPeerString)
            : room.getFmucOutboundNode() == null ? "" : room.getFmucOutboundNode().toString());
        request.setAttribute("fmucInboundJIDs", asEntered && permittedRoomsString != null ? permittedRoomsString
            : permittedRooms == null ? "" : permittedRooms.stream().map(JID::toString).collect(Collectors.joining("\n")));
        request.setAttribute("federations", fmuc == null ? List.of() : fmuc.getFederationStatus(room));
        request.setAttribute("unavailableReason", fmuc == null ? null : fmuc.getUnavailableReason(room));
        request.getRequestDispatcher(VIEW).forward(request, response);
    }

    /**
     * Puts back the federation settings that a room had before a save that failed, applies them, and stores them, so
     * that the room runs with, and keeps after a restart, the settings it had. A failure to apply or store them again
     * is logged: the room then has the settings it had in memory, which is what the page shows.
     */
    private static void restore(@Nonnull final MUCRoom room, @Nullable final FMUCServiceCoordinator fmuc, final boolean enabled,
                                @Nullable final JID outbound, @Nullable final FMUCMode mode, @Nullable final Set<JID> permitted)
    {
        room.setFmucEnabled(enabled);
        room.setFmucOutboundNode(outbound);
        room.setFmucOutboundMode(mode);
        room.setFmucInboundNodes(permitted);
        try {
            if (fmuc != null) {
                fmuc.applyConfigurationChanges(room);
            }
            room.saveToDB();
        } catch (Exception e) {
            Log.warn("Unable to apply or store again the previous FMUC settings of room {}", room.getJID(), e);
        }
    }

    /**
     * Returns the address of the room named by the request, or null when it names none.
     */
    @Nullable
    private static JID parseRoom(@Nullable final String value)
    {
        if (value == null) {
            return null;
        }
        try {
            final JID jid = new JID(value);
            return jid.getNode() == null ? null : jid;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Records an admin event: a security audit entry under the name of the administrator making the request.
     */
    protected void logEvent(@Nonnull final HttpServletRequest request, @Nonnull final HttpServletResponse response, @Nonnull final String summary, @Nullable final String details)
    {
        final WebManager webManager = new WebManager();
        webManager.init(request, response, request.getSession(), request.getServletContext());
        webManager.logEvent(summary, details);
    }
}
