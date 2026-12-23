/*
 * Copyright (C) 2017-2026 Ignite Realtime Foundation. All rights reserved.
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
package org.jivesoftware.util.cert;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.security.auth.x500.X500Principal;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;

/**
 * Certificate identity mapping that uses the CommonName as the
 * identity credentials
 * 
 * @author Nikita Markevich
 * @author Guus der Kinderen
 * @author Victor Hong
 */
public class CNCertificateIdentityMapping implements CertificateIdentityMapping {

    private static final Logger Log = LoggerFactory.getLogger(CNCertificateIdentityMapping.class);

    /**
     * Maps certificate CommonName as identity credentials
     *
     * Only the most specific CommonName of the subject is used (RFC 2818, section 3.1), as that is the only one that
     * certificate path validation holds against the name constraints of the issuers. No identity is returned when
     * that CommonName is ambiguous, which is the case when the (multi-valued) RDN that holds it has more than one
     * CommonName, or when its value is not available as text.
     *
     * @param certificate the certificates to map
     * @return A List of names (that has at most one element).
     */
    @Override
    public List<String> mapIdentity(X509Certificate certificate)
    {
        // Create an array with the detected identities
        final List<String> names = new ArrayList<>();
        final X500Principal p = certificate.getSubjectX500Principal();
        final LdapName ln;
        try {
            ln = new LdapName(p.getName(X500Principal.RFC2253));
            final List<Rdn> rdns = ln.getRdns();

            // OF-3159: Limit the number of RDNs to prevent abuse through resource exhaustion.
            final int limit = Math.max(0, rdns.size() - 1024);

            // LdapName orders RDNs from least to most specific: iterate backwards, and stop at the first RDN that has
            // a CN. Any less specific CN is not an identity of the subject, and has not been validated.
            for (int i = rdns.size() - 1; i >= limit; i--) {
                final List<Object> commonNames = getCommonNames(rdns.get(i));
                if (commonNames.isEmpty()) {
                    continue;
                }
                // The values of a multi-valued RDN are unordered: none of them is more specific than the others.
                if (commonNames.size() > 1) {
                    Log.debug("Not using a CommonName as identity: the most specific RDN that has one, has {} of them. Certificate subject: '{}', serial number: {}", commonNames.size(), p, certificate.getSerialNumber());
                } else if (commonNames.get(0) instanceof String commonName) {
                    names.add(commonName);
                } else {
                    // OF-3512: Do not decode this value: path validation may not have checked it against name constraints.
                    Log.debug("Not using a CommonName as identity: the most specific one is not available as text. Certificate subject: '{}', serial number: {}", p, certificate.getSerialNumber());
                }
                break;
            }
        } catch (InvalidNameException e) {
            Log.warn("Unable to extract identify from certificate: {}", certificate, e);
        }

        return names;
    }

    /**
     * Returns the values of all CommonNames in an RDN.
     *
     * @param rdn the RDN to inspect
     * @return the values: a String, or a byte array for a value that is not available as text. Empty if there are none.
     */
    private static List<Object> getCommonNames(final Rdn rdn) {
        final List<Object> commonNames = new ArrayList<>();
        final String rdnValue = rdn.toString();
        int assertionStart = 0;

        for (int i = 0; i <= rdnValue.length(); i++) {
            if (i < rdnValue.length()) {
                final char character = rdnValue.charAt(i);
                if (character == '\\') {
                    i++;
                    continue;
                }
                if (character != '+') {
                    continue;
                }
            }

            final String assertion = rdnValue.substring(assertionStart, i);
            assertionStart = i + 1;

            int equalsPosition = -1;
            for (int j = 0; j < assertion.length(); j++) {
                if (assertion.charAt(j) == '\\') {
                    j++;
                } else if (assertion.charAt(j) == '=') {
                    equalsPosition = j;
                    break;
                }
            }
            if (equalsPosition < 0) {
                continue;
            }

            final String type = assertion.substring(0, equalsPosition);
            if ("CN".equalsIgnoreCase(type) || "2.5.4.3".equals(type)) {
                final String value = assertion.substring(equalsPosition + 1);
                commonNames.add(Rdn.unescapeValue(value));
            }
        }

        return commonNames;
    }

    /**
     * Returns the short name of mapping
     * 
     * @return The short name of the mapping
     */
    @Override
    public String name() {
        return "Common Name Mapping";
    }
}
