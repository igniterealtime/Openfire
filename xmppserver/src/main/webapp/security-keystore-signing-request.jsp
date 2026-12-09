<%--
  -
  - Copyright (C) 2006-2008 Jive Software, 2018-2026 Ignite Realtime Foundation. All rights reserved.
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
<%@ page contentType="text/html; charset=UTF-8" %>
<%@page import="org.jivesoftware.openfire.XMPPServer"%>
<%@page import="org.jivesoftware.openfire.keystore.CertificateStoreManager"%>
<%@page import="org.jivesoftware.openfire.keystore.CertificateStoreReadOnlyException"%>
<%@page import="org.jivesoftware.openfire.keystore.IdentityStore"%>
<%@ page import="org.jivesoftware.util.CookieUtils" %>
<%@ page import="org.jivesoftware.util.ParamUtils" %>
<%@ page import="org.jivesoftware.util.StringUtils" %>
<%@ page import="java.util.HashMap" %>
<%@ page import="java.util.Map" %>
<%@ page import="org.jivesoftware.openfire.spi.ConnectionType" %>
<%@ page import="org.jivesoftware.openfire.container.AdminConsolePlugin" %>
<%@ page import="java.time.Duration" %>
<%@ taglib uri="admin" prefix="admin" %>
<%@ taglib uri="http://java.sun.com/jsp/jstl/core" prefix="c" %>
<%@ taglib uri="http://java.sun.com/jsp/jstl/fmt" prefix="fmt" %>

<jsp:useBean id="webManager" class="org.jivesoftware.util.WebManager"  />
<% webManager.init(request, response, session, application, out ); %>

<% 
    String domain = XMPPServer.getInstance().getServerInfo().getXMPPDomain();

     // Get parameters:
    boolean save              = ParamUtils.getParameter(request, "save") != null;
    final String name               = domain;
    final String organizationalUnit = ParamUtils.getParameter(request, "ou");
    final String organization       = ParamUtils.getParameter(request, "o");
    final String city               = ParamUtils.getParameter(request, "city");
    final String state              = ParamUtils.getParameter(request, "state");
    final String countryCode        = ParamUtils.getParameter(request, "country");
    final String connectionTypeText = ParamUtils.getParameter( request, "connectionType" );

    final Map<String, String> errors = new HashMap<>();
    Cookie csrfCookie = CookieUtils.getCookie(request, "csrf");
    String csrfParam = ParamUtils.getParameter(request, "csrf");

    if (save) {
        if (csrfCookie == null || csrfParam == null || !csrfCookie.getValue().equals(csrfParam)) {
            save = false;
            errors.put("csrf", "CSRF Failure!");
        }
    }
    csrfParam = StringUtils.randomString(15);
    CookieUtils.setCookie(request, response, "csrf", csrfParam, -1);
    pageContext.setAttribute("csrf", csrfParam);

    ConnectionType connectionType = null;
    IdentityStore identityStore = null;
    try
    {
        connectionType = ConnectionType.valueOf( connectionTypeText );
        identityStore = XMPPServer.getInstance().getCertificateStoreManager().getIdentityStore( connectionType );
        if ( identityStore == null )
        {
            errors.put( "identityStore", "Unable to get an instance." );
        }
    }
    catch (RuntimeException ex)
    {
        errors.put( "connectionType", ex.getMessage() );
    }

    pageContext.setAttribute( "connectionType", connectionType );

    // When the certificate stores are read-only, the issuer form is not offered. A submitted form is still passed to
    // the store, which refuses it.
    final boolean readOnly = CertificateStoreManager.isReadOnly();
    pageContext.setAttribute( "readOnly", readOnly );

   if (save) {

       // Verify that fields were completed
       if (organizationalUnit == null) {
           errors.put("organizationalUnit", "");
       }
       if (organization == null) {
           errors.put("organization", "");
       }
       if (city == null) {
           errors.put("city", "");
       }
       if (state == null) {
           errors.put("state", "");
       }
       // OF-3513: A certificate's country code is exactly two characters (ISO 3166-1); Bouncy Castle refuses any other length.
       if (countryCode == null || countryCode.length() != 2) {
           errors.put("countryCode", "");
       }
       if (errors.isEmpty()) {
           try {
               // When updating certificates through the admin console, do not cause changes to restart the website, as
               // that is very likely to log out the administrator that is performing the changes. As the keystore change
               // event is async, this line disables restarting the plugin for a few minutes.
               // A read-only store refuses the change, so do not pause: that would delay a restart needed for an update made outside Openfire.
               if (!readOnly) {
                   XMPPServer.getInstance().getPluginManager().getPluginByCanonicalName("admin")
                       .ifPresent(plugin -> ((AdminConsolePlugin) plugin).pauseAutoRestartEnabled(Duration.ofMinutes(5)));
               }

               // Update the self-signed certificates with the new issuer details, and save the store.
               identityStore.updateIssuerOfSelfSignedCertificates(organizationalUnit, organization, city, state, countryCode);
               // Log the event
               webManager.logEvent("generated SSL signing request", null);
               response.sendRedirect("security-keystore.jsp?connectionType="+connectionType);
               return;
           }
           catch (CertificateStoreReadOnlyException e) {
               errors.put("readOnly", e.getMessage());
           }
           catch (Exception e) {
               e.printStackTrace();
               errors.put("general", "");
           }
       }
   }
%>

<html>
<head>
    <title>
        <fmt:message key="ssl.signing-request.title"/>
    </title>
    <meta name="pageID" content="security-keystore-${connectionType}"/>
</head>
<body>

<% pageContext.setAttribute("errors", errors); %>
<c:forEach var="err" items="${errors}">
    <admin:infobox type="error">
        <c:choose>
            <c:when test="${err.key eq 'readOnly'}">
                <fmt:message key="ssl.certificates.read-only.refused"/> <c:out value="${err.value}"/>
            </c:when>
            <c:when test="${err.key eq 'organizationalUnit'}">
                <fmt:message key="ssl.signing-request.enter_ou" />
            </c:when>
            <c:when test="${err.key eq 'organization'}">
                <fmt:message key="ssl.signing-request.enter_o" />
            </c:when>
            <c:when test="${err.key eq 'city'}">
                <fmt:message key="ssl.signing-request.enter_city" />
            </c:when>
            <c:when test="${err.key eq 'state'}">
                <fmt:message key="ssl.signing-request.enter_state" />
            </c:when>
            <c:when test="${err.key eq 'countryCode'}">
                <fmt:message key="ssl.signing-request.enter_country" />
            </c:when>
            <c:otherwise>
                <c:out value="${err.key}"/>
                <c:if test="${not empty err.value}">
                    <fmt:message key="admin.error"/>: <c:out value="${err.value}"/>
                </c:if>
            </c:otherwise>
        </c:choose>
    </admin:infobox>
</c:forEach>

<c:choose>
<c:when test="${readOnly}">
    <admin:infobox type="info">
        <fmt:message key="ssl.certificates.read-only.notice"/>
    </admin:infobox>
</c:when>
<c:otherwise>
<!-- BEGIN 'Issuer information form' -->
<form action="security-keystore-signing-request.jsp" method="post">
    <input type="hidden" name="csrf" value="${csrf}">
    <input type="hidden" name="save" value="true">
    <input type="hidden" name="connectionType" value="${connectionType}">
    <div class="jive-contentBoxHeader">
        <fmt:message key="ssl.signing-request.issuer_information"/>
    </div>
    <div class="jive-contentBox">
        <p>
            <fmt:message key="ssl.signing-request.issuer_information_info"/>
        </p>
        <table>
            <tbody>
                <tr>
                    <td style="width: 1%; white-space: nowrap">
                        <label for="namef">
                            <fmt:message key="ssl.signing-request.name"/>
                            :</label>
                    </td>
                    <td>
                        <input type="text" name="name" size="50" maxlength="75"
                               value="<%= StringUtils.escapeForXML(name) %>" id="namef" disabled="disabled">
                    </td>
                </tr>
                <tr>
                    <td style="width: 1%; white-space: nowrap">
                        <label for="ouf"><fmt:message key="ssl.signing-request.organizational_unit"/>:</label></td>
                    <td>
                        <input type="text" name="ou" size="50" maxlength="75" value="<%= StringUtils.escapeForXML(organizationalUnit) %>" id="ouf">
                    </td>
                </tr>
                <tr>
                    <td style="width: 1%; white-space: nowrap">
                        <label for="of"><fmt:message key="ssl.signing-request.organization"/>:</label></td>
                    <td>
                        <input type="text" name="o" size="50" maxlength="75" value="<%= StringUtils.escapeForXML(organization) %>" id="of">
                    </td>
                </tr>
                <tr>
                    <td style="width: 1%; white-space: nowrap">
                        <label for="cityf"><fmt:message key="ssl.signing-request.city"/>:</label></td>
                    <td>
                        <input type="text" name="city" size="50" maxlength="75" value="<%= StringUtils.escapeForXML(city) %>" id="cityf">
                    </td>
                </tr>
                <tr>
                    <td style="width: 1%; white-space: nowrap">
                        <label for="statef"><fmt:message key="ssl.signing-request.state"/>:</label></td>
                    <td>
                        <input type="text" name="state" size="30" maxlength="75" value="<%= StringUtils.escapeForXML(state) %>" id="statef">
                    </td>
                </tr>
                <tr>
                    <td style="width: 1%; white-space: nowrap">
                        <label for="countryf"><fmt:message key="ssl.signing-request.country"/>:</label></td>
                    <td>
                        <input type="text" name="country" size="2" maxlength="2" value="<%= StringUtils.escapeForXML(countryCode) %>" id="countryf">
                    </td>
                </tr>
              <tr>
                  <td colspan="2">
                      <br>
                      <input type="submit" name="install" value="<fmt:message key="ssl.signing-request.save" />">
                  </td>
              </tr>
          </tbody>
          </table>
      </div>
  </form>
  <!-- END 'Issuer information form' -->
</c:otherwise>
</c:choose>
  </body>
</html>
