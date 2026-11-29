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
<%@ page import="org.jivesoftware.openfire.XMPPServer" %>
<%@ page import="java.lang.reflect.Method" %>
<%@ page import="java.util.HashMap"%>
<%@ page import="java.util.Locale"%>
<%@ page import="java.util.Map"%>
<%@ page import="org.jivesoftware.util.*" %>
<%@ page import="java.nio.file.Path" %>
<%@ page import="java.nio.file.Files" %>

<%@ taglib uri="http://java.sun.com/jsp/jstl/core" prefix="c" %>
<%@ taglib uri="http://java.sun.com/jsp/jstl/fmt" prefix="fmt" %>

<%
    // Redirect if we've already run setup:
    if (!XMPPServer.getInstance().isSetupMode()) {
        response.sendRedirect("setup-completed.jsp");
        return;
    }
%>

<%
    boolean jreVersionCompatible = false;
    boolean servlet22Installed = false;
    boolean jsp11Installed = false;
    boolean jiveJarsInstalled = false;
    boolean openfireHomeExists = false;
    Path openfireHome = null;

    // Check for min JRE requirement
    int MIN_JAVA_VERSION = 11;
    try {
        String version = System.getProperty("java.version");
        jreVersionCompatible = Integer.parseInt(version.split("[-.]+")[0]) >= MIN_JAVA_VERSION;
    }
    catch (Exception ignored) {}
    // Check for Servlet 2.3:
    try {
        Class c = ClassUtils.forName("javax.servlet.http.HttpSession");
        Method m = c.getMethod("getAttribute",new Class[]{String.class});
        servlet22Installed = true;
    }
    catch (ClassNotFoundException cnfe) {}
    // Check for JSP 1.1:
    try {
        ClassUtils.forName("javax.servlet.jsp.tagext.Tag");
        jsp11Installed = true;
    }
    catch (ClassNotFoundException cnfe) {}
    // Check that the Openfire jar are installed:
    try {
        ClassUtils.forName("org.jivesoftware.openfire.XMPPServer");
        jiveJarsInstalled = true;
    }
    catch (ClassNotFoundException cnfe) {}

    // Try to determine what the jiveHome directory is:
    try {
        Class jiveGlobalsClass = ClassUtils.forName("org.jivesoftware.util.JiveGlobals");
        Method getOpenfireHomeMethod = jiveGlobalsClass.getMethod("getHomePath", (Class[])null);
        openfireHome = (Path)getOpenfireHomeMethod.invoke(jiveGlobalsClass, (Object[])null);
        if (openfireHome != null) {
            openfireHomeExists = Files.exists(openfireHome);
        }
    }
    catch (Exception e) {
        e.printStackTrace();
    }

    pageContext.setAttribute( "jreVersionCompatible", jreVersionCompatible );
    pageContext.setAttribute( "servlet22Installed", servlet22Installed );
    pageContext.setAttribute( "jsp11Installed", jsp11Installed );
    pageContext.setAttribute( "jiveJarsInstalled", jiveJarsInstalled );
    pageContext.setAttribute( "configLocation", JiveGlobals.getConfigLocation() );
    pageContext.setAttribute( "configLocationExistsAndAccessible", Files.isWritable(JiveGlobals.getConfigLocation()) );
    pageContext.setAttribute( "securityConfigLocation", JiveGlobals.getSecurityConfigLocation() );
    pageContext.setAttribute( "securityConfigLocationExistsAndAccessible", Files.isWritable(JiveGlobals.getSecurityConfigLocation()) );
    pageContext.setAttribute( "openfireHomeExists", openfireHomeExists );
    pageContext.setAttribute( "openfireHome", openfireHome );
    pageContext.setAttribute( "localizedTitle", LocaleUtils.getLocalizedString("title") );

    // Get parameters
    String localeCode = ParamUtils.getParameter(request,"localeCode");
    boolean save = request.getParameter("save") != null;

    Map<String, String> errors = new HashMap<>();

    Cookie csrfCookie = CookieUtils.getCookie(request, "csrf");
    String csrfParam = ParamUtils.getParameter(request, "csrf");

    if (save) {
        if (csrfCookie == null || csrfParam == null || !csrfCookie.getValue().equals( csrfParam ) ) {
            save = false;
            errors.put( "general", "CSRF Failure!" );
        }
    }

    csrfParam = StringUtils.randomString(15);
    CookieUtils.setCookie(request, response, "csrf", csrfParam, -1);
    pageContext.setAttribute("csrf", csrfParam);

    if (save) {
        Locale newLocale;
        if (localeCode != null) {
            newLocale = LocaleUtils.localeCodeToLocale(localeCode.trim());
            if (newLocale == null) {
                errors.put("localeCode","");
            }
            else {
                JiveGlobals.setLocale(newLocale);
                // redirect
                response.sendRedirect("setup-host-settings.jsp");
                return;
            }
        }
    }

    Locale locale = JiveGlobals.getLocale();
    pageContext.setAttribute( "localizedTitle", LocaleUtils.getLocalizedString("title") );
    pageContext.setAttribute( "errors", errors );
%>

<html>
<head>
<title><fmt:message key="setup.index.title" /></title>
<meta name="currentStep" content="0"/>
</head>
<body>

    <h1>
        <fmt:message key="setup.index.title" />
    </h1>

    <c:if test="${not empty errors}">
        <div class="error">
            <c:forEach var="err" items="${errors}">
                <c:out value="${err.value}"/><br/>
            </c:forEach>
        </div>
    </c:if>

    <c:choose>
        <c:when test="${not jreVersionCompatible or not servlet22Installed or not jsp11Installed or not jiveJarsInstalled or not openfireHomeExists or not configLocationExistsAndAccessible or not securityConfigLocationExistsAndAccessible}">
            <div class="error">
                <fmt:message key="setup.env.check.error"/> <fmt:message key="title"/> <fmt:message key="setup.title"/>.
            </div>

            <div class="jive-contentBox">

                <p>
                    <fmt:message key="setup.env.check.error_info">
                        <fmt:param value="${localizedTitle}"/>
                    </fmt:message>
                </p>

                <table cellpadding="3" cellspacing="2">
                    <c:choose>
                        <c:when test="${jreVersionCompatible}">
                            <tr>
                                <td><img src="../images/check.gif" width="13" height="13"></td>
                                <td><fmt:message key="setup.env.check.jdk"/></td>
                            </tr>
                        </c:when>
                        <c:otherwise>
                            <tr>
                                <td><img src="../images/x.gif" width="13" height="13"></td>
                                <td><span class="jive-setup-error-text"><fmt:message key="setup.env.check.jdk"/></span></td>
                            </tr>
                        </c:otherwise>
                    </c:choose>
                    <c:choose>
                        <c:when test="${servlet22Installed}">
                            <tr>
                                <td><img src="../images/check.gif" width="13" height="13"></td>
                                <td><fmt:message key="setup.env.check.servlet"/></td>
                            </tr>
                        </c:when>
                        <c:otherwise>
                            <tr>
                                <td><img src="../images/x.gif" width="13" height="13"></td>
                                <td><span class="jive-setup-error-text"><fmt:message key="setup.env.check.servlet"/></span></td>
                            </tr>
                        </c:otherwise>
                    </c:choose>
                    <c:choose>
                        <c:when test="${jsp11Installed}">
                            <tr>
                                <td><img src="../images/check.gif" width="13" height="13"></td>
                                <td><fmt:message key="setup.env.check.jsp"/></td>
                            </tr>
                        </c:when>
                        <c:otherwise>
                            <tr>
                                <td><img src="../images/x.gif" width="13" height="13"></td>
                                <td><span class="jive-setup-error-text"><fmt:message key="setup.env.check.jsp"/></span></td>
                            </tr>
                        </c:otherwise>
                    </c:choose>
                    <c:choose>
                        <c:when test="${jiveJarsInstalled}">
                            <tr>
                                <td><img src="../images/check.gif" width="13" height="13"></td>
                                <td><fmt:message key="title"/> <fmt:message key="setup.env.check.class"/></td>
                            </tr>
                        </c:when>
                        <c:otherwise>
                            <tr>
                                <td><img src="../images/x.gif" width="13" height="13"></td>
                                <td><span class="jive-setup-error-text"><fmt:message key="title"/> <fmt:message key="setup.env.check.class"/></span></td>
                            </tr>
                        </c:otherwise>
                    </c:choose>
                    <c:choose>
                        <c:when test="${openfireHomeExists}">
                            <tr>
                                <td><img src="../images/check.gif" width="13" height="13"></td>
                                <td><fmt:message key="setup.env.check.jive"/> (<tt><c:out value="${openfireHome}"/></tt>)</td>
                            </tr>
                        </c:when>
                        <c:otherwise>
                            <tr>
                                <td><img src="../images/x.gif" width="13" height="13"></td>
                                <td><span class="jive-setup-error-text"><fmt:message key="setup.env.check.not_home"/></span></td>
                            </tr>
                        </c:otherwise>
                    </c:choose>
                    <c:if test="${openfireHomeExists}">
                        <c:choose>
                            <c:when test="${configLocationExistsAndAccessible}">
                                <tr>
                                    <td><img src="../images/check.gif" width="13" height="13"></td>
                                    <td><fmt:message key="setup.env.check.config_found">
                                            <fmt:param><c:out value="${configLocation}"/></fmt:param>
                                        </fmt:message>
                                    </td>
                                </tr>
                            </c:when>
                            <c:otherwise>
                                <tr>
                                    <td><img src="../images/x.gif" width="13" height="13"></td>
                                    <td><fmt:message key="setup.env.check.config_not_loaded">
                                            <fmt:param><c:out value="${configLocation}"/></fmt:param>
                                        </fmt:message>
                                    </td>
                                </tr>
                            </c:otherwise>
                        </c:choose>
                        <c:choose>
                            <c:when test="${securityConfigLocationExistsAndAccessible}">
                                <tr>
                                    <td><img src="../images/check.gif" width="13" height="13"></td>
                                    <td><fmt:message key="setup.env.check.config_found">
                                        <fmt:param><c:out value="${securityConfigLocation}"/></fmt:param>
                                    </fmt:message>
                                    </td>
                                </tr>
                            </c:when>
                            <c:otherwise>
                                <tr>
                                    <td><img src="../images/x.gif" width="13" height="13"></td>
                                    <td><fmt:message key="setup.env.check.config_not_loaded">
                                        <fmt:param><c:out value="${securityConfigLocation}"/></fmt:param>
                                    </fmt:message>
                                    </td>
                                </tr>
                            </c:otherwise>
                        </c:choose>
                    </c:if>
                </table>
            </div>

            <p>
                <fmt:message key="setup.env.check.doc"/>
            </p>

        </c:when>
        <c:otherwise>

            <p>
                <fmt:message key="setup.index.info">
                    <fmt:param value="${localizedTitle}" />
                </fmt:message>
            </p>

            <!-- BEGIN jive-contentBox -->
            <div class="jive-contentBox">

                <h2><fmt:message key="setup.index.choose_lang" /></h2>

                <form action="index.jsp" name="sform">
                    <input type="hidden" name="csrf" value="${csrf}">
                    <%  boolean usingPreset = false;
                        Locale[] locales = Locale.getAvailableLocales();
                        for ( final Locale value : locales ) {
                            usingPreset = value.equals( locale );
                            if ( usingPreset ) { break; }
                        }

                        pageContext.setAttribute( "usingPreset", usingPreset );
                        pageContext.setAttribute( "locale", locale.toString() );
                    %>
                    <div id="jive-setup-language">
                        <p>
                            <label for="bg">
                                <input type="radio" name="localeCode" value="bg" ${locale eq 'bg' ? 'checked' : ''} id="bg" />
                                <b>Български</b> (bg)
                            </label><br>

                            <label for="cs_CZ">
                                <input type="radio" name="localeCode" value="cs_CZ" ${locale eq 'cs_CZ' ? 'checked' : ''} id="cs_CZ" />
                                <b>Czech</b> (cs_CZ)
                            </label><br>

                            <label for="de">
                                <input type="radio" name="localeCode" value="de" ${locale eq 'de' ? 'checked' : ''} id="de" />
                                <b>Deutsch</b> (de)
                            </label><br>

                            <label for="el">
                                <input type="radio" name="localeCode" value="el" ${locale eq 'el' ? 'checked' : ''} id="el" />
                                <b>Ελληνικά</b> (el)
                            </label><br>

                            <label for="en">
                                <input type="radio" name="localeCode" value="en" ${locale eq 'en' ? 'checked' : ''} id="en" />
                                <b>English</b> (en)
                            </label><br>

                            <label for="es">
                                <input type="radio" name="localeCode" value="es" ${locale eq 'es' ? 'checked' : ''} id="es" />
                                <b>Espa&ntilde;ol</b> (es)
                            </label><br>

                            <label for="et">
                                <input type="radio" name="localeCode" value="et" ${locale eq 'et' ? 'checked' : ''} id="et" />
                                <b>Eesti</b> (et)
                            </label><br>

                            <label for="fa_IR">
                                <input type="radio" name="localeCode" value="fa_IR" ${locale eq 'fa_IR' ? 'checked' : ''} id="fa_IR" />
                                (fa_IR) <b>فارسی</b>
                            </label><br>

                            <label for="fi">
                                <input type="radio" name="localeCode" value="fi" ${locale eq 'fi' ? 'checked' : ''} id="fi" />
                                <b>Suomi</b> (fi)
                            </label><br>

                            <label for="fr">
                                <input type="radio" name="localeCode" value="fr" ${locale eq 'fr' ? 'checked' : ''} id="fr" />
                                <b>Fran&ccedil;ais</b> (fr)
                            </label><br>

                            <label for="he">
                                <input type="radio" name="localeCode" value="he" ${locale eq 'he' ? 'checked' : ''} id="he" />
                                (he) <b>עברית</b>
                            </label><br>

                            <label for="hu">
                                <input type="radio" name="localeCode" value="hu" ${locale eq 'hu' ? 'checked' : ''} id="hu" />
                                <b>Magyar</b> (hu)
                            </label><br>

                            <label for="it_IT">
                                <input type="radio" name="localeCode" value="it_IT" ${locale eq 'it_IT' ? 'checked' : ''} id="it_IT" />
                                <b>Italiano</b> (it_IT)
                            </label><br>

                            <label for="ja_JP">
                                <input type="radio" name="localeCode" value="ja_JP" ${locale eq 'ja_JP' ? 'checked' : ''} id="ja_JP" />
                                <b>日本語</b> (ja_JP)
                            </label><br>

                            <label for="ko">
                                <input type="radio" name="localeCode" value="ko" ${locale eq 'ko' ? 'checked' : ''} id="ko" />
                                <b>한국어</b> (ko)
                            </label><br>

                            <label for="lt">
                                <input type="radio" name="localeCode" value="lt" ${locale eq 'lt' ? 'checked' : ''} id="lt" />
                                <b>Lietuvių</b> (lt)
                            </label><br>

                            <label for="lv">
                                <input type="radio" name="localeCode" value="lv" ${locale eq 'lv' ? 'checked' : ''} id="lv" />
                                <b>Latviešu</b> (lv)
                            </label><br>

                            <label for="nl">
                                <input type="radio" name="localeCode" value="nl" ${locale eq 'nl' ? 'checked' : ''} id="nl" />
                                <b>Nederlands</b> (nl)
                            </label><br>

                            <label for="pl_PL">
                                <input type="radio" name="localeCode" value="pl_PL" ${locale eq 'pl_PL' ? 'checked' : ''} id="pl_PL" />
                                <b>Polski</b> (pl_PL)
                            </label><br>

                            <label for="pt_PT">
                                <input type="radio" name="localeCode" value="pt_PT" ${locale eq 'pt_PT' ? 'checked' : ''} id="pt_PT" />
                                <b>Portugu&ecirc;s Portugal</b> (pt_PT)
                            </label><br>

                            <label for="pt_BR">
                                <input type="radio" name="localeCode" value="pt_BR" ${locale eq 'pt_BR' ? 'checked' : ''} id="pt_BR" />
                                <b>Portugu&ecirc;s Brasileiro</b> (pt_BR)
                            </label><br>

                            <label for="ro">
                                <input type="radio" name="localeCode" value="ro" ${locale eq 'ro' ? 'checked' : ''} id="ro" />
                                <b>Română</b> (ro)
                            </label><br>

                            <label for="ru_RU">
                                <input type="radio" name="localeCode" value="ru_RU" ${locale eq 'ru_RU' ? 'checked' : ''} id="ru_RU" />
                                <b>&#x420;&#x443;&#x441;&#x441;&#x43A;&#x438;&#x439;</b> (ru_RU)
                            </label><br>

                            <label for="sk">
                                <input type="radio" name="localeCode" value="sk" ${locale eq 'sk' ? 'checked' : ''} id="sk" />
                                <b>Sloven&#269;ina</b> (sk)
                            </label><br>

                            <label for="sv">
                                <input type="radio" name="localeCode" value="sv" ${locale eq 'sv' ? 'checked' : ''} id="sv" />
                                <b>Svenska</b> (sv)
                            </label><br>

                            <label for="tr_TR">
                                <input type="radio" name="localeCode" value="tr_TR" ${locale eq 'tr_TR' ? 'checked' : ''} id="tr_TR" />
                                <b>Türkçe</b> (tr_TR)
                            </label><br>

                            <label for="uk_UA">
                                <input type="radio" name="localeCode" value="uk_UA" ${locale eq 'uk_UA' ? 'checked' : ''} id="uk_UA" />
                                <b>Українська</b> (uk_UA)
                            </label><br>

                            <label for="zh_CN">
                                <input type="radio" name="localeCode" value="zh_CN" ${locale eq 'zh_CN' ? 'checked' : ''} id="zh_CN" />
                                <img src="../images/setup_language_zh_CN.gif" align="top" />
                                <b>Simplified Chinese</b> (zh_CN)
                            </label><br>

                            <label for="zh_TW">
                                <input type="radio" name="localeCode" value="zh_TW" ${locale eq 'zh_TW' ? 'checked' : ''} id="zh_TW" />
                                <b>繁體中文</b> (zh_TW)
                            </label><br>
                        </p>
                    </div>

                    <div align="right">
                        <input type="Submit" name="save" value="<fmt:message key="global.continue" />" id="jive-setup-save">
                    </div>
                </form>

            </div>

            <p class="info">
                <fmt:message key="locale.translator-invitation"/>
            </p>
            <!-- END jive-contentBox -->

        </c:otherwise>
    </c:choose>


</body>
</html>
