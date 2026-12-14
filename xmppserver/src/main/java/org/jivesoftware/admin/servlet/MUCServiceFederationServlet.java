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
import org.jivesoftware.openfire.muc.spi.FMUCServiceCoordinator;
import org.jivesoftware.openfire.muc.spi.FMUCServiceSettings;
import org.jivesoftware.openfire.muc.spi.FMUCServiceSettings.Timing;
import org.jivesoftware.util.CookieUtils;
import org.jivesoftware.util.LocaleUtils;
import org.jivesoftware.util.StringUtils;
import org.jivesoftware.util.WebManager;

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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The FMUC settings page of a group chat service (federated MUC, XEP-0289): the service's defaults for the timing
 * settings of FMUC, its overrides of them for each peer server, and the presence extensions its rooms leave out of what
 * they relay. A setting left blank takes its value from the next level: a peer's override from the service's default,
 * and the service's default from the server-wide system property.
 *
 * Durations are whole numbers of seconds, from one second to one day, the bounds within which FMUC keeps every
 * setting. A peer is named by its domain: an override for a server's domain applies to its group chat services too.
 *
 * @author Matthew Vivian
 * @see FMUCServiceSettings
 */
@WebServlet(value = "/muc-service-federation.jsp")
public class MUCServiceFederationServlet extends HttpServlet
{
    private static final String PAGE = "muc-service-federation.jsp";
    private static final String VIEW = "muc-service-federation-page.jsp";
    private static final String SUMMARY_PAGE = "muc-service-summary.jsp";

    private static final String PARAM_CSRF = "csrf";
    private static final String PARAM_ACTION = "action";
    private static final String PARAM_SERVICE = "mucname";
    private static final String PARAM_EDIT = "peer";
    static final String FIELD_PEER_DOMAIN = "peerDomain";
    static final String FIELD_STRIP = "strip";
    static final String FIELD_REMOTE_KICKS = "remoteKicks";
    /** Sent with the kick checkbox, so that a form without it (whose unticked box would be absent) changes nothing. */
    static final String FIELD_REMOTE_KICKS_SHOWN = "remoteKicksShown";
    static final String FIELD_PEER_REMOTE_KICKS = "peer_REMOTE_KICKS";
    private static final String ACTION_SAVE_SERVICE = "saveService";
    private static final String ACTION_SAVE_PEER = "savePeer";
    private static final String ACTION_REMOVE_PEER = "removePeer";

    static final String SERVICE_PREFIX = "service_";
    static final String PEER_PREFIX = "peer_";
    private static final String SUMMARY_PREFIX = "muc.service.federation.summary.";

    private static final String ERROR_CSRF = "global.csrf.failed";
    static final String ERROR_DURATION = "muc.service.federation.error.duration";
    static final String ERROR_RETRY = "muc.service.federation.error.retry";
    static final String ERROR_RETRY_PEER = "muc.service.federation.error.retry-peer";
    static final String ERROR_DOMAIN = "muc.service.federation.error.domain";
    static final String ERROR_NO_SETTING = "muc.service.federation.error.no-setting";
    static final String ERROR_TOO_MANY_PEERS = "muc.service.federation.error.too-many-peers";
    static final String ERROR_STRIP = "muc.service.federation.error.strip";
    static final String ERROR_REMOTE_KICKS = "muc.service.federation.error.remote-kicks";

    private final Predicate<String> serviceExists;
    private final Function<String, FMUCServiceSettings> settingsOf;

    public MUCServiceFederationServlet()
    {
        this(name -> XMPPServer.getInstance().getMultiUserChatManager().isServiceRegistered(name), FMUCServiceSettings::of);
    }

    /**
     * Constructs a servlet with its collaborators supplied. Exposed for test use only.
     */
    @VisibleForTesting
    MUCServiceFederationServlet(@Nonnull final Predicate<String> serviceExists, @Nonnull final Function<String, FMUCServiceSettings> settingsOf)
    {
        this.serviceExists = serviceExists;
        this.settingsOf = settingsOf;
    }

    @Override
    protected void doGet(final HttpServletRequest request, final HttpServletResponse response) throws ServletException, IOException
    {
        final String service = request.getParameter(PARAM_SERVICE);
        if (service == null || !serviceExists.test(service)) {
            response.sendRedirect(SUMMARY_PAGE);
            return;
        }
        final FMUCServiceSettings settings = settingsOf.apply(service);
        final PeerForm peer = PeerForm.forEditing(request.getParameter(PARAM_EDIT), settings);
        render(request, response, service, settings, TimingForm.of(settings.getServiceDefaults()), settings.getStrippedPresenceExtensions(), peer, Map.of());
    }

    @Override
    protected void doPost(final HttpServletRequest request, final HttpServletResponse response) throws ServletException, IOException
    {
        final String service = request.getParameter(PARAM_SERVICE);
        if (service == null || !serviceExists.test(service)) {
            response.sendRedirect(SUMMARY_PAGE);
            return;
        }
        final FMUCServiceSettings settings = settingsOf.apply(service);
        final Cookie csrfCookie = CookieUtils.getCookie(request, PARAM_CSRF);
        final String csrfParam = request.getParameter(PARAM_CSRF);
        if (csrfCookie == null || csrfParam == null || !csrfCookie.getValue().equals(csrfParam)) {
            render(request, response, service, settings, TimingForm.of(settings.getServiceDefaults()), settings.getStrippedPresenceExtensions(),
                PeerForm.forEditing(null, settings), Map.of(PARAM_CSRF, ERROR_CSRF));
            return;
        }

        final String back = PAGE + "?" + PARAM_SERVICE + "=" + URLEncoder.encode(service, StandardCharsets.UTF_8);
        final String action = request.getParameter(PARAM_ACTION);
        if (ACTION_SAVE_SERVICE.equals(action)) {
            final TimingForm form = TimingForm.fromRequest(SERVICE_PREFIX, request::getParameter);
            if (form.getErrors().isEmpty()) {
                // The retry intervals in effect, for the service and for each peer that overrides one of them, must stay
                // in order: a longest interval shorter than the first would be raised to it, and differ from the page.
                final Map<Timing, Duration> proposed = form.toDurations();
                if (isRetryOutOfOrder(proposed, Map.of())) {
                    form.errors.put(Timing.RETRY_MAX.name(), ERROR_RETRY);
                } else if (settings.getPeerOverrides().values().stream().anyMatch(peer -> isRetryOutOfOrder(peer, proposed))) {
                    form.errors.put(Timing.RETRY_MAX.name(), ERROR_RETRY_PEER);
                }
            }
            final String strip = request.getParameter(FIELD_STRIP) == null ? "" : request.getParameter(FIELD_STRIP).trim();
            final String stripError = validateStrippedPresenceExtensions(strip);
            if (!form.getErrors().isEmpty() || stripError != null) {
                render(request, response, service, settings, form, strip, PeerForm.forEditing(null, settings),
                    stripError == null ? Map.of() : Map.of(FIELD_STRIP, stripError));
                return;
            }
            // A checkbox is absent from the request when it is not ticked, so it is read only from a form that shows it.
            final boolean kicksShown = request.getParameter(FIELD_REMOTE_KICKS_SHOWN) != null;
            final boolean remoteKicks = kicksShown ? request.getParameter(FIELD_REMOTE_KICKS) != null : settings.getServiceRemoteKicks();
            settings.setServiceDefaults(form.toDurations());
            settings.setStrippedPresenceExtensions(strip);
            if (kicksShown) {
                settings.setServiceRemoteKicks(remoteKicks);
            }
            logEvent(request, response, "Updated the FMUC settings of group chat service " + service,
                "Timing defaults: " + describe(form.toDurations()) + "\nPresence extensions left out: " + (strip.isEmpty() ? "none" : strip)
                    + "\nKicks announced by federated rooms carried out: " + remoteKicks);
            response.sendRedirect(back + "&saved=service");
        } else if (ACTION_SAVE_PEER.equals(action)) {
            final PeerForm form = PeerForm.fromRequest(request::getParameter);
            if (form.isValid() && !settings.getPeerOverrides().containsKey(form.getDomain())
                && settings.getPeerOverrides().size() >= FMUCServiceSettings.MAX_PEERS) {
                form.errors.put(FIELD_PEER_DOMAIN, ERROR_TOO_MANY_PEERS);
            }
            if (!form.isValid()) {
                render(request, response, service, settings, TimingForm.of(settings.getServiceDefaults()), settings.getStrippedPresenceExtensions(), form, Map.of());
                return;
            }
            if (form.hasRemoteKicksField()) {
                settings.setPeerOverride(form.getDomain(), form.timings.toDurations(), form.getRemoteKicks());
            } else {
                // A form without the kick field (from a client written before it existed) keeps the peer's kick setting.
                settings.setPeerOverride(form.getDomain(), form.timings.toDurations());
            }
            logEvent(request, response, "Updated the FMUC settings of group chat service " + service + " for peer " + form.getDomain(),
                "Overrides: " + describe(form.timings.toDurations())
                    + "\nKicks announced by its rooms carried out: " + (form.getRemoteKicks() == null ? "service setting" : form.getRemoteKicks()));
            response.sendRedirect(back + "&saved=peer");
        } else if (ACTION_REMOVE_PEER.equals(action)) {
            final String domain = FMUCServiceSettings.normalisePeerDomain(request.getParameter(FIELD_PEER_DOMAIN));
            if (domain == null || !settings.getPeerOverrides().containsKey(domain)) {
                response.sendRedirect(back);
                return;
            }
            settings.removePeerOverride(domain);
            logEvent(request, response, "Removed the FMUC settings of group chat service " + service + " for peer " + domain, "");
            response.sendRedirect(back + "&removed=true");
        } else {
            response.sendRedirect(back);
        }
    }

    /**
     * Records an admin event: a security audit entry under the name of the administrator making the request.
     */
    protected void logEvent(@Nonnull final HttpServletRequest request, @Nonnull final HttpServletResponse response, @Nonnull final String summary, @Nonnull final String details)
    {
        final WebManager webManager = new WebManager();
        webManager.init(request, response, request.getSession(), request.getServletContext());
        webManager.logEvent(summary, details);
    }

    private void render(@Nonnull final HttpServletRequest request, @Nonnull final HttpServletResponse response, @Nonnull final String service,
                        @Nonnull final FMUCServiceSettings settings, @Nonnull final TimingForm serviceForm, @Nonnull final String strip,
                        @Nonnull final PeerForm peerForm, @Nonnull final Map<String, String> errors) throws ServletException, IOException
    {
        final String csrf = StringUtils.randomString(16);
        CookieUtils.setCookie(request, response, PARAM_CSRF, csrf, -1);
        request.setAttribute("csrf", csrf);
        request.setAttribute("errors", errors);
        request.setAttribute("mucname", service);
        request.setAttribute("mucnameEncoded", URLEncoder.encode(service, StandardCharsets.UTF_8));
        request.setAttribute("fmucEnabled", FMUCServiceCoordinator.FMUC_ENABLED.getValue());
        // R81: with FMUC on, the page says that clustering keeps every room of the service from federating.
        request.setAttribute("clusteringKeepsFmucOff", FMUCServiceCoordinator.FMUC_ENABLED.getValue() && FMUCServiceCoordinator.isClusteringConfiguredOrStarted());
        request.setAttribute("timings", TimingRow.all(settings.getServiceDefaults()));
        request.setAttribute("serviceForm", serviceForm);
        request.setAttribute("strip", strip);
        request.setAttribute("serviceRemoteKicks", settings.getServiceRemoteKicks());
        request.setAttribute("peerForm", peerForm);
        request.setAttribute("peers", PeerRow.all(settings.getPeerOverrides(), settings.getPeerRemoteKicks()));
        request.setAttribute("minSeconds", FMUCServiceSettings.MIN_SECONDS);
        request.setAttribute("maxSeconds", FMUCServiceSettings.MAX_SECONDS);
        request.setAttribute("maxPeers", FMUCServiceSettings.MAX_PEERS);
        request.setAttribute("maxDomainLength", FMUCServiceSettings.MAX_PEER_DOMAIN_LENGTH);
        request.getRequestDispatcher(VIEW).forward(request, response);
    }

    /**
     * Returns the key of the message that says why a list of presence extensions cannot be stored, or null when it can.
     *
     * @param list the list, as entered.
     * @return the key of the error, or null.
     */
    @Nullable
    static String validateStrippedPresenceExtensions(@Nonnull final String list)
    {
        return FMUCServiceSettings.isValidStrippedPresenceExtensions(list) ? null : ERROR_STRIP;
    }

    /**
     * Returns whether the longest retry interval in effect would be shorter than the first, each read from the given
     * settings, else from the settings they override, else from the server-wide value.
     *
     * @param settings the settings to check, such as a peer's overrides or a service's defaults.
     * @param overridden the settings that apply where the first set none, such as the service's defaults.
     * @return true when the two intervals are out of order.
     */
    static boolean isRetryOutOfOrder(@Nonnull final Map<Timing, Duration> settings, @Nonnull final Map<Timing, Duration> overridden)
    {
        final Duration initial = settings.getOrDefault(Timing.RETRY_INITIAL, overridden.getOrDefault(Timing.RETRY_INITIAL, Timing.RETRY_INITIAL.getServerWideValue()));
        final Duration max = settings.getOrDefault(Timing.RETRY_MAX, overridden.getOrDefault(Timing.RETRY_MAX, Timing.RETRY_MAX.getServerWideValue()));
        return max.compareTo(initial) < 0;
    }

    @Nonnull
    private static String describe(@Nonnull final Map<Timing, Duration> durations)
    {
        if (durations.isEmpty()) {
            return "none";
        }
        final List<String> parts = new ArrayList<>();
        durations.forEach((timing, duration) -> parts.add(timing.getKey() + " = " + duration.toSeconds() + " seconds"));
        return String.join(", ", parts);
    }

    /**
     * One timing setting as the page lists it, with JavaBean getters for the page.
     */
    public static final class TimingRow
    {
        private final Timing timing;
        private final Duration serviceDefault;

        private TimingRow(@Nonnull final Timing timing, @Nullable final Duration serviceDefault)
        {
            this.timing = timing;
            this.serviceDefault = serviceDefault;
        }

        @Nonnull
        static List<TimingRow> all(@Nonnull final Map<Timing, Duration> serviceDefaults)
        {
            final List<TimingRow> rows = new ArrayList<>();
            for (final Timing timing : Timing.values()) {
                rows.add(new TimingRow(timing, serviceDefaults.get(timing)));
            }
            return List.copyOf(rows);
        }

        /**
         * @return the name of the setting's constant, used in field names and message keys.
         */
        @Nonnull
        public String getName() { return timing.name(); }

        /**
         * @return the name of the setting's system property, without the prefix that all of them share.
         */
        @Nonnull
        public String getKey() { return timing.getKey(); }

        /**
         * @return the shortest duration that the setting can be given, in seconds.
         */
        public long getMinSeconds() { return timing.getMinSeconds(); }

        /**
         * @return the server-wide value, in seconds.
         */
        public long getServerWideSeconds() { return timing.getServerWideValue().toSeconds(); }

        /**
         * @return the value in effect for a peer without an override, in seconds: the service's default, or the
         * server-wide value.
         */
        public long getServiceSeconds() { return serviceDefault != null ? serviceDefault.toSeconds() : getServerWideSeconds(); }
    }

    /**
     * The overrides for one peer, as the page lists them, with JavaBean getters for the page.
     */
    public static final class PeerRow
    {
        private final String domain;
        private final Map<String, String> values;
        private final String summary;
        private final String remoteKicks;

        private PeerRow(@Nonnull final String domain, @Nonnull final Map<String, String> values, @Nonnull final String summary, @Nullable final Boolean remoteKicks)
        {
            this.domain = domain;
            this.values = values;
            this.summary = summary;
            this.remoteKicks = remoteKicks == null ? "" : remoteKicks.toString();
        }

        @Nonnull
        static List<PeerRow> all(@Nonnull final Map<String, Map<Timing, Duration>> overrides, @Nonnull final Map<String, Boolean> remoteKicks)
        {
            final List<PeerRow> rows = new ArrayList<>();
            overrides.forEach((domain, durations) -> {
                final Map<String, String> values = new LinkedHashMap<>();
                durations.forEach((timing, duration) -> values.put(timing.name(), String.valueOf(duration.toSeconds())));
                rows.add(new PeerRow(domain, Collections.unmodifiableMap(values), summarise(durations), remoteKicks.get(domain)));
            });
            return List.copyOf(rows);
        }

        /**
         * Describes the timings that a peer overrides in a short line, in the order of the settings, such as
         * "probe timeout 60 s, retry max 5 min", or says that the peer has none.
         *
         * @param durations the peer's overrides.
         * @return the line, in the language of the admin console.
         */
        @Nonnull
        static String summarise(@Nonnull final Map<Timing, Duration> durations)
        {
            final List<String> parts = new ArrayList<>();
            for (final Timing timing : Timing.values()) {
                final Duration duration = durations.get(timing);
                if (duration != null) {
                    parts.add(LocaleUtils.getLocalizedString(SUMMARY_PREFIX + timing.name(), List.of(shortDuration(duration.toSeconds()))));
                }
            }
            return parts.isEmpty() ? LocaleUtils.getLocalizedString(SUMMARY_PREFIX + "defaults") : String.join(", ", parts);
        }

        /**
         * Writes a number of seconds in the largest unit that holds it exactly, using minutes from two minutes and hours
         * from two hours, so that a value in seconds up to a hundred and twenty stays as entered.
         */
        @Nonnull
        private static String shortDuration(final long seconds)
        {
            if (seconds >= 7200 && seconds % 3600 == 0) {
                return LocaleUtils.getLocalizedString(SUMMARY_PREFIX + "hours", List.of(String.valueOf(seconds / 3600)));
            }
            if (seconds >= 120 && seconds % 60 == 0) {
                return LocaleUtils.getLocalizedString(SUMMARY_PREFIX + "minutes", List.of(String.valueOf(seconds / 60)));
            }
            return LocaleUtils.getLocalizedString(SUMMARY_PREFIX + "seconds", List.of(String.valueOf(seconds)));
        }

        /**
         * @return a short line naming the timings that the peer overrides, or saying that it has none.
         */
        @Nonnull
        public String getSummary() { return summary; }

        /**
         * @return whether kicks announced by the peer's rooms are carried out: "true", "false", or empty for the
         * service's setting.
         */
        @Nonnull
        public String getRemoteKicks() { return remoteKicks; }

        /**
         * @return the domain of the peer, as stored (which the page escapes).
         */
        @Nonnull
        public String getDomain() { return domain; }

        /**
         * @return the overrides in seconds, by the name of the setting's constant; a setting without one is absent.
         */
        @Nonnull
        public Map<String, String> getValues() { return values; }
    }

    /**
     * The fields of the timing settings, for a service's defaults or a peer's overrides: the values to show, and when
     * submitted, their validation. A blank field sets nothing; a value is a whole number of seconds from the setting's
     * minimum ({@link Timing#getMinSeconds()}) to {@link FMUCServiceSettings#MAX_SECONDS}.
     */
    public static final class TimingForm
    {
        private final Map<String, String> values = new LinkedHashMap<>();
        private final Map<String, String> errors = new LinkedHashMap<>();

        private TimingForm() {}

        /**
         * @param durations the settings to show.
         * @return a form showing them.
         */
        @Nonnull
        static TimingForm of(@Nonnull final Map<Timing, Duration> durations)
        {
            final TimingForm form = new TimingForm();
            for (final Timing timing : Timing.values()) {
                final Duration duration = durations.get(timing);
                form.values.put(timing.name(), duration == null ? "" : String.valueOf(duration.toSeconds()));
            }
            return form;
        }

        /**
         * Reads and validates the timing fields of a submitted form, kept as entered so that a form with errors can be
         * shown again.
         *
         * @param prefix the start of the name of each field, before the name of the setting's constant.
         * @param parameters looks up a request parameter by name.
         * @return the form, with any errors keyed by the name of the setting's constant.
         */
        @Nonnull
        static TimingForm fromRequest(@Nonnull final String prefix, @Nonnull final Function<String, String> parameters)
        {
            final TimingForm form = new TimingForm();
            for (final Timing timing : Timing.values()) {
                final String value = parameters.apply(prefix + timing.name());
                final String trimmed = value == null ? "" : value.trim();
                form.values.put(timing.name(), trimmed);
                if (!trimmed.isEmpty() && seconds(timing, trimmed) == null) {
                    form.errors.put(timing.name(), ERROR_DURATION);
                }
            }
            final Long initial = seconds(Timing.RETRY_INITIAL, form.values.get(Timing.RETRY_INITIAL.name()));
            final Long max = seconds(Timing.RETRY_MAX, form.values.get(Timing.RETRY_MAX.name()));
            if (initial != null && max != null && max < initial) {
                form.errors.put(Timing.RETRY_MAX.name(), ERROR_RETRY);
            }
            return form;
        }

        @Nullable
        private static Long seconds(@Nonnull final Timing timing, @Nonnull final String value)
        {
            if (!value.matches("[0-9]{1,9}")) {
                return null;
            }
            final long seconds = Long.parseLong(value);
            return seconds < timing.getMinSeconds() || seconds > FMUCServiceSettings.MAX_SECONDS ? null : seconds;
        }

        /**
         * @return the settings that the form sets; only valid once the form has no errors.
         */
        @Nonnull
        Map<Timing, Duration> toDurations()
        {
            final EnumMap<Timing, Duration> durations = new EnumMap<>(Timing.class);
            for (final Timing timing : Timing.values()) {
                final Long seconds = seconds(timing, values.get(timing.name()));
                if (seconds != null) {
                    durations.put(timing, Duration.ofSeconds(seconds));
                }
            }
            return durations;
        }

        /**
         * @return the values as entered or stored, by the name of the setting's constant.
         */
        @Nonnull
        public Map<String, String> getValues() { return values; }

        /**
         * @return the errors, by the name of the setting's constant, each value the key of a message to show.
         */
        @Nonnull
        public Map<String, String> getErrors() { return errors; }
    }

    /**
     * The form that adds or changes the overrides for one peer.
     */
    public static final class PeerForm
    {
        private final String domain;
        private final TimingForm timings;
        private final String remoteKicks;
        private final boolean remoteKicksField;
        private final Map<String, String> errors = new LinkedHashMap<>();

        private PeerForm(@Nonnull final String domain, @Nonnull final TimingForm timings, @Nonnull final String remoteKicks)
        {
            this(domain, timings, remoteKicks, true);
        }

        private PeerForm(@Nonnull final String domain, @Nonnull final TimingForm timings, @Nonnull final String remoteKicks, final boolean remoteKicksField)
        {
            this.domain = domain;
            this.timings = timings;
            this.remoteKicks = remoteKicks;
            this.remoteKicksField = remoteKicksField;
        }

        /**
         * @param peer the domain of a peer whose overrides are to be changed, or null for a new peer.
         * @param settings the settings of the service.
         * @return a form showing the peer's overrides, or an empty form when the peer has none.
         */
        @Nonnull
        static PeerForm forEditing(@Nullable final String peer, @Nonnull final FMUCServiceSettings settings)
        {
            final String domain = FMUCServiceSettings.normalisePeerDomain(peer);
            final Map<Timing, Duration> overrides = domain == null ? null : settings.getPeerOverrides().get(domain);
            if (overrides == null) {
                return new PeerForm("", TimingForm.of(Map.of()), "");
            }
            final Boolean remoteKicks = settings.getPeerRemoteKicks().get(domain);
            return new PeerForm(domain, TimingForm.of(overrides), remoteKicks == null ? "" : remoteKicks.toString());
        }

        /**
         * Reads and validates a submitted form: a peer domain that overrides can be kept for, and at least one setting
         * (a timing, or whether kicks announced by the peer's rooms are carried out).
         *
         * @param parameters looks up a request parameter by name.
         * @return the form, with any errors.
         */
        @Nonnull
        static PeerForm fromRequest(@Nonnull final Function<String, String> parameters)
        {
            final String entered = parameters.apply(FIELD_PEER_DOMAIN);
            final String domain = FMUCServiceSettings.normalisePeerDomain(entered);
            final String kicksEntered = parameters.apply(FIELD_PEER_REMOTE_KICKS);
            final String kicks = kicksEntered == null ? "" : kicksEntered.trim();
            final PeerForm form = new PeerForm(domain != null ? domain : entered == null ? "" : entered.trim(), TimingForm.fromRequest(PEER_PREFIX, parameters), kicks, kicksEntered != null);
            if (!kicks.isEmpty() && !"true".equals(kicks) && !"false".equals(kicks)) {
                form.errors.put(FIELD_PEER_REMOTE_KICKS, ERROR_REMOTE_KICKS);
            }
            if (domain == null) {
                form.errors.put(FIELD_PEER_DOMAIN, ERROR_DOMAIN);
            } else if (form.timings.getErrors().isEmpty() && form.timings.toDurations().isEmpty() && form.getRemoteKicks() == null && kicks.isEmpty()) {
                form.errors.put(FIELD_PEER_DOMAIN, ERROR_NO_SETTING);
            }
            return form;
        }

        /**
         * @return whether the form can be saved.
         */
        public boolean isValid() { return errors.isEmpty() && timings.getErrors().isEmpty(); }

        /**
         * @return the domain of the peer, as entered (lower case once valid).
         */
        @Nonnull
        public String getDomain() { return domain; }

        /**
         * @return whether kicks announced by the peer's rooms are carried out, or null for the service's setting.
         */
        @Nullable
        public Boolean getRemoteKicks() { return "true".equals(remoteKicks) ? Boolean.TRUE : "false".equals(remoteKicks) ? Boolean.FALSE : null; }

        /**
         * @return whether the submitted form included the kick field; a form without it keeps the peer's kick setting.
         */
        public boolean hasRemoteKicksField() { return remoteKicksField; }

        /**
         * @return the kick setting as entered or stored: "true", "false", or empty for the service's setting.
         */
        @Nonnull
        public String getRemoteKicksValue() { return remoteKicks; }

        /**
         * @return the timing fields of the form.
         */
        @Nonnull
        public TimingForm getTimings() { return timings; }

        /**
         * @return the errors of the form other than those of its timing fields, keyed by field name.
         */
        @Nonnull
        public Map<String, String> getErrors() { return errors; }
    }
}
