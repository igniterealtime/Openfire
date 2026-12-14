<%--
  -
  - Copyright (C) 2004-2008 Jive Software, 2020-2026 Ignite Realtime Foundation. All rights reserved.
  -
  - Licensed under the Apache License, Version 2.0 (the "License");
  - you may not use this file except in compliance with the License.
  - You may obtain a copy of the License at
  -
  -     http://www.apache.org/licenses/LICENSE-2.0
  -
  - Unless required by applicable law or agreed to in writing, software
  - distributed under the License is distributed on an "AS IS" BASIS,
  - WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  - See the License for the specific language governing permissions and
  - limitations under the License.
--%>
<%--@elvariable id="csrf" type="java.lang.String"--%>
<%--@elvariable id="errors" type="java.util.Map<java.lang.String, java.lang.String>"--%>
<%--@elvariable id="room" type="org.jivesoftware.openfire.muc.MUCRoom"--%>
<%--@elvariable id="roomJIDBare" type="java.lang.String"--%>
<%--@elvariable id="roomJIDEncoded" type="java.lang.String"--%>
<%--@elvariable id="killSwitchEnabled" type="java.lang.Boolean"--%>
<%--@elvariable id="configurationWarnings" type="java.util.List<org.jivesoftware.openfire.muc.spi.FMUCConfigurationCheck.Warning>"--%>
<%--@elvariable id="directOccupants" type="java.lang.Long"--%>
<%--@elvariable id="federatedOccupants" type="java.lang.Long"--%>
<%--@elvariable id="roomRemoteKicks" type="java.lang.String"--%>
<%--@elvariable id="fmucOutboundJID" type="java.lang.String"--%>
<%--@elvariable id="fmucInboundJIDs" type="java.lang.String"--%>
<%--@elvariable id="fmucEnabledShown" type="java.lang.Boolean"--%>
<%--@elvariable id="federations" type="java.util.List<org.jivesoftware.openfire.muc.spi.FederationStatus>"--%>
<%--@elvariable id="unavailableReason" type="java.lang.String"--%>
<%-- The view of MUCRoomFederationServlet, which is mapped to muc-room-federation.jsp and provides every value shown here. --%>
<%@ page contentType="text/html; charset=UTF-8" %>
<%@ taglib uri="http://java.sun.com/jsp/jstl/core" prefix="c"%>
<%@ taglib uri="http://java.sun.com/jsp/jstl/fmt" prefix="fmt" %>
<%@ taglib uri="http://java.sun.com/jsp/jstl/functions" prefix="fn" %>
<%@ taglib uri="admin" prefix="admin" %>

<html>
<head>
    <title><fmt:message key="muc.room.federation.title"/></title>
    <meta name="subPageID" content="muc-room-federation"/>
    <meta name="extraParams" content="roomJID=${fn:escapeXml(roomJIDEncoded)}"/>
</head>
<body>

<p>
    <fmt:message key="muc.room.federation.info" />
</p>

<!-- Display success report, but only if there were no errors. -->
<c:if test="${param.success and empty errors}">
    <admin:infoBox type="success">
        <fmt:message key="muc.room.federation.saved_successfully"/>
    </admin:infoBox>
</c:if>
<c:if test="${param.closeSuccess and empty errors}">
    <admin:infoBox type="success">
        <fmt:message key="muc.room.federation.stop_success"/>
    </admin:infoBox>
</c:if>

<c:if test="${killSwitchEnabled}">
    <admin:infoBox type="warning">
        <fmt:message key="muc.room.federation.experimental_warning" />
    </admin:infoBox>
</c:if>

<c:forEach var="warning" items="${configurationWarnings}">
    <admin:infoBox type="warning">
        <fmt:message key="${warning.key}" />
    </admin:infoBox>
</c:forEach>

<c:if test="${room.fmucEnabled and room.maxUsers gt 0}">
    <admin:infoBox type="info">
        <fmt:message key="muc.room.federation.max_users_local_only"><fmt:param value="${room.maxUsers}"/></fmt:message>
    </admin:infoBox>
</c:if>

<c:if test="${param.closeError}">
    <admin:infoBox type="warning">
        <fmt:message key="muc.room.federation.stop_error"/>
    </admin:infoBox>
</c:if>

<c:forEach var="err" items="${errors}">
    <admin:infobox type="error">
        <c:choose>
            <c:when test="${err.key eq 'csrf'}"><fmt:message key="global.csrf.failed" /></c:when>
            <c:when test="${fn:startsWith(err.key, 'outbound_') or fn:startsWith(err.key, 'permitted_') or fn:startsWith(err.key, 'remote_kicks')}">
                <fmt:message key="muc.room.federation.error.${err.key}"><fmt:param value="${fn:escapeXml(err.value)}"/></fmt:message>
            </c:when>
            <c:otherwise>
                <c:if test="${not empty err.value}">
                    <fmt:message key="admin.error"/>: <c:out value="${err.value}"/>
                </c:if>
                (<c:out value="${err.key}"/>)
            </c:otherwise>
        </c:choose>
    </admin:infobox>
</c:forEach>

<div class="jive-table">
    <div class="jive-table">
        <table>
            <thead>
            <tr>
                <th scope="col"><fmt:message key="muc.room.edit.form.room_id" /></th>
                <th scope="col"><fmt:message key="muc.room.edit.form.users" /></th>
                <th scope="col"><fmt:message key="muc.room.edit.form.on" /></th>
                <th scope="col"><fmt:message key="muc.room.edit.form.modified" /></th>
            </tr>
            </thead>
            <tbody>
            <tr>
                <td>
                    <c:out value="${room.name}"/>
                </td>
                <td>
                    <c:choose>
                        <c:when test="${room.occupantsCount eq 0}">
                            <c:out value="${room.occupantsCount}"/>
                            <c:if test="${room.maxUsers gt 0}">
                                / <c:out value="${room.maxUsers}"/>
                            </c:if>
                        </c:when>
                        <c:otherwise>
                            <c:url var="mucroomoccupantslink" value="muc-room-occupants.jsp">
                                <c:param name="roomJID" value="${roomJIDBare}"/>
                            </c:url>
                            <a href="${mucroomoccupantslink}">
                                <c:out value="${directOccupants}"/>
                                <c:if test="${room.maxUsers gt 0}">
                                    / <c:out value="${room.maxUsers}"/>
                                </c:if>
                            </a>
                            <c:if test="${federatedOccupants gt 0}">
                                <fmt:message key="muc.room.federation.occupants_through_federation"><fmt:param value="${federatedOccupants}"/></fmt:message>
                            </c:if>
                        </c:otherwise>
                    </c:choose>
                </td>
                <td>
                    <fmt:formatDate value="${room.creationDate}" dateStyle="medium" timeStyle="short"/>
                </td>
                <td>
                    <fmt:formatDate value="${room.modificationDate}" dateStyle="medium" timeStyle="short"/>
                </td>
            </tr>
            </tbody>
        </table>
    </div>
</div>

<br>

<form action="muc-room-federation.jsp" method="post">
    <input type="hidden" name="roomJID" value="${fn:escapeXml(roomJIDBare)}">
    <input type="hidden" name="csrf" value="${fn:escapeXml(csrf)}">
    <input type="hidden" name="save" value="true">

<fmt:message key="muc.room.federation.form.boxtitle" var="formboxtitle"/>
<admin:contentBox title="${formboxtitle}">

    <p><fmt:message key="muc.room.federation.form.descr" /></p>

    <table>
        <tr>
            <td colspan="2"><input type="checkbox" name="fmuc-enabled" id="fmuc-enabled" ${fmucEnabledShown ? 'checked' : ''}/> <label for="fmuc-enabled"><fmt:message key="muc.room.federation.form.enabled"/></label></td>
        </tr>
        <tr>
            <td><label for="roomconfig_fmuc_outbound_jid"><fmt:message key="muc.room.federation.form.outbound_jid" /></label>:</td>
            <td><input name="roomconfig_fmuc_outbound_jid" id="roomconfig_fmuc_outbound_jid" value="${fn:escapeXml(fmucOutboundJID)}" type="text" size="40"></td>
        </tr>
        <tr>
            <td style="vertical-align: top"><label for="roomconfig_fmuc_inbound_jids"><fmt:message key="muc.room.federation.form.inbound_jids" /></label>:</td>
            <td>
                <textarea name="roomconfig_fmuc_inbound_jids" id="roomconfig_fmuc_inbound_jids" rows="5" cols="40"><c:out value="${fmucInboundJIDs}"/></textarea>
                <br><fmt:message key="muc.room.federation.form.inbound_jids.descr" />
            </td>
        </tr>
        <tr>
            <td style="vertical-align: top"><label for="fmuc-remote-kicks"><fmt:message key="muc.room.federation.form.remote_kicks" /></label>:</td>
            <td>
                <select name="fmuc-remote-kicks" id="fmuc-remote-kicks">
                    <option value="" ${roomRemoteKicks eq '' ? 'selected' : ''}><fmt:message key="muc.room.federation.form.remote_kicks.service" /></option>
                    <option value="true" ${roomRemoteKicks eq 'true' ? 'selected' : ''}><fmt:message key="muc.room.federation.form.remote_kicks.on" /></option>
                    <option value="false" ${roomRemoteKicks eq 'false' ? 'selected' : ''}><fmt:message key="muc.room.federation.form.remote_kicks.off" /></option>
                </select>
                <br><fmt:message key="muc.room.federation.form.remote_kicks.descr" />
            </td>
        </tr>
    </table>

</admin:contentBox>

<input type="submit" name="Submit" value="<fmt:message key="global.save_changes" />">

</form>

<br>

<p>
    <fmt:message key="muc.room.federation.state.descr" />
</p>

<c:choose>
<c:when test="${not empty unavailableReason}">
<admin:infoBox type="warning">
    <c:out value="${unavailableReason}"/>
</admin:infoBox>
</c:when>
<c:otherwise>

<div class="jive-table">
    <table>
        <thead>
        <tr>
            <th scope="col"><fmt:message key="muc.room.federation.state.peer" /></th>
            <th scope="col"><fmt:message key="muc.room.federation.state.direction" /></th>
            <th scope="col"><fmt:message key="muc.room.federation.state.state" /></th>
            <th scope="col"><fmt:message key="muc.room.federation.state.last_received" /></th>
            <th scope="col"><fmt:message key="muc.room.federation.state.cause" /></th>
            <th scope="col"><fmt:message key="muc.room.federation.state.next_attempt" /></th>
            <th scope="col"><fmt:message key="muc.room.federation.state.occupants" /></th>
            <th scope="col"><fmt:message key="global.stop" /></th>
        </tr>
        </thead>
        <tbody>
        <c:if test="${empty federations}">
        <tr>
            <td colspan="8"><fmt:message key="muc.room.federation.state.none" /></td>
        </tr>
        </c:if>
        <c:forEach var="federation" items="${federations}">
        <tr>
            <td><c:out value="${federation.peer}"/></td>
            <td>
                <c:choose>
                    <c:when test="${federation.outbound}"><fmt:message key="muc.room.federation.state.outbound" /></c:when>
                    <c:otherwise><fmt:message key="muc.room.federation.state.inbound" /></c:otherwise>
                </c:choose>
            </td>
            <td><fmt:message key="muc.room.federation.state.${federation.state}" /></td>
            <td>
                <c:choose>
                    <c:when test="${empty federation.secondsSinceLastReceived}"><fmt:message key="muc.room.federation.state.never" /></c:when>
                    <c:otherwise><fmt:message key="muc.room.federation.state.seconds_ago"><fmt:param value="${federation.secondsSinceLastReceived}"/></fmt:message></c:otherwise>
                </c:choose>
            </td>
            <td>
                <c:if test="${not empty federation.lastCauseKey}">
                    <fmt:message key="${federation.lastCauseKey}">
                        <c:forEach var="detail" items="${federation.lastCauseParameters}"><fmt:param value="${fn:escapeXml(detail)}"/></c:forEach>
                    </fmt:message>
                </c:if>
            </td>
            <td>
                <c:if test="${not empty federation.secondsUntilNextAttempt}">
                    <fmt:message key="muc.room.federation.state.seconds_from_now"><fmt:param value="${federation.secondsUntilNextAttempt}"/></fmt:message>
                </c:if>
            </td>
            <td><c:out value="${federation.occupants}"/></td>
            <td style="width: 1%; text-align: center; border-right:1px #ccc solid;">
                <fmt:message key="muc.room.federation.state.stop.confirm" var="stopConfirm"/>
                <form action="muc-room-federation.jsp" method="post" style="margin: 0" data-confirm="${fn:escapeXml(stopConfirm)}" onsubmit="return confirm(this.dataset.confirm);">
                    <input type="hidden" name="roomJID" value="${fn:escapeXml(roomJIDBare)}">
                    <input type="hidden" name="csrf" value="${fn:escapeXml(csrf)}">
                    <input type="hidden" name="stopSession" value="${fn:escapeXml(federation.peer)}">
                    <input type="image" src="images/delete-16x16.gif" alt="<fmt:message key="global.stop" />" title="<fmt:message key="muc.room.federation.state.stop" />">
                </form>
            </td>
        </tr>
        </c:forEach>
        </tbody>
    </table>
</div>
</c:otherwise>
</c:choose>

</body>
</html>
