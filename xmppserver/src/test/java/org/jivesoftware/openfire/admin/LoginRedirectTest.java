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

package org.jivesoftware.openfire.admin;

import org.eclipse.jetty.util.URIUtil;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies where the admin console's login pages ({@code login.jsp} and {@code loginToken.jsp}) redirect to after a
 * successful login, given the {@code url} request parameter.
 *
 * <p>The pages are tested through their precompiled classes, so this test needs the JSPs to have been compiled by
 * the Maven build. Each case checks the {@code Location} that Jetty would send, which is the page's redirect target
 * after Jetty's own normalisation in {@code sendRedirect}.</p>
 *
 * @author Dan Caseley
 */
public class LoginRedirectTest
{
    private static final List<Arguments> PAGES = List.of(
        Arguments.of("login.jsp", (UnaryOperator<String>) login_jsp::go),
        Arguments.of("loginToken.jsp", (UnaryOperator<String>) loginToken_jsp::go)
    );

    /**
     * The {@code Location} that Jetty sends for the page's redirect target.
     */
    private static String location(final UnaryOperator<String> go, final String url)
    {
        return URIUtil.normalizePathQuery(go.apply(url));
    }

    /**
     * Combines every page with every case, as arguments of the form (page name, go function, case values...).
     */
    private static Stream<Arguments> casesFor(final Object[]... cases)
    {
        return PAGES.stream().flatMap(page -> Stream.of(cases)
            .map(c -> Arguments.of(Stream.concat(Stream.of(page.get()), Stream.of(c)).toArray())));
    }

    static Stream<Arguments> localTargets()
    {
        return casesFor(
            new Object[] {"/index.jsp", "/index.jsp"},
            new Object[] {"/user-summary.jsp?start=0#top", "/user-summary.jsp?start=0#top"},
            new Object[] {"http://evil.example/user-summary.jsp?a=b#c", "/user-summary.jsp?a=b#c"}
        );
    }

    static Stream<Arguments> offHostTargets()
    {
        return casesFor(
            new Object[] {"//evil.example/x"},
            new Object[] {"/\\evil.example/x"},
            new Object[] {"/.//evil.example/x"},
            new Object[] {"/a/..//evil.example/x"},
            new Object[] {"/x/../\\evil.example"},
            new Object[] {"/\t/evil.example/x"},
            new Object[] {"/.."},
            new Object[] {"http://host/.//evil.example/x"}
        );
    }

    @ParameterizedTest(name = "{0}: {2}")
    @MethodSource("localTargets")
    public void redirectsToThePathOfTheRequestedTarget(final String page, final UnaryOperator<String> go, final String url, final String expected)
    {
        assertEquals(expected, location(go, url), page + " should redirect '" + url + "' to its path, query and fragment on this host");
    }

    @ParameterizedTest(name = "{0}: {2}")
    @MethodSource("offHostTargets")
    public void redirectsToIndexWhenTheTargetWouldLeaveThisHost(final String page, final UnaryOperator<String> go, final String url)
    {
        assertEquals("index.jsp", location(go, url), page + " should redirect '" + url.replace("\t", "<TAB>") + "' to index.jsp, as the browser would resolve it to another host");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("pages")
    public void redirectsToIndexWhenNoTargetIsGiven(final String page, final UnaryOperator<String> go)
    {
        assertEquals("index.jsp", location(go, null), page + " should redirect to index.jsp when no url parameter is given");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("pages")
    public void keepsAPathWithLeadingWhitespaceOnThisHost(final String page, final UnaryOperator<String> go)
    {
        // Stripping the space would leave "/.//evil.example/x", which Jetty would normalise to "//evil.example/x".
        final String location = location(go, "/ .//evil.example/x");
        assertTrue(location.startsWith("/"), page + " should redirect '/ .//evil.example/x' to a path on this host, but redirected to '" + location + "'");
        assertFalse(location.startsWith("//"), page + " should not redirect '/ .//evil.example/x' to another host, but redirected to '" + location + "'");
    }

    static Stream<Arguments> pages()
    {
        return PAGES.stream();
    }
}
