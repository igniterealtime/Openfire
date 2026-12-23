<%--
  -
  - Copyright (C) 2004-2010 Jive Software, 2017-2026 Ignite Realtime Foundation. All rights reserved.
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
<%@ page import="org.jivesoftware.admin.AdminConsole,
                org.jivesoftware.openfire.admin.AdminManager"
    errorPage="error.jsp"
%>
<%@ page import="org.jivesoftware.openfire.cluster.ClusterManager" %>
<%@ page import="org.jivesoftware.openfire.container.AdminConsolePlugin" %>
<%@ page import="org.xmpp.packet.JID" %>
<%@ page import="org.jivesoftware.openfire.auth.*" %>
<%@ page import="java.util.HashMap" %>
<%@ page import="java.util.Map" %>
<%@ page import="org.jivesoftware.admin.LoginLimitManager" %>
<%@ page import="java.net.URL" %>
<%@ page import="java.lang.StringBuilder" %>
<%@ page import="org.slf4j.LoggerFactory" %>
<%@ page import="org.eclipse.jetty.util.URIUtil" %>
<%@ page import="org.jivesoftware.util.ParamUtils" %>
<%@ page import="org.jivesoftware.util.CookieUtils" %>
<%@ page import="java.util.Base64" %>
<%@ page import="org.jivesoftware.util.StringUtils" %>
<%@ page import="org.jivesoftware.util.LocaleUtils" %>

<%@ taglib uri="http://java.sun.com/jsp/jstl/core" prefix="c" %>
<%@ taglib uri="http://java.sun.com/jsp/jstl/fmt" prefix="fmt" %>

<%-- Define Administration Bean --%>
<jsp:useBean id="admin" class="org.jivesoftware.util.WebManager"  />
<% admin.init(request, response, session, application, out ); %>

<%!
    /**
     * Returns the path, with its dot segments resolved, if it is safe to redirect to after login; otherwise
     * "index.jsp". Browsers interpret a path that starts with "//host" or "/\host" as a reference to another host,
     * which would turn the redirect into an open redirect (OF-834). Jetty's {@code sendRedirect} resolves dot
     * segments after this method runs, so "/.//host" and "/a/..//host" become "//host": the check must run on the
     * normalised value, which is also what gets returned.
     */
    static String localPath(String path) {
        // Browsers drop tabs and newlines from URLs, so "/<tab>/host" would also reach another host.
        for (int i = 0; i < path.length(); i++) {
            if (Character.isISOControl(path.charAt(i))) {
                return "index.jsp";
            }
        }
        final String normalized = URIUtil.normalizePathQuery(path);
        if (normalized == null || !normalized.startsWith("/")
            || (normalized.length() > 1 && (normalized.charAt(1) == '/' || normalized.charAt(1) == '\\'))) {
            return "index.jsp";
        }
        return normalized;
    }

    static String go(String url) {
        if (url == null) {
            return "index.jsp";
        }
        else {
            if (url.startsWith("/")) {
                return localPath(url);
            }
            try {
                URL u = new URL(url);
                StringBuilder s = new StringBuilder();
                if (u.getPath().isEmpty()) {
                    s.append("/");
                } else {
                    s.append(u.getPath());
                }
                if (u.getQuery() != null) {
                    s.append('?');
                    s.append(u.getQuery());
                }
                if (u.getRef() != null) {
                    s.append('#');
                    s.append(u.getRef());
                }
                return localPath(s.toString());
            } catch(Exception e) {
                return "index.jsp";
            }
        }
    }
%>

<%-- Check if in setup mode --%>
<%
    if (admin.isSetupMode()) {
        response.sendRedirect("setup/index.jsp");
        return;
    }

    if (AuthFactory.isOneTimeAccessTokenEnabled()) {
        response.sendRedirect("/loginToken.jsp");
    }
%>

<% // get parameters
    String username = ParamUtils.getParameter(request, "username");

    String password = ParamUtils.getParameter(request, "password");
    String url = ParamUtils.getParameter(request, "url");
    url = StringUtils.escapeHTMLTags(url);

    // SSO between cluster nodes
    String secret = ParamUtils.getParameter(request, "secret");
    String nodeID = ParamUtils.getParameter(request, "nodeID");
    String nonce = ParamUtils.getParameter(request, "nonce");

    // The user auth token:
    AuthToken authToken = null;

    // Check the request/response for a login token

    Map<String, String> errors = new HashMap<>();

    boolean login = ParamUtils.getBooleanParameter(request, "login");
    Cookie csrfCookie = CookieUtils.getCookie(request, "csrf");
    String csrfParam = ParamUtils.getParameter(request, "csrf");

    if (login) {
        if (csrfCookie == null || csrfParam == null || !csrfCookie.getValue().equals(csrfParam)) {
            login = false;
            errors.put("csrf", "CSRF Failure!");
        }
    }
    csrfParam = StringUtils.randomString(15);
    CookieUtils.setCookie(request, response, "csrf", csrfParam, -1);
    pageContext.setAttribute("csrf", csrfParam);

    if (login) {
        String loginUsername = username;
        try {
            if (loginUsername != null) {
                try {
                    loginUsername = JID.escapeNode(loginUsername);
                } catch (IllegalArgumentException e) {
                    // OF-3402: Treat a username that cannot be escaped as a failed login, rather than producing an error page.
                    throw new UnauthorizedException("Username '" + username + "' cannot be used in an XMPP address.", e);
                }
            }
            if (secret != null && nodeID != null) {
                if (StringUtils.hash(AdminConsolePlugin.secret).equals(secret) && ClusterManager.isClusterMember(Base64.getUrlDecoder().decode(nodeID))) {
                    authToken = AuthToken.generateUserToken(loginUsername);
                }
                else {
                    throw new UnauthorizedException("SSO failed. Invalid secret or node ID was provided");
                }
            }
            else {
                // Check that a username was provided before trying to verify credentials
                if (loginUsername != null) {
                    if (LoginLimitManager.getInstance().hasHitConnectionLimit(loginUsername, request.getRemoteAddr())) {
                        throw new UnauthorizedException("User '" + loginUsername +"' or address '" + request.getRemoteAddr() + "' has his login attempt limit.");
                    }
                    final boolean isAdmin;
                    try {
                        isAdmin = AdminManager.getInstance().isUserAdmin(loginUsername, true);
                    } catch (IllegalArgumentException e) {
                        // OF-3402: Treat a username that cannot be used in an XMPP address as a failed login, rather than producing an error page.
                        throw new UnauthorizedException("Username '" + username + "' cannot be used in an XMPP address.", e);
                    }
                    if (!isAdmin) {
                        throw new UnauthorizedException("User '" + loginUsername + "' not allowed to login.");
                    }
                    authToken = AuthFactory.authenticate(loginUsername, password);
                    session = admin.invalidateSession();
                }
                else {
                    errors.put("unauthorized", LocaleUtils.getLocalizedString("login.failed.unauthorized"));
                }
            }
            if (errors.isEmpty()) {
                LoginLimitManager.getInstance().recordSuccessfulAttempt(loginUsername, request.getRemoteAddr());
                session.setAttribute("jive.admin.authToken", authToken);
                response.sendRedirect(go(url));
                return;
            }
        }
        catch (ConnectionException ue) {
            LoggerFactory.getLogger("login.jsp").debug("Error occurred while trying to authenticate user '{}' on the admin console.", username, ue);
            errors.put("connection", LocaleUtils.getLocalizedString("login.failed.connection"));
        }
        catch (InternalUnauthenticatedException ue) {
            LoggerFactory.getLogger("login.jsp").debug("Error occurred while trying to authenticate user '{}' on the admin console.", username, ue);
            errors.put("authentication", LocaleUtils.getLocalizedString("login.failed.authentication"));
        }
        catch (UnauthorizedException ue) {
            LoggerFactory.getLogger("login.jsp").debug("Error occurred while trying to authenticate user '{}' on the admin console.", username, ue);
            LoginLimitManager.getInstance().recordFailedAttempt(username, request.getRemoteAddr());
            // Provide a special message if the user provided something containing @
            if (username.contains("@")){
                errors.put("unauthorized", LocaleUtils.getLocalizedString("login.failed.lookslikeemail"));
            } else {
                errors.put("unauthorized", LocaleUtils.getLocalizedString("login.failed.unauthorized"));
            }
        }
    }

    // Escape HTML tags in username to prevent cross-site scripting attacks. This
    // is necessary because we display the username in the page below.
    username = StringUtils.escapeHTMLTags(username);

%>

<!DOCTYPE html>

<html>
<head>
    <meta charset="UTF-8">
    <meta http-equiv="X-UA-Compatible" content="IE=edge">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title><%= AdminConsole.getAppName() %> <fmt:message key="login.title" /></title>
    <script>
        <!--
        // break out of frames
        if (self.parent.frames.length !== 0) {
            self.parent.location=document.location;
        }
        function updateFields(el) {
            if (el.checked) {
                document.loginForm.username.disabled = true;
                document.loginForm.password.disabled = true;
            }
            else {
                document.loginForm.username.disabled = false;
                document.loginForm.password.disabled = false;
                document.loginForm.username.focus();
            }
        }
        //-->
    </script>
    <link rel="stylesheet" href="style/framework/css/bootstrap.min.css" type="text/css">
    <link rel="stylesheet" href="style/framework/css/font-awesome.min.css" type="text/css">
    <link rel="stylesheet" href="style/global.css" type="text/css">
    <link rel="stylesheet" href="style/login.css" type="text/css">
</head>

<body>
    <div class="jive-form-body">
        <div class="row justify-content-center">
            <div class="jive-form-holder">
                <div class="jive-form-content">
                    <div class="jive-form-items">
                        <img src="images/login_logo.gif" alt="">
                        <h3><fmt:message key="admin.console" /></h3>
                        <form action="login.jsp" name="loginForm" method="post">
                            <!-- BEGIN hidden input -->
                            <%  if (url != null) { %> <input type="hidden" name="url" value="<%= StringUtils.escapeForXML(url) %>"> <% } %>
                            <input type="hidden" name="login" value="true">
                            <input type="hidden" name="csrf" value="${csrf}">
                            <!-- END hidden input -->

                            <!-- BEGIN login box -->
                            <div class="jive-body-input-box">
                                <div class="jive-input-box">
                                    <input class="form-control" type="text" name="username"  maxlength="50" id="u01" value="<%= (username != null ? StringUtils.removeXSSCharacters(username) : "") %>" placeholder="<fmt:message key="login.username"/>" >
                                    <span style="position: absolute"><i class="fa fa-user"></i></span>
                                </div>
                                <div class="jive-input-box">
                                    <input class="form-control" type="password" name="password" maxlength="50" id="p01" placeholder="<fmt:message key="login.password" />" >
                                    <span style="position: absolute"><i class="fa fa-key"></i></span>
                                </div>
                            </div>
                            <div class="row">
                                <div class="col-lg-12 col-md-12 col-sm-12 ">
                                    <div class="jive-form-button">
                                        <button id="submit" type="submit" class="jive-ibtn jive-btn-gradient"><fmt:message key="login.login" /></button> 
                                    </div>
                                </div>
                            </div>
                            <!-- END login box -->

                            <!-- BEGIN error box -->
                            <noscript>
                                <table class="table table-sm table-responsive table-borderless">
                                    <tbody>
                                        <tr>
                                            <td class="jive-error-text" ><i class="fa fa-close fa-lg"></i></td>
                                            <td class=" jive-error-text" ><p><fmt:message key="login.error" /></p></td>
                                        </tr>
                                    </tbody>
                                </table> 
                            </noscript>
                            <%  if (!errors.isEmpty()) { %>
                                <% for (String error:errors.values()) { %>
                                    <table class="table table-sm table-responsive table-borderless">
                                        <tbody>
                                            <tr>
                                                <td class="jive-error-text" ><i class="fa fa-close fa-lg"></i></td>
                                                <td class="jive-error-text"><p><%= error%></p></td>
                                            </tr>
                                        </tbody>
                                    </table>
                                <% } %>
                            <%  } %>
                            <!-- END error box -->
                        </form>
                        <div class="text" id="jive-loginVersion"> <%= AdminConsole.getAppName() %>, <fmt:message key="login.version" />: <%= AdminConsole.getVersionString() %></div>
                    </div>
                </div>
            </div>
        </div>
    </div>

    <script>
    <!--
        if (document.loginForm.username.value === '')  {
            document.loginForm.username.focus();
        } else {
            document.loginForm.password.focus();
        }
    //-->
    </script>

</body>
</html>
