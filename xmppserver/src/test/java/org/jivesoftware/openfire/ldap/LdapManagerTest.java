/*
 * Copyright (C) 2019-2026 Ignite Realtime Foundation. All rights reserved.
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
package  org.jivesoftware.openfire.ldap;

import org.junit.jupiter.api.Test;

import javax.naming.NamingEnumeration;
import javax.naming.directory.BasicAttributes;
import javax.naming.directory.SearchControls;
import javax.naming.directory.SearchResult;
import javax.naming.ldap.LdapContext;
import javax.naming.ldap.LdapName;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Unit tests that verify the functionality of {@link LdapManager}.
 *
 * @author Guus der Kinderen, guus.der.kinderen@gmail.com
 */
public class LdapManagerTest
{
    /**
     * Test if {@link LdapManager#getProviderURL(LdapName)} generates a URL using basic attributes (happy-flow test).
     */
    @Test
    public void testGetProviderURL() throws Exception
    {
        // Setup fixture.
        final Map<String, String> properties = new HashMap<>();
        properties.put("ldap.host", "localhost");
        properties.put("ldap.port", "389");
        final LdapManager manager = new LdapManager( properties );
        final LdapName name = new LdapName("ou=people,dc=example,dc=org");

        // Execute system under test.
        final String result = manager.getProviderURL( name );

        // Verify result.
        assertEquals("ldaps://localhost:389/ou=people,dc=example,dc=org", result);
    }

    /**
     * Test if {@link LdapManager#getProviderURL(LdapName)} generates a whitespace-separated value of URLs when
     * more than one connect-host is being provided.
     */
    @Test
    public void testGetProviderURLTwoHosts() throws Exception
    {
        // Setup fixture.
        final Map<String, String> properties = new HashMap<>();
        properties.put("ldap.host", "localhost example.org");
        properties.put("ldap.port", "389");
        final LdapManager manager = new LdapManager( properties );
        final LdapName name = new LdapName("ou=people,dc=example,dc=org");

        // Execute system under test.
        final String result = manager.getProviderURL( name );

        // Verify result.
        assertEquals("ldaps://localhost:389/ou=people,dc=example,dc=org ldaps://example.org:389/ou=people,dc=example,dc=org", result);
    }

    /**
     * Test if {@link LdapManager#getProviderURL(LdapName)} escapes whitespace characters in the baseDN value.
     */
    @Test
    public void testGetProviderURLWithSpaces() throws Exception
    {
        // Setup fixture.
        final Map<String, String> properties = new HashMap<>();
        properties.put("ldap.host", "localhost");
        properties.put("ldap.port", "389");
        properties.put("ldap.sslEnabled", "false");
        final LdapManager manager = new LdapManager( properties );
        final LdapName name = new LdapName("ou=people,dc=example with spaces,dc=org");

        // Execute system under test.
        final String result = manager.getProviderURL( name );

        // Verify result.
        assertEquals("ldap://localhost:389/ou=people,dc=example%20with%20spaces,dc=org", result);
    }

    /**
     * Tests if {@link LdapManager#splitFilter(String)} returns a single-valued result if the provided input cannot
     * be parsed as a ldap-filter string.
     */
    @Test
    public void testSplitFilterSimpleSingleValue() throws Exception
    {
        // Setup fixture.
        final String input = "test";

        // Execute system under test.
        final List<String> result = LdapManager.splitFilter( input );

        // Verify result.
        assertNotNull( result );
        assertEquals( 1, result.size() );
        assertTrue( result.contains( input ) );
    }

    /**
     * Tests if {@link LdapManager#splitFilter(String)} returns a single-valued result if the provided input is in LDAP
     * Filter string format that contains one part.
     */
    @Test
    public void testSplitFilterSingleValueInFilterFormat() throws Exception
    {
        // Setup fixture.
        final String input = "(|(test))";

        // Execute system under test.
        final List<String> result = LdapManager.splitFilter( input );

        // Verify result.
        assertNotNull( result );
        assertEquals( 1, result.size() );
        assertTrue( result.contains( "test" ) );
    }

    /**
     * Tests if {@link LdapManager#splitFilter(String)} returns a multi-valued result if the provided input is in LDAP
     * Filter string format that contains multiple parts.
     */
    @Test
    public void testSplitFilterDualValueInFilterFormat() throws Exception
    {
        // Setup fixture.
        final String input = "(|(foo)(bar))";

        // Execute system under test.
        final List<String> result = LdapManager.splitFilter( input );

        // Verify result.
        assertNotNull( result );
        assertEquals( 2, result.size() );
        assertEquals( "foo", result.get(0) );
        assertEquals( "bar", result.get(1) );
    }

    /**
     * Tests if {@link LdapManager#joinFilter(char, List)} joins a collection of parts into one string.
     */
    @Test
    public void testJoinFilter() throws Exception
    {
        // Setup fixture.
        final List<String> input = new ArrayList<>();
        input.add( "foo" );
        input.add( "bar" );

        // Execute system under test.
        final String result = LdapManager.joinFilter( '|', input );

        // Verify result.
        assertNotNull( result );
        assertEquals( "(|(foo)(bar))", result );
    }

    /**
     * Asserts that a value that cannot be used in an XMPP address does not count towards the range of results that is
     * requested, so that the requested page holds the values that follow the skipped ones.
     */
    @Test
    public void retrieveListDoesNotCountUnusableValuesTowardsRange() throws Exception
    {
        // Setup test fixture.
        final Map<String, String> properties = new HashMap<>();
        properties.put("ldap.host", "localhost");
        properties.put("ldap.port", "389");
        properties.put("ldap.baseDN", "dc=example,dc=org");
        final LdapManager manager = spy(new LdapManager(properties));
        final LdapContext ctx = mock(LdapContext.class);
        doReturn(ctx).when(manager).getContext(any());
        final NamingEnumeration<SearchResult> answer = searchResults("uid", " aaron", "bob", "carol", "dave");
        when(ctx.search(anyString(), anyString(), any(SearchControls.class))).thenReturn(answer);

        // Execute system under test.
        final List<String> result = manager.retrieveList("uid", "(uid=*)", 1, 2, null, true);

        // Verify result.
        assertEquals(List.of("carol", "dave"), result, "Expected the value that cannot be used in an XMPP address to be left out, without taking up a place in the requested range.");
    }

    /**
     * Asserts that a value that can be escaped, but that is still not a valid node part of an XMPP address (here: one
     * that holds a tab), does not count towards the range of results that is requested.
     */
    @Test
    public void retrieveListDoesNotCountValuesThatAreNotAValidNodeAfterEscapingTowardsRange() throws Exception
    {
        // Setup test fixture.
        final Map<String, String> properties = new HashMap<>();
        properties.put("ldap.host", "localhost");
        properties.put("ldap.port", "389");
        properties.put("ldap.baseDN", "dc=example,dc=org");
        final LdapManager manager = spy(new LdapManager(properties));
        final LdapContext ctx = mock(LdapContext.class);
        doReturn(ctx).when(manager).getContext(any());
        final NamingEnumeration<SearchResult> answer = searchResults("uid", "a\tb", "bob", "carol", "dave");
        when(ctx.search(anyString(), anyString(), any(SearchControls.class))).thenReturn(answer);

        // Execute system under test.
        final List<String> result = manager.retrieveList("uid", "(uid=*)", 1, 2, null, true);

        // Verify result.
        assertEquals(List.of("carol", "dave"), result, "Expected the value with a tab to be left out, without taking up a place in the requested range.");
    }

    /**
     * Asserts that an entry without the requested attribute does not count towards the range of results that is
     * requested, and does not end the search.
     */
    @Test
    public void retrieveListDoesNotCountEntriesWithoutAttributeTowardsRange() throws Exception
    {
        // Setup test fixture.
        final Map<String, String> properties = new HashMap<>();
        properties.put("ldap.host", "localhost");
        properties.put("ldap.port", "389");
        properties.put("ldap.baseDN", "dc=example,dc=org");
        final LdapManager manager = spy(new LdapManager(properties));
        final LdapContext ctx = mock(LdapContext.class);
        doReturn(ctx).when(manager).getContext(any());
        final NamingEnumeration<SearchResult> answer = searchResults("uid", null, "bob", "carol", "dave");
        when(ctx.search(anyString(), anyString(), any(SearchControls.class))).thenReturn(answer);

        // Execute system under test.
        final List<String> result = manager.retrieveList("uid", "(cn=*)", 1, 2, null, true);

        // Verify result.
        assertEquals(List.of("carol", "dave"), result, "Expected the entry without the attribute to be left out, without taking up a place in the requested range or ending the search.");
    }

    /**
     * Asserts that values in the alternate base DN that cannot be used in an XMPP address do not count towards the range
     * of results that is requested, also when the range starts in the base DN.
     */
    @Test
    public void retrieveListDoesNotCountUnusableValuesInAlternateBaseDNTowardsRange() throws Exception
    {
        // Setup test fixture.
        final Map<String, String> properties = new HashMap<>();
        properties.put("ldap.host", "localhost");
        properties.put("ldap.port", "389");
        properties.put("ldap.baseDN", "dc=example,dc=org");
        properties.put("ldap.alternateBaseDN", "dc=example,dc=net");
        final LdapManager manager = spy(new LdapManager(properties));
        final LdapContext ctx = mock(LdapContext.class);
        doReturn(ctx).when(manager).getContext(any());
        final NamingEnumeration<SearchResult> baseAnswer = searchResults("uid", "anna", " aaron");
        final NamingEnumeration<SearchResult> alternateAnswer = searchResults("uid", " bert", "c\td", "carol", "dave", "erik");
        when(ctx.search(anyString(), anyString(), any(SearchControls.class))).thenReturn(baseAnswer, alternateAnswer);

        // Execute system under test.
        final List<String> result = manager.retrieveList("uid", "(uid=*)", 1, 2, null, true);

        // Verify result.
        assertEquals(List.of("carol", "dave"), result, "Expected the values that cannot be used in an XMPP address to be left out of both base DNs, without taking up a place in the requested range.");
    }

    /**
     * Creates search results that each hold one value for the provided attribute.
     *
     * @param attribute the name of the attribute
     * @param values the values, one per search result; a null value gives a result without the attribute
     * @return the search results
     */
    private static NamingEnumeration<SearchResult> searchResults(final String attribute, final String... values)
    {
        final List<SearchResult> results = new ArrayList<>();
        for (final String value : values) {
            final BasicAttributes attributes = value == null ? new BasicAttributes() : new BasicAttributes(attribute, value);
            results.add(new SearchResult("uid=" + value, null, attributes));
        }
        final Iterator<SearchResult> iterator = results.iterator();
        return new NamingEnumeration<>()
        {
            @Override
            public SearchResult next() { return iterator.next(); }

            @Override
            public boolean hasMore() { return iterator.hasNext(); }

            @Override
            public void close() {}

            @Override
            public boolean hasMoreElements() { return iterator.hasNext(); }

            @Override
            public SearchResult nextElement() { return iterator.next(); }
        };
    }
}
