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

import org.awaitility.Awaitility;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.cluster.ClusterManager;
import org.jivesoftware.openfire.muc.spi.FMUCServiceCoordinator;
import org.jivesoftware.openfire.muc.spi.FMUCServiceSettings;
import org.jivesoftware.openfire.muc.spi.FMUCServiceSettings.Timing;
import org.jivesoftware.util.JiveGlobals;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.servlet.RequestDispatcher;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link MUCServiceFederationServlet}, the FMUC settings page of a group chat service: what it accepts
 * as a duration and a peer domain, that it changes nothing without the page's CSRF token, and that it says when
 * clustering keeps the rooms of the service from federating.
 *
 * @author Matthew Vivian
 */
public class MUCServiceFederationServletTest
{
    /** A Jive property that the cluster manager's reload of the Jive properties removes, which tells that it is done. */
    private static final String RELOAD_SENTINEL = "fmuc.test.properties-not-reloaded";

    @BeforeAll
    public static void configureProperties() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @AfterAll
    public static void clearProperties() {
        Fixtures.clearExistingProperties();
    }

    /**
     * The page as a GET of the given service shows it, with FMUC switched on for the server, and the value it is given
     * for the notice that clustering keeps the service's rooms from federating.
     */
    private static Object clusteringNoticeShownOnGet() throws Exception {
        FMUCServiceCoordinator.FMUC_ENABLED.setValue(true);
        try {
            final FMUCServiceSettings settings = mock(FMUCServiceSettings.class);
            when(settings.getServiceDefaults()).thenReturn(Map.of());
            when(settings.getPeerOverrides()).thenReturn(new java.util.TreeMap<>());
            when(settings.getStrippedPresenceExtensions()).thenReturn("");
            final HttpServletRequest request = mock(HttpServletRequest.class);
            when(request.getParameter("mucname")).thenReturn("conference");
            when(request.getRequestDispatcher(anyString())).thenReturn(mock(RequestDispatcher.class));
            final Map<String, Object> attributes = new HashMap<>();
            doAnswer(invocation -> attributes.put(invocation.getArgument(0), invocation.getArgument(1)))
                .when(request).setAttribute(anyString(), any());

            new MUCServiceFederationServlet(name -> true, name -> settings).doGet(request, mock(HttpServletResponse.class));
            return attributes.get("clusteringKeepsFmucOff");
        } finally {
            FMUCServiceCoordinator.FMUC_ENABLED.setValue(FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue());
        }
    }

    @Test
    @Tag("fmuc-R81")
    public void pageSaysThatFederationIsOffWhileClusteringIsEnabled() throws Exception {
        // Arrange: clustering enabled in the configuration, not started (no clustering plugin is installed). The
        // cluster manager reloads the Jive properties when the property is set; the test waits for that to finish.
        assertEquals(Boolean.FALSE, clusteringNoticeShownOnGet(), "scenario: without clustering, the page must not show the clustering notice");
        JiveGlobals.setProperty(RELOAD_SENTINEL, "true");
        JiveGlobals.setXMLProperty(ClusterManager.CLUSTER_PROPERTY_NAME, "true");
        try {
            Awaitility.await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(10))
                .until(() -> JiveGlobals.getProperty(RELOAD_SENTINEL) == null);

            // Act
            final Object shown = clusteringNoticeShownOnGet();

            // Assert
            assertEquals(Boolean.TRUE, shown, "with FMUC switched on and clustering enabled, the page shows that no room of the service federates");
        } finally {
            JiveGlobals.deleteXMLProperty(ClusterManager.CLUSTER_PROPERTY_NAME);
        }
    }

    private static MUCServiceFederationServlet.TimingForm timings(final Map<String, String> parameters) {
        return MUCServiceFederationServlet.TimingForm.fromRequest(MUCServiceFederationServlet.SERVICE_PREFIX, parameters::get);
    }

    @Test
    @Tag("fmuc-R86")
    public void blankFieldsLeaveTheirSettingsUnset() {
        // Act
        final MUCServiceFederationServlet.TimingForm form = timings(Map.of("service_JOIN_TIMEOUT", "  ", "service_LINK_TIMEOUT", ""));

        // Assert
        assertAll(
            () -> assertEquals(Map.of(), form.getErrors(), "a blank field is not an error: it leaves the setting to the next level"),
            () -> assertEquals(Map.of(), form.toDurations(), "a blank field must set nothing"));
    }

    @Test
    @Tag("fmuc-R86")
    public void durationsAreWholeSecondsWithinTheBounds() {
        // Arrange
        final Map<String, String> parameters = new HashMap<>();
        parameters.put("service_JOIN_TIMEOUT", "1");
        parameters.put("service_RETRY_INITIAL", "0");
        parameters.put("service_RETRY_MAX", "86400");
        parameters.put("service_CONFIRM_DELAY", "86401");
        parameters.put("service_PROBE_INTERVAL", "-5");
        parameters.put("service_PROBE_TIMEOUT", "1.5");
        parameters.put("service_LINK_TIMEOUT", "soon");

        // Act
        final MUCServiceFederationServlet.TimingForm form = timings(parameters);

        // Assert
        assertAll(
            () -> assertNull(form.getErrors().get("JOIN_TIMEOUT"), "one second, the minimum, is accepted"),
            () -> assertNull(form.getErrors().get("RETRY_MAX"), "one day, the maximum, is accepted"),
            () -> assertEquals(MUCServiceFederationServlet.ERROR_DURATION, form.getErrors().get("RETRY_INITIAL"), "zero is refused"),
            () -> assertEquals(MUCServiceFederationServlet.ERROR_DURATION, form.getErrors().get("CONFIRM_DELAY"), "more than a day is refused"),
            () -> assertEquals(MUCServiceFederationServlet.ERROR_DURATION, form.getErrors().get("PROBE_INTERVAL"), "a negative number is refused"),
            () -> assertEquals(MUCServiceFederationServlet.ERROR_DURATION, form.getErrors().get("PROBE_TIMEOUT"), "a fraction of a second is refused"),
            () -> assertEquals(MUCServiceFederationServlet.ERROR_DURATION, form.getErrors().get("LINK_TIMEOUT"), "text is refused"),
            () -> assertEquals(5, form.getErrors().size(), "only the values outside the bounds are refused"));
    }

    @Test
    @Tag("fmuc-R86")
    @Tag("fmuc-R90")
    public void resumptionHoldAcceptsZero() {
        // Act
        final MUCServiceFederationServlet.TimingForm zero = timings(Map.of("service_RESUMPTION_HOLD", "0"));
        final MUCServiceFederationServlet.TimingForm negative = timings(Map.of("service_RESUMPTION_HOLD", "-1"));

        // Assert
        assertAll(
            () -> assertEquals(Map.of(), zero.getErrors(), "a hold of zero, which switches the hold off, must be accepted"),
            () -> assertEquals(Map.of(Timing.RESUMPTION_HOLD, Duration.ZERO), zero.toDurations(), "a hold of zero must be saved as zero"),
            () -> assertEquals(MUCServiceFederationServlet.ERROR_DURATION, negative.getErrors().get("RESUMPTION_HOLD"), "a negative hold is refused"));
    }

    @Test
    @Tag("fmuc-R86")
    public void longestRetryIntervalShorterThanTheFirstIsRefused() {
        // Act
        final MUCServiceFederationServlet.TimingForm form = timings(Map.of("service_RETRY_INITIAL", "60", "service_RETRY_MAX", "30"));

        // Assert
        assertEquals(MUCServiceFederationServlet.ERROR_RETRY, form.getErrors().get("RETRY_MAX"), "the longest retry interval cannot be shorter than the first, when both are set together");
    }

    @Test
    @Tag("fmuc-R86")
    public void serviceRetryIntervalLongerThanTheServerWideLongestIsRefused() throws Exception {
        // Arrange: the first retry interval is set above the server-wide longest, which the form leaves blank.
        final long longer = Timing.RETRY_MAX.getServerWideValue().toSeconds() + 60;
        final FMUCServiceSettings settings = mock(FMUCServiceSettings.class);
        when(settings.getServiceDefaults()).thenReturn(Map.of());
        when(settings.getPeerOverrides()).thenReturn(new java.util.TreeMap<>());
        when(settings.getStrippedPresenceExtensions()).thenReturn("");
        final HttpServletRequest request = postWithToken(Map.of("mucname", "conference", "csrf", "token", "action", "saveService",
            "service_RETRY_INITIAL", String.valueOf(longer)));
        when(request.getRequestDispatcher(anyString())).thenReturn(mock(RequestDispatcher.class));

        // Act
        servletOver(settings).doPost(request, mock(HttpServletResponse.class));

        // Assert
        verify(settings, never().description("a first retry interval longer than the longest in effect must be refused, as the page would otherwise show a longest interval that does not apply")).setServiceDefaults(anyMap());
    }

    @Test
    @Tag("fmuc-R86")
    public void peerRetryIntervalShorterThanTheServicesFirstIsRefused() throws Exception {
        // Arrange: the service sets the first retry interval; the peer form sets only a shorter longest one.
        final FMUCServiceSettings settings = mock(FMUCServiceSettings.class);
        when(settings.getServiceDefaults()).thenReturn(Map.of(Timing.RETRY_INITIAL, Duration.ofSeconds(120)));
        when(settings.getPeerOverrides()).thenReturn(new java.util.TreeMap<>());
        when(settings.getStrippedPresenceExtensions()).thenReturn("");
        final HttpServletRequest request = postWithToken(Map.of("mucname", "conference", "csrf", "token", "action", "savePeer",
            "peerDomain", "conference.south.example", "peer_RETRY_MAX", "90"));
        when(request.getRequestDispatcher(anyString())).thenReturn(mock(RequestDispatcher.class));

        // Act
        servletOver(settings).doPost(request, mock(HttpServletResponse.class));

        // Assert
        verify(settings, never().description("a peer's longest retry interval shorter than the service's first must be refused")).setPeerOverride(anyString(), anyMap(), any());
        verify(settings, never().description("a peer's longest retry interval shorter than the service's first must be refused")).setPeerOverride(anyString(), anyMap());
    }

    @Test
    @Tag("fmuc-R86")
    public void serviceRetryIntervalLongerThanAPeersLongestIsRefused() throws Exception {
        // Arrange: a peer overrides only the longest retry interval; the service form sets a longer first one.
        final FMUCServiceSettings settings = mock(FMUCServiceSettings.class);
        when(settings.getServiceDefaults()).thenReturn(Map.of());
        final java.util.TreeMap<String, Map<Timing, Duration>> peers = new java.util.TreeMap<>();
        peers.put("conference.south.example", Map.of(Timing.RETRY_MAX, Duration.ofSeconds(90)));
        when(settings.getPeerOverrides()).thenReturn(peers);
        when(settings.getStrippedPresenceExtensions()).thenReturn("");
        final HttpServletRequest request = postWithToken(Map.of("mucname", "conference", "csrf", "token", "action", "saveService",
            "service_RETRY_INITIAL", "120", "service_RETRY_MAX", "300"));
        when(request.getRequestDispatcher(anyString())).thenReturn(mock(RequestDispatcher.class));

        // Act
        servletOver(settings).doPost(request, mock(HttpServletResponse.class));

        // Assert
        verify(settings, never().description("a service default that makes a peer's longest retry interval shorter than its first must be refused")).setServiceDefaults(anyMap());
    }

    @Test
    @Tag("fmuc-R86")
    public void acceptedFormGivesItsDurations() {
        // Act
        final MUCServiceFederationServlet.TimingForm form = timings(Map.of("service_PROBE_TIMEOUT", " 120 ", "service_LINK_TIMEOUT", "60"));

        // Assert
        assertEquals(Map.of(Timing.PROBE_TIMEOUT, Duration.ofSeconds(120), Timing.LINK_TIMEOUT, Duration.ofSeconds(60)), form.toDurations(),
            "the values entered must be the durations saved, in seconds");
    }

    @Test
    @Tag("fmuc-R86")
    public void peerFormChecksTheDomainAndNeedsASetting() {
        // Act
        final MUCServiceFederationServlet.PeerForm good = MUCServiceFederationServlet.PeerForm.fromRequest(
            Map.of("peerDomain", " Conference.South.Example ", "peer_PROBE_TIMEOUT", "120")::get);
        final MUCServiceFederationServlet.PeerForm address = MUCServiceFederationServlet.PeerForm.fromRequest(
            Map.of("peerDomain", "room@conference.south.example", "peer_PROBE_TIMEOUT", "120")::get);
        final MUCServiceFederationServlet.PeerForm empty = MUCServiceFederationServlet.PeerForm.fromRequest(
            Map.of("peerDomain", "conference.south.example")::get);

        // Assert
        assertAll(
            () -> assertTrue(good.isValid(), "a domain and one setting are accepted: " + good.getErrors()),
            () -> assertEquals("conference.south.example", good.getDomain(), "the domain is kept in lower case"),
            () -> assertEquals(MUCServiceFederationServlet.ERROR_DOMAIN, address.getErrors().get(MUCServiceFederationServlet.FIELD_PEER_DOMAIN), "an address is not a domain"),
            () -> assertEquals(MUCServiceFederationServlet.ERROR_NO_SETTING, empty.getErrors().get(MUCServiceFederationServlet.FIELD_PEER_DOMAIN), "an override that sets nothing is refused: removing it is the way to clear it"));
    }

    @Test
    @Tag("fmuc-R87")
    public void peerFormAcceptsAKickSettingAloneAndRefusesAnUnknownValue() {
        // Act
        final MUCServiceFederationServlet.PeerForm kicksOnly = MUCServiceFederationServlet.PeerForm.fromRequest(
            Map.of("peerDomain", "conference.south.example", MUCServiceFederationServlet.FIELD_PEER_REMOTE_KICKS, "false")::get);
        final MUCServiceFederationServlet.PeerForm inherited = MUCServiceFederationServlet.PeerForm.fromRequest(
            Map.of("peerDomain", "conference.south.example", MUCServiceFederationServlet.FIELD_PEER_REMOTE_KICKS, "", "peer_PROBE_TIMEOUT", "120")::get);
        final MUCServiceFederationServlet.PeerForm unknown = MUCServiceFederationServlet.PeerForm.fromRequest(
            Map.of("peerDomain", "conference.south.example", MUCServiceFederationServlet.FIELD_PEER_REMOTE_KICKS, "maybe")::get);

        // Assert
        assertAll(
            () -> assertTrue(kicksOnly.isValid(), "a peer may have only a kick setting: " + kicksOnly.getErrors()),
            () -> assertEquals(Boolean.FALSE, kicksOnly.getRemoteKicks(), "the kick setting is read as entered"),
            () -> assertNull(inherited.getRemoteKicks(), "a blank kick setting leaves kicks to the service's default"),
            () -> assertEquals(MUCServiceFederationServlet.ERROR_REMOTE_KICKS, unknown.getErrors().get(MUCServiceFederationServlet.FIELD_PEER_REMOTE_KICKS),
                "a value other than blank, true or false is refused"));
    }

    /**
     * A servlet whose posts carry a valid CSRF token and whose admin events are not written.
     */
    private static HttpServletRequest postWithToken(final Map<String, String> parameters) {
        final HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getCookies()).thenReturn(new javax.servlet.http.Cookie[] {new javax.servlet.http.Cookie("csrf", "token")});
        when(request.getParameter(anyString())).thenAnswer(invocation -> parameters.get(invocation.<String>getArgument(0)));
        when(request.getRequestDispatcher(anyString())).thenReturn(mock(RequestDispatcher.class));
        when(request.getServerName()).thenReturn("localhost");
        return request;
    }

    private static MUCServiceFederationServlet servletOver(final FMUCServiceSettings settings) {
        return new MUCServiceFederationServlet(name -> true, name -> settings) {
            @Override
            protected void logEvent(final HttpServletRequest request, final HttpServletResponse response, final String summary, final String details) {
                // Not written in a unit test.
            }
        };
    }

    @Test
    @Tag("fmuc-R87")
    public void serviceFormSavesWhetherKicksAnnouncedByOtherRoomsAreCarriedOut() throws Exception {
        // Arrange
        final FMUCServiceSettings settings = mock(FMUCServiceSettings.class);
        final HttpServletRequest unticked = postWithToken(Map.of("mucname", "conference", "csrf", "token", "action", "saveService",
            MUCServiceFederationServlet.FIELD_REMOTE_KICKS_SHOWN, "true"));
        final HttpServletRequest ticked = postWithToken(Map.of("mucname", "conference", "csrf", "token", "action", "saveService",
            MUCServiceFederationServlet.FIELD_REMOTE_KICKS_SHOWN, "true", MUCServiceFederationServlet.FIELD_REMOTE_KICKS, "on"));

        // Act
        servletOver(settings).doPost(unticked, mock(HttpServletResponse.class));
        servletOver(settings).doPost(ticked, mock(HttpServletResponse.class));

        // Assert
        verify(settings, times(1).description("an unticked box switches kicks announced by other rooms off for the service")).setServiceRemoteKicks(false);
        verify(settings, times(1).description("a ticked box switches them on")).setServiceRemoteKicks(true);
    }

    @Test
    @Tag("fmuc-R87")
    public void serviceFormWithoutTheKickFieldLeavesTheKickSettingAlone() throws Exception {
        // Arrange: a form posted without the kick field, as by a client written before the field existed.
        final FMUCServiceSettings settings = mock(FMUCServiceSettings.class);
        final HttpServletRequest request = postWithToken(Map.of("mucname", "conference", "csrf", "token", "action", "saveService"));

        // Act
        servletOver(settings).doPost(request, mock(HttpServletResponse.class));

        // Assert
        verify(settings, never().description("a form that does not include the kick field must not switch kicks off")).setServiceRemoteKicks(anyBoolean());
        verify(settings, times(1).description("the rest of the form is still saved")).setServiceDefaults(anyMap());
    }

    @Test
    @Tag("fmuc-R87")
    public void peerFormSavesTheKickSettingWithTheTimings() throws Exception {
        // Arrange
        final FMUCServiceSettings settings = mock(FMUCServiceSettings.class);
        when(settings.getPeerOverrides()).thenReturn(new java.util.TreeMap<>());
        final HttpServletRequest request = postWithToken(Map.of("mucname", "conference", "csrf", "token", "action", "savePeer",
            "peerDomain", "conference.south.example", "peer_PROBE_TIMEOUT", "120", MUCServiceFederationServlet.FIELD_PEER_REMOTE_KICKS, "false"));

        // Act
        servletOver(settings).doPost(request, mock(HttpServletResponse.class));

        // Assert
        verify(settings, times(1).description("the peer's timings and kick setting are saved together"))
            .setPeerOverride("conference.south.example", Map.of(Timing.PROBE_TIMEOUT, Duration.ofSeconds(120)), false);
    }

    @Test
    @Tag("fmuc-R87")
    public void peerFormWithoutTheKickFieldKeepsThePeersKickSetting() throws Exception {
        // Arrange: a form posted without the kick field, as by a client written before the field existed.
        final FMUCServiceSettings settings = mock(FMUCServiceSettings.class);
        when(settings.getPeerOverrides()).thenReturn(new java.util.TreeMap<>());
        final HttpServletRequest request = postWithToken(Map.of("mucname", "conference", "csrf", "token", "action", "savePeer",
            "peerDomain", "conference.south.example", "peer_PROBE_TIMEOUT", "120"));

        // Act
        servletOver(settings).doPost(request, mock(HttpServletResponse.class));

        // Assert
        verify(settings, times(1).description("the timings are saved in the way that keeps the peer's kick setting"))
            .setPeerOverride("conference.south.example", Map.of(Timing.PROBE_TIMEOUT, Duration.ofSeconds(120)));
        verify(settings, never().description("a form without the kick field must not clear the peer's kick setting"))
            .setPeerOverride(anyString(), anyMap(), any());
    }

    @Test
    @Tag("fmuc-R85")
    public void listOfPresenceExtensionsThatCannotBeStoredIsRefused() {
        // Act
        final String error = MUCServiceFederationServlet.validateStrippedPresenceExtensions("http://jabber.org/protocol/muc#user");
        final String accepted = MUCServiceFederationServlet.validateStrippedPresenceExtensions("http://jabber.org/protocol/caps");

        // Assert
        assertAll(
            () -> assertEquals(MUCServiceFederationServlet.ERROR_STRIP, error, "a list naming the room's own elements is refused"),
            () -> assertNull(accepted, "a list of client extensions is accepted"));
    }

    @Test
    @Tag("fmuc-R86")
    public void postWithoutTheCsrfTokenChangesNothing() throws Exception {
        // Arrange
        final FMUCServiceSettings settings = mock(FMUCServiceSettings.class);
        when(settings.getServiceDefaults()).thenReturn(Map.of());
        when(settings.getPeerOverrides()).thenReturn(new java.util.TreeMap<>());
        when(settings.getStrippedPresenceExtensions()).thenReturn("");
        final MUCServiceFederationServlet servlet = new MUCServiceFederationServlet(name -> true, name -> settings);
        final HttpServletRequest request = mock(HttpServletRequest.class);
        final HttpServletResponse response = mock(HttpServletResponse.class);
        when(request.getParameter("mucname")).thenReturn("conference");
        when(request.getParameter("action")).thenReturn("removePeer");
        when(request.getParameter("peerDomain")).thenReturn("conference.south.example");
        when(request.getParameter("csrf")).thenReturn("forged");
        when(request.getRequestDispatcher(anyString())).thenReturn(mock(RequestDispatcher.class));

        // Act
        servlet.doPost(request, response);

        // Assert
        verify(settings, never().description("nothing may be removed without the page's CSRF token")).removePeerOverride(anyString());
        verify(settings, never().description("nothing may be saved without the page's CSRF token")).setServiceDefaults(anyMap());
        verify(request, times(1).description("the page is shown again, with the CSRF error")).setAttribute(eq("errors"), eq(Map.of("csrf", "global.csrf.failed")));
        verify(response, never().description("a refused post is not redirected as if it succeeded")).sendRedirect(any());
    }

    @Test
    @Tag("fmuc-R86")
    public void summaryNamesTheOverriddenTimingsInTheOrderOfTheSettings() {
        // Arrange: given out of order, with a value in seconds, one in whole minutes and one in whole hours.
        final Map<Timing, Duration> overrides = new java.util.EnumMap<>(Timing.class);
        overrides.put(Timing.RETRY_MAX, Duration.ofMinutes(5));
        overrides.put(Timing.PROBE_TIMEOUT, Duration.ofSeconds(60));
        overrides.put(Timing.LINK_TIMEOUT, Duration.ofHours(2));
        overrides.put(Timing.JOIN_TIMEOUT, Duration.ofSeconds(90));

        // Act
        final String summary = MUCServiceFederationServlet.PeerRow.summarise(overrides);

        // Assert
        assertEquals("join timeout 90 s, retry max 5 min, probe timeout 60 s, link timeout 2 h", summary);
    }

    @Test
    @Tag("fmuc-R86")
    public void summaryOfAPeerWithoutTimingOverridesSaysDefaults() {
        assertEquals("defaults", MUCServiceFederationServlet.PeerRow.summarise(Map.of()));
    }

    @Test
    @Tag("fmuc-R86")
    public void summaryKeepsValuesThatAreNotWholeUnitsInSeconds() {
        // 119 s is below two minutes, 3,601 s is not a whole number of minutes.
        assertEquals("probe timeout 119 s, link timeout 3601 s",
            MUCServiceFederationServlet.PeerRow.summarise(Map.of(Timing.PROBE_TIMEOUT, Duration.ofSeconds(119), Timing.LINK_TIMEOUT, Duration.ofSeconds(3601))));
    }
}
