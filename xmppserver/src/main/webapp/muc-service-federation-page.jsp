<%--
  -
  - Copyright (C) 2026 Ignite Realtime Foundation. All rights reserved.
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
<%--@elvariable id="mucname" type="java.lang.String"--%>
<%--@elvariable id="mucnameEncoded" type="java.lang.String"--%>
<%--@elvariable id="fmucEnabled" type="java.lang.Boolean"--%>
<%--@elvariable id="clusteringKeepsFmucOff" type="java.lang.Boolean"--%>
<%--@elvariable id="timings" type="java.util.List<org.jivesoftware.admin.servlet.MUCServiceFederationServlet.TimingRow>"--%>
<%--@elvariable id="timing" type="org.jivesoftware.admin.servlet.MUCServiceFederationServlet.TimingRow"--%>
<%--@elvariable id="serviceForm" type="org.jivesoftware.admin.servlet.MUCServiceFederationServlet.TimingForm"--%>
<%--@elvariable id="peerForm" type="org.jivesoftware.admin.servlet.MUCServiceFederationServlet.PeerForm"--%>
<%--@elvariable id="peers" type="java.util.List<org.jivesoftware.admin.servlet.MUCServiceFederationServlet.PeerRow>"--%>
<%--@elvariable id="peer" type="org.jivesoftware.admin.servlet.MUCServiceFederationServlet.PeerRow"--%>
<%--@elvariable id="strip" type="java.lang.String"--%>
<%--@elvariable id="minSeconds" type="java.lang.Long"--%>
<%--@elvariable id="maxSeconds" type="java.lang.Long"--%>
<%--@elvariable id="maxPeers" type="java.lang.Integer"--%>
<%--@elvariable id="maxDomainLength" type="java.lang.Integer"--%>
<%--@elvariable id="serviceTitle" type="java.lang.String"--%>
<%--@elvariable id="peersTitle" type="java.lang.String"--%>
<%--@elvariable id="peerTitle" type="java.lang.String"--%>
<%--@elvariable id="stripTitle" type="java.lang.String"--%>
<%-- The view of MUCServiceFederationServlet, which is mapped to muc-service-federation.jsp and provides every value shown here. --%>
<%@ page contentType="text/html; charset=UTF-8" %>
<%@ taglib prefix="fmt" uri="http://java.sun.com/jsp/jstl/fmt" %>
<%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
<%@ taglib prefix="fn" uri="http://java.sun.com/jsp/jstl/functions" %>
<%@ taglib prefix="admin" uri="admin" %>

<html>
<head>
    <title><fmt:message key="muc.service.federation.title"/></title>
    <meta name="subPageID" content="muc-service-federation"/>
    <meta name="extraParams" content="mucname=${fn:escapeXml(mucnameEncoded)}"/>
</head>
<body>

<c:choose>
    <c:when test="${not empty errors['csrf']}">
        <admin:infobox type="error"><fmt:message key="global.csrf.failed"/></admin:infobox>
    </c:when>
    <c:when test="${not empty serviceForm.errors or not empty errors['strip'] or not empty peerForm.errors or not empty peerForm.timings.errors}">
        <admin:infobox type="error"><fmt:message key="muc.service.federation.error.fields"/></admin:infobox>
    </c:when>
    <c:when test="${param.saved eq 'service'}">
        <admin:infobox type="success"><fmt:message key="muc.service.federation.saved.service"/></admin:infobox>
    </c:when>
    <c:when test="${param.saved eq 'peer'}">
        <admin:infobox type="success"><fmt:message key="muc.service.federation.saved.peer"/></admin:infobox>
    </c:when>
    <c:when test="${param.removed eq 'true'}">
        <admin:infobox type="success"><fmt:message key="muc.service.federation.removed"/></admin:infobox>
    </c:when>
</c:choose>

<p><fmt:message key="muc.service.federation.info"><fmt:param value="${fn:escapeXml(mucname)}"/></fmt:message></p>
<c:if test="${not fmucEnabled}">
    <admin:infobox type="info"><fmt:message key="muc.service.federation.disabled"/></admin:infobox>
</c:if>
<c:if test="${clusteringKeepsFmucOff}">
    <admin:infobox type="warning"><fmt:message key="muc.service.federation.clustering"/></admin:infobox>
</c:if>

<%-- The service's defaults and its list of presence extensions: one form, saved by one button. --%>
<form action="muc-service-federation.jsp" method="post">
    <input type="hidden" name="csrf" value="${fn:escapeXml(csrf)}">
    <input type="hidden" name="mucname" value="${fn:escapeXml(mucname)}">
    <input type="hidden" name="action" value="saveService">

    <fmt:message key="muc.service.federation.service.title" var="serviceTitle"/>
    <admin:contentBox title="${serviceTitle}">
        <p><fmt:message key="muc.service.federation.service.info"><fmt:param value="${minSeconds}"/><fmt:param value="${maxSeconds}"/></fmt:message></p>
        <table>
            <tr>
                <th class="fmuc-left"><fmt:message key="muc.service.federation.column.setting"/></th>
                <th class="fmuc-left"><fmt:message key="muc.service.federation.column.service"/></th>
                <th class="fmuc-left"><fmt:message key="muc.service.federation.column.server"/></th>
            </tr>
            <c:forEach var="timing" items="${timings}">
                <c:set var="field" value="service_${timing.name}"/>
                <tr>
                    <td class="fmuc-nowrap fmuc-top">
                        <label for="${field}"><b><fmt:message key="muc.service.federation.timing.${timing.name}"/></b></label><br>
                        <span class="fmuc-hint"><fmt:message key="muc.service.federation.timing.${timing.name}.info"/></span>
                    </td>
                    <td class="fmuc-top">
                        <input type="number" min="${timing.minSeconds}" max="${maxSeconds}" class="fmuc-seconds${not empty serviceForm.errors[timing.name] ? ' fmuc-field-error' : ''}"
                               name="${field}" id="${field}" value="${fn:escapeXml(serviceForm.values[timing.name])}">
                        <c:if test="${not empty serviceForm.errors[timing.name]}"><br><span class="jive-error-text"><fmt:message key="${serviceForm.errors[timing.name]}"><fmt:param value="${timing.minSeconds}"/><fmt:param value="${maxSeconds}"/></fmt:message></span></c:if>
                    </td>
                    <td class="fmuc-top"><fmt:message key="muc.service.federation.seconds"><fmt:param value="${timing.serverWideSeconds}"/></fmt:message></td>
                </tr>
            </c:forEach>
        </table>
    </admin:contentBox>

    <fmt:message key="muc.service.federation.strip.title" var="stripTitle"/>
    <admin:contentBox title="${stripTitle}">
        <p><fmt:message key="muc.service.federation.strip.info"/></p>
        <input type="text" size="80" maxlength="2000" name="strip" id="strip" value="${fn:escapeXml(strip)}"
               class="${not empty errors['strip'] ? 'fmuc-field-error' : ''}">
        <c:if test="${not empty errors['strip']}"><br><span class="jive-error-text"><fmt:message key="${errors['strip']}"/></span></c:if>
    </admin:contentBox>

    <fmt:message key="muc.service.federation.remote_kicks.title" var="remoteKicksTitle"/>
    <admin:contentBox title="${remoteKicksTitle}">
        <p><fmt:message key="muc.service.federation.remote_kicks.info"/></p>
        <input type="hidden" name="remoteKicksShown" value="true">
        <input type="checkbox" name="remoteKicks" id="remoteKicks" ${serviceRemoteKicks ? 'checked' : ''}>
        <label for="remoteKicks"><fmt:message key="muc.service.federation.remote_kicks.label"/></label>
    </admin:contentBox>

    <input type="submit" value="<fmt:message key="global.save_settings"/>">
</form>

<br>

<%-- The overrides for each peer: a table of those kept, each with its own Remove form, and a form to add or change one. --%>
<fmt:message key="muc.service.federation.peers.title" var="peersTitle"/>
<admin:contentBox title="${peersTitle}">
    <p><fmt:message key="muc.service.federation.peers.info"><fmt:param value="${maxPeers}"/></fmt:message></p>
    <c:choose>
        <c:when test="${empty peers}">
            <p><i><fmt:message key="muc.service.federation.peers.none"/></i></p>
        </c:when>
        <c:otherwise>
            <div class="jive-table">
                <table>
                    <thead>
                    <tr>
                        <th><fmt:message key="muc.service.federation.column.peer"/></th>
                        <th><fmt:message key="muc.service.federation.column.remote_kicks"/></th>
                        <th><fmt:message key="muc.service.federation.column.overrides"/></th>
                        <th class="fmuc-actions"></th>
                    </tr>
                    </thead>
                    <tbody>
                    <c:forEach var="peer" items="${peers}">
                        <c:url var="editUrl" value="muc-service-federation.jsp"><c:param name="mucname" value="${mucname}"/><c:param name="peer" value="${peer.domain}"/></c:url>
                        <tr>
                            <td><a href="${fn:escapeXml(editUrl)}#peer-form"><c:out value="${peer.domain}"/></a></td>
                            <td><c:choose>
                                <c:when test="${peer.remoteKicks eq 'true'}"><fmt:message key="muc.service.federation.remote_kicks.on"/></c:when>
                                <c:when test="${peer.remoteKicks eq 'false'}"><fmt:message key="muc.service.federation.remote_kicks.off"/></c:when>
                                <c:otherwise><span class="fmuc-hint"><fmt:message key="muc.service.federation.remote_kicks.service"/></span></c:otherwise>
                            </c:choose></td>
                            <td><c:out value="${peer.summary}"/></td>
                            <td class="fmuc-actions">
                                <a href="${fn:escapeXml(editUrl)}#peer-form"><img src="images/edit-16x16.gif" alt="<fmt:message key="muc.service.federation.edit"/>" title="<fmt:message key="muc.service.federation.edit"/>"></a>
                                <fmt:message key="muc.service.federation.remove.confirm" var="removeConfirm"/>
                                <form action="muc-service-federation.jsp" method="post" class="fmuc-inline-form" data-confirm="${fn:escapeXml(removeConfirm)}" onsubmit="return confirm(this.dataset.confirm);">
                                    <input type="hidden" name="csrf" value="${fn:escapeXml(csrf)}">
                                    <input type="hidden" name="mucname" value="${fn:escapeXml(mucname)}">
                                    <input type="hidden" name="action" value="removePeer">
                                    <input type="hidden" name="peerDomain" value="${fn:escapeXml(peer.domain)}">
                                    <input type="submit" value="<fmt:message key="muc.service.federation.remove"/>">
                                </form>
                            </td>
                        </tr>
                    </c:forEach>
                    </tbody>
                </table>
            </div>
        </c:otherwise>
    </c:choose>
</admin:contentBox>

<fmt:message key="muc.service.federation.peer.title" var="peerTitle"/>
<admin:contentBox title="${peerTitle}">
    <a id="peer-form"></a>
    <p><fmt:message key="muc.service.federation.peer.info"/></p>
    <form action="muc-service-federation.jsp" method="post">
        <input type="hidden" name="csrf" value="${fn:escapeXml(csrf)}">
        <input type="hidden" name="mucname" value="${fn:escapeXml(mucname)}">
        <input type="hidden" name="action" value="savePeer">
        <table>
            <tr>
                <td class="fmuc-nowrap"><label for="peerDomain"><b><fmt:message key="muc.service.federation.column.peer"/></b></label></td>
                <td>
                    <input type="text" size="40" maxlength="${maxDomainLength}" name="peerDomain" id="peerDomain" value="${fn:escapeXml(peerForm.domain)}"
                           class="${not empty peerForm.errors['peerDomain'] ? 'fmuc-field-error' : ''}">
                    <c:if test="${not empty peerForm.errors['peerDomain']}"><br><span class="jive-error-text"><fmt:message key="${peerForm.errors['peerDomain']}"><fmt:param value="${maxDomainLength}"/><fmt:param value="${maxPeers}"/></fmt:message></span></c:if>
                </td>
            </tr>
            <c:forEach var="timing" items="${timings}">
                <c:set var="field" value="peer_${timing.name}"/>
                <tr>
                    <td class="fmuc-nowrap"><label for="${field}"><fmt:message key="muc.service.federation.timing.${timing.name}"/></label></td>
                    <td>
                        <input type="number" min="${timing.minSeconds}" max="${maxSeconds}" class="fmuc-seconds${not empty peerForm.timings.errors[timing.name] ? ' fmuc-field-error' : ''}"
                               name="${field}" id="${field}" value="${fn:escapeXml(peerForm.timings.values[timing.name])}"
                               placeholder="${timing.serviceSeconds}">
                        <c:if test="${not empty peerForm.timings.errors[timing.name]}"><span class="jive-error-text"><fmt:message key="${peerForm.timings.errors[timing.name]}"><fmt:param value="${timing.minSeconds}"/><fmt:param value="${maxSeconds}"/></fmt:message></span></c:if>
                    </td>
                </tr>
            </c:forEach>
            <tr>
                <td class="fmuc-nowrap"><label for="peer_REMOTE_KICKS"><fmt:message key="muc.service.federation.column.remote_kicks"/></label></td>
                <td>
                    <select name="peer_REMOTE_KICKS" id="peer_REMOTE_KICKS">
                        <option value="" ${peerForm.remoteKicksValue eq '' ? 'selected' : ''}><fmt:message key="muc.service.federation.remote_kicks.service"/></option>
                        <option value="true" ${peerForm.remoteKicksValue eq 'true' ? 'selected' : ''}><fmt:message key="muc.service.federation.remote_kicks.on"/></option>
                        <option value="false" ${peerForm.remoteKicksValue eq 'false' ? 'selected' : ''}><fmt:message key="muc.service.federation.remote_kicks.off"/></option>
                    </select>
                    <c:if test="${not empty peerForm.errors['peer_REMOTE_KICKS']}"><span class="jive-error-text"><fmt:message key="${peerForm.errors['peer_REMOTE_KICKS']}"/></span></c:if>
                </td>
            </tr>
        </table>
        <input type="submit" value="<fmt:message key="muc.service.federation.peer.save"/>">
    </form>
</admin:contentBox>

</body>
</html>
