/*
 * Copyright (C) 2005-2008 Jive Software, 2017-2026 Ignite Realtime Foundation. All rights reserved.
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

package org.jivesoftware.openfire.entitycaps;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.HashMultimap;
import com.google.common.collect.Multimaps;
import com.google.common.collect.SetMultimap;
import org.dom4j.Element;
import org.dom4j.QName;
import org.jivesoftware.openfire.IQRouter;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.container.BasicModule;
import org.jivesoftware.openfire.disco.ServerFeaturesProvider;
import org.jivesoftware.openfire.event.UserEventDispatcher;
import org.jivesoftware.openfire.event.UserEventListener;
import org.jivesoftware.openfire.user.User;
import org.jivesoftware.util.StringUtils;
import org.jivesoftware.util.cache.Cache;
import org.jivesoftware.util.cache.CacheFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.component.IQResultListener;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Presence;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.locks.Lock;
import java.util.stream.Collectors;

/**
 * Implements server side mechanics for XEP-0115: "Entity Capabilities"
 * Version 1.5
 * 
 * In particular, EntityCapabilitiesManager is useful for processing
 * "filtered-notifications" for use with Pubsub (XEP-0060) for contacts that
 * may not want to receive notifications for all payload types.
 * 
 * The server's role in managing Entity Capabilities is to cache previously
 * encountered entity capabilities for XMPP clients supporting the same
 * identities and features. If the server has not seen a particular
 * combination of identities and features, a Discover Information query is
 * sent to that client and its reply is cached for future use by clients
 * sharing those same entity capabilities.
 * 
 * @author Armando Jagucki
 * @see <a href="https://xmpp.org/extensions/xep-0115.html">XEP-0115: Entity Capabilities</a>
 */
public class EntityCapabilitiesManager extends BasicModule implements IQResultListener, UserEventListener, ServerFeaturesProvider
{
    private static final Logger Log = LoggerFactory.getLogger( EntityCapabilitiesManager.class );

    /**
     * XML namespace that identifies the 'entity capabilities' feature as defined in XEP-0115.
     */
    public static final String NAMESPACE = "http://jabber.org/protocol/caps";

    /**
     * XML element name of a 'entity capabilities' child element.
     */
    public static final String ELEMENT = "c";

    /**
     * A XEP-0115 described identifier for the Openfire server software,
     * intended to be used as a value of 'node' attributes.
     */
    public static final String OPENFIRE_IDENTIFIER_NODE = "https://www.igniterealtime.org/projects/openfire/";

    /**
     * Entity Capabilities cache map. This cache stores entity capabilities
     * that may be shared among users.
     * 
     * When we want to look up the entity capabilities for a user, we first
     * find their most recently advertised 'ver' hash using the
     * {@link #entityCapabilitiesUserMap}. Then we use that 'ver' hash as a
     * key into this map.
     * 
     * Key:   The 'ver' hash string that encapsulates identities+features.
     * Value: EntityCapabilities object representing the encapsulated values.
     */
    private Cache<String, EntityCapabilities> entityCapabilitiesMap;

    /**
     * Entity Capabilities user cache map. This map is used to determine which
     * entity capabilities are in use for a particular user.
     * 
     * When we want to look up the entity capabilities for a user, we first
     * find their most recently advertised 'ver' hash using this map. Then we
     * use this 'ver' hash as a key into the {@link #entityCapabilitiesMap}.
     *
     * Operations on this map should be guarded by a lock using a bare JID.
     *
     * Key:   The full JID of the user.
     * Value: The 'ver' hash string that encapsulates identities+features.
     */
    private Cache<JID, String> entityCapabilitiesUserMap;

    /**
     * Entity Capabilities that were registered for a particular user, but
     * are in progress of being updated (a new 'ver' value has been received).
     *
     * The old value is kept to be able to provide a 'diff' between the old
     * and new capabilities, after the new 'ver' value has been looked up.
     *
     * Operations on this map should be guarded by a lock using a bare JID on
     * {@link #entityCapabilitiesUserMap}. As that lock does not prevent the
     * entries of different users from being modified at the same time, this
     * map must be thread-safe.
     */
    private Map<JID, String> capabilitiesBeingUpdated;

    /**
     * Ver attributes are the hash strings that correspond to a certain
     * combination of entity capabilities. This hash string, representing a
     * particular identities+features combination, is found in the 'ver'
     * attribute of the caps element in a presence packet (caps packet).
     * 
     * Each unrecognized caps packet that is encountered has its verAttribute
     * added to this map. Since results to our disco#info queries can be
     * received in any order, the map is used by {@link #isValid(IQ)} so the
     * method can be sure it is comparing its generated 'ver' hash to the
     * correct 'ver' hash in the map, that was previously encountered in the
     * caps packet.
     *
     * This map is accessed without holding a lock, by the threads that process
     * caps packets as well as by those that process the answers to our
     * disco#info requests (or their timeouts). It must be thread-safe.
     * 
     * Key:   Packet ID of our disco#info request.
     * Value: The 'ver' hash string from the original caps packet.
     */
    private Map<String, EntityCapabilities> verAttributes;

    /**
     * Tracks 'ver' hashes for which a disco#info query is currently in-flight.
     *
     * When a presence packet is received with an unrecognised 'ver' hash, a disco#info request is dispatched and the
     * hash is added to this set. Subsequent presence packets advertising the same 'ver' hash (from other contacts of
     * the same entity) will find the hash already present and skip sending a duplicate request.
     *
     * The entry is removed once a response (or timeout) is received, at which point the resolved capabilities will have
     * been written into {@link #entityCapabilitiesMap} and future lookups will hit the cache directly.
     *
     * Access to this set must be guarded by synchronizing on it.
     *
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3194">OF-3194</a>
     */
    private final Set<String> pendingVerAttributes = new HashSet<>();

    /**
     * Listeners that are invoked when new or changed capabilities for an entity are detected.
     */
    private final Set<EntityCapabilitiesListener> allUserCapabilitiesListeners = new CopyOnWriteArraySet<>();

    /**
     * Listeners that are invoked when new or changed capabilities for a specific entity are detected.
     *
     * Listeners can be added and removed while events are being dispatched. Collection views of this multimap (such as
     * the result of {@link SetMultimap#get(Object)}) must only be iterated over while synchronizing on the multimap.
     */
    private final SetMultimap<JID, EntityCapabilitiesListener> userSpecificCapabilitiesListener = Multimaps.synchronizedSetMultimap(HashMultimap.create());

    public EntityCapabilitiesManager() {
        super( "Entity Capabilities Manager" );
    }

    @Override
    public void initialize( final XMPPServer server )
    {
        super.initialize( server );
        entityCapabilitiesMap = CacheFactory.createLocalCache("Entity Capabilities");
        entityCapabilitiesUserMap = CacheFactory.createLocalCache("Entity Capabilities Users");
        capabilitiesBeingUpdated = new ConcurrentHashMap<>();
        verAttributes = new ConcurrentHashMap<>();
        UserEventDispatcher.addListener( this );
    }

    @Override
    public void destroy()
    {
        UserEventDispatcher.removeListener( this );
        allUserCapabilitiesListeners.clear();
        userSpecificCapabilitiesListener.clear();
    }

    public void process(Presence packet) {
        if (Presence.Type.unavailable == packet.getType()) {
            if (packet.getFrom() != null ) {
                final String oldVer;

                final Lock lock = this.entityCapabilitiesUserMap.getLock(packet.getFrom().asBareJID());
                lock.lock();
                try {
                    this.capabilitiesBeingUpdated.remove( packet.getFrom() );
                    oldVer = this.entityCapabilitiesUserMap.remove( packet.getFrom() );
                } finally {
                    lock.unlock();
                }

                if ( oldVer != null ) {
                    checkObsolete( oldVer );
                }
            }
            return;
        }

        // Examine the packet and check if it has caps info,
        // if not -- do nothing by returning.
        Element capsElement = packet.getChildElement(ELEMENT, NAMESPACE);
        if (capsElement == null) {
            return;
        }

        // Examine the packet and check if it's in legacy format (pre version 1.4
        // of XEP-0115). If so, do nothing by returning.
        // TODO: if this packet is in legacy format, we SHOULD check the 'node',
        // 'ver', and 'ext' combinations as specified in the archived version
        // 1.3 of the specification, and cache the results. See JM-1447
        final String hashAttribute = capsElement.attributeValue("hash");
        if (hashAttribute == null || hashAttribute.trim().isEmpty()) {
            return;
        }
        
        // Examine the packet and check if it has and a 'ver' hash
        // if not -- do nothing by returning.
        final String newVerAttribute = capsElement.attributeValue("ver");
        if (newVerAttribute == null || newVerAttribute.trim().isEmpty()) {
            return;
        }

        // Read the 'node' attribute, used to construct the disco#info request node per XEP-0115 §6.2.
        final String nodeAttribute = capsElement.attributeValue("node");

        // Check to see if the 'ver' hash is already in our cache.
        EntityCapabilities caps;
        if ((caps = entityCapabilitiesMap.get(newVerAttribute)) != null) {
            // The 'ver' hash is in the cache already, so let's update the
            // entityCapabilitiesUserMap for the user that sent the caps
            // packet.
            Log.trace( "Registering 'ver' (for recognized caps) for {}", packet.getFrom() );
            registerCapabilities( packet.getFrom(), caps );
        }
        else {
            // OF-2696: Do not attempt to resolve the 'ver' hash if the entity that sent it is a MUC occupant. Openfire
            // will generate a lot of requests when users are joining busy MUCs, but as Openfire is not an occupant of
            // those MUCS, its requests are likely to fail anyway.
            if (packet.getChildElement("x", "http://jabber.org/protocol/muc") != null
                || packet.getChildElement("x", "http://jabber.org/protocol/muc#user") != null
                || packet.getChildElement("x", "http://jabber.org/protocol/muc#admin") != null
                || packet.getChildElement("x", "http://jabber.org/protocol/muc#owner") != null) {
                return;
            }

            // Guard against sending duplicate disco#info requests for the same 'ver' hash. Multiple local contacts may
            // receive presence from the same entity simultaneously, each triggering this method before any response has
            // been received and cached. Without this check, every such invocation would dispatch its own query. OF-3194
            synchronized (pendingVerAttributes) {
                if (pendingVerAttributes.contains(newVerAttribute)) {
                    Log.trace( "Skipping disco#info query for '{}': a query for ver '{}' is already in-flight", packet.getFrom(), newVerAttribute );
                    return;
                }
                pendingVerAttributes.add(newVerAttribute);
            }

            try {
                final Lock lock = this.entityCapabilitiesUserMap.getLock(packet.getFrom().asBareJID());
                lock.lock();
                try {
                    // If this entity previously had another registration, that now no longer is valid.
                    final String ver = entityCapabilitiesUserMap.remove(packet.getFrom());
                    if ( ver != null ) {
                        capabilitiesBeingUpdated.put( packet.getFrom(), ver );
                    }
                } finally {
                    lock.unlock();
                }

                // The 'ver' hash is not in the cache so send out a disco#info query
                // so that we may begin recognizing this 'ver' hash.
                IQ iq = new IQ(IQ.Type.get);
                iq.setTo(packet.getFrom());

                String serverName = XMPPServer.getInstance().getServerInfo().getXMPPDomain();
                iq.setFrom(serverName);

                // Per XEP-0115 §6.2, the disco 'node' attribute MUST be included for backwards-compatibility.
                // Its value is the caps node concatenated with '#' and the ver hash.
                final Element queryElement = iq.setChildElement("query", "http://jabber.org/protocol/disco#info");
                if (nodeAttribute != null && !nodeAttribute.trim().isEmpty()) {
                    queryElement.addAttribute("node", nodeAttribute + "#" + newVerAttribute);
                }

                String packetId = iq.getID();

                caps = new EntityCapabilities();
                caps.setHashAttribute(hashAttribute);
                caps.setVerAttribute(newVerAttribute);
                Log.trace( "Querying 'ver' for unrecognized caps. Querying: {}", packet.getFrom() );
                verAttributes.put(packetId, caps);

                final IQRouter iqRouter = XMPPServer.getInstance().getIQRouter();
                iqRouter.addIQResultListener(packetId, this);
                iqRouter.route(iq);
            } catch ( RuntimeException e ) {
                // If any subsequent step fails, the pending marker must be removed so that future presence packets for this 'ver' hash are not permanently suppressed.
                synchronized (pendingVerAttributes) {
                    pendingVerAttributes.remove(newVerAttribute);
                }
                throw e;
            }
        }
    }

    /**
     * Determines whether or not a particular 'ver' attribute is stored in the
     * {@link #entityCapabilitiesMap} cache.
     * 
     * @param verAttribute the 'ver' hash to check for.
     * @return true if the caps cache contains the 'ver' hash already, false if not.
     */
    private boolean isInCapsCache(String verAttribute) {
        return entityCapabilitiesMap.containsKey(verAttribute);
    }

    /**
     * Determines whether the packet received from a disco#info result
     * was valid by comparing its 'ver' hash (identities+features encapsulated
     * hash) with the 'ver' hash of the original caps packet that the
     * disco#info query was sent on behalf of.
     *
     * Per XEP-0115 §5.4, the response is also checked for well-formedness:
     * <ul>
     *   <li>No duplicate service discovery identities (same category/type/lang/name)</li>
     *   <li>No duplicate service discovery features</li>
     *   <li>No two extended service discovery forms with the same FORM_TYPE</li>
     *   <li>FORM_TYPE fields must not have more than one value with different character data</li>
     * </ul>
     * 
     * @param packet the disco#info result packet.
     * @return true if the packet is well-formed and its generated 'ver' hash matches the 'ver'
     *         hash of the original CAPS packet.
     */
    private boolean isValid(IQ packet) {
        if (packet.getType() != IQ.Type.result)
            return false;

        final EntityCapabilities original = verAttributes.get(packet.getID());
        if (original == null) {
            return false;
        }

        // Per XEP-0115 §5.4, check the response for well-formedness before computing the hash.
        if (!isWellFormed(packet)) {
            Log.debug("Received ill-formed disco#info response from '{}'; ignoring.", packet.getFrom());
            return false;
        }

        final String newVerHash = generateVerHash(packet, original.getHashAttribute());

        return newVerHash.equals(original.getVerAttribute());
    }

    /**
     * Checks whether a disco#info response is well-formed per XEP-0115 §5.4 items 3c-3e.
     *
     * <ul>
     *   <li>Item 3c: No duplicate identities (same category/type/lang/name).</li>
     *   <li>Item 3d: No duplicate features.</li>
     *   <li>Item 3e: No two extended service discovery information forms with the same FORM_TYPE, and
     *               no FORM_TYPE field with more than one value with different XML character data.</li>
     * </ul>
     *
     * @param packet the disco#info result packet.
     * @return true if the response is well-formed, false otherwise.
     */
    @VisibleForTesting
    static boolean isWellFormed(IQ packet) {
        final Element query = packet.getChildElement();
        if (query == null) {
            Log.debug("Disco#info response is missing required <query/> element; treating as ill-formed. Offending stanza: {}", packet);
            return false;
        }

        // Item 3c: Check for duplicate identities.
        final List<String> identities = getIdentitiesFrom(packet);
        if (identities.size() != new HashSet<>(identities).size()) {
            Log.debug("Disco#info response contains duplicate identities; treating as ill-formed. Offending stanza: {}", packet);
            return false;
        }

        // Item 3d: Check for duplicate features.
        final List<String> features = getFeaturesFrom(packet);
        if (features.size() != new HashSet<>(features).size()) {
            Log.debug("Disco#info response contains duplicate features; treating as ill-formed. Offending stanza: {}", packet);
            return false;
        }

        // Item 3e: Check for duplicate FORM_TYPE values and FORM_TYPE with multiple different values.
        final Set<String> formTypes = new HashSet<>();
        final Iterator<Element> extensionIterator = query.elementIterator(QName.get("x", "jabber:x:data"));
        if (extensionIterator != null) {
            while (extensionIterator.hasNext()) {
                final Element extensionElement = extensionIterator.next();
                final Iterator<Element> fieldIterator = extensionElement.elementIterator("field");
                while (fieldIterator != null && fieldIterator.hasNext()) {
                    final Element fieldElement = fieldIterator.next();
                    if ("FORM_TYPE".equals(fieldElement.attributeValue("var"))) {
                        // Collect all values of the FORM_TYPE field.
                        final List<String> formTypeValues = new ArrayList<>();
                        final Iterator<Element> valIter = fieldElement.elementIterator("value");
                        while (valIter != null && valIter.hasNext()) {
                            formTypeValues.add(valIter.next().getText());
                        }
                        // FORM_TYPE cannot have more than one value.
                        if (new HashSet<>(formTypeValues).size() > 1) {
                            Log.debug("Disco#info response contains FORM_TYPE field with multiple different values; treating as ill-formed. Offending stanza: {}", packet);
                            return false;
                        }
                        if (!formTypeValues.isEmpty()) {
                            final String formTypeValue = formTypeValues.get(0);
                            if (!formTypes.add(formTypeValue)) {
                                Log.debug("Disco#info response contains duplicate FORM_TYPE '{}'; treating as ill-formed. Offending stanza: {}", formTypeValue, packet);
                                return false;
                            }
                        }
                        break;
                    }
                }
            }
        }

        return true;
    }

    /**
     * Generates a 'ver' hash attribute used in validation to help prevent
     * poisoning of entity capabilities information.
     * 
     * @see #isValid(IQ)
     * 
     * The value of the 'ver' attribute is generated according to the method
     * outlined in XEP-0115.
     * 
     * @param packet IQ reply to the entity cap request.
     * @param algorithm The hashing algorithm to use (e.g. SHA-1)
     * @return the generated 'ver' hash
     */
    public static String generateVerHash(IQ packet, String algorithm) {
        final String s = generateS(packet);

        // Compute ver by hashing S using the algorithm as specified in
        // RFC 3174 (with binary output) and encoding the hash using Base64 as
        // specified in Section 4 of RFC 4648 (note: the Base64 output
        // MUST NOT include whitespace and MUST set padding bits to zero).
        final String hashed = generateHash(s, algorithm);
        final String result = encodeHash(hashed);
        Log.trace("Calculated Caps Hash '{}' from Caps string '{}' from stanza: {}", result, s, packet);
        return result;
    }

    @VisibleForTesting
    static String generateS(final IQ packet) {
        // Initialize an empty string S.
        final StringBuilder s = new StringBuilder();

        // Sort the service discovery identities by category and then by type
        // (if it exists), formatted as 'category' '/' 'type' / 'lang' / 'name'
        final List<String> discoIdentities = getIdentitiesFrom(packet);
        Collections.sort(discoIdentities);

        // For each identity, append the 'category/type/lang/name' to S,
        // followed by the '<' character.
        for (String discoIdentity : discoIdentities) {
            s.append(discoIdentity);
            s.append('<');
        }

        // Sort the supported service discovery features.
        final List<String> discoFeatures = getFeaturesFrom(packet);
        Collections.sort(discoFeatures);

        // For each feature, append the feature to S, followed by the '<'
        // character.
        for (String discoFeature : discoFeatures) {
            s.append(discoFeature);
            s.append('<');
        }

        // If the service discovery information response includes XEP-0128
        // data forms, sort the forms by the FORM_TYPE (i.e., by the XML
        // character data of the <value/> element).
        final List<String> extendedDataForms = getExtendedDataForms(packet);
        Collections.sort(extendedDataForms);

        for (String extendedDataForm : extendedDataForms) {
            s.append(extendedDataForm);
            // no need to add '<', this is done in #getExtendedDataForms()
        }
        return s.toString();
    }

    @VisibleForTesting
    public static String generateHash(String s, String algorithm) {
        return StringUtils.hash(s, algorithm);
    }

    @VisibleForTesting
    public static String encodeHash(String hash) {
        return Base64.getEncoder().encodeToString(StringUtils.decodeHex(hash));
    }

    @Override
    public void answerTimeout(String packetId) {
        // If we never received an answer, we can discard the cached
        // 'ver' attribute.
        final EntityCapabilities timedOut = verAttributes.remove(packetId);
        if (timedOut != null) {
            synchronized (pendingVerAttributes) {
                pendingVerAttributes.remove(timedOut.getVerAttribute());
            }
        }
    }

    @Override
    public void receivedAnswer(IQ packet) {
        String packetId = packet.getID();

        if (isValid(packet)) {
            // The packet was validated, so it can be added to the Entity
            // Capabilities cache map.

            // Add the resolved identities and features to the entity 
            // EntityCapabilitiesManager.capabilities object and add it 
            // to the cache map...
            EntityCapabilities caps = verAttributes.get(packetId);

            // Store identities.
            List<String> identities = getIdentitiesFrom(packet);
            for (String identity : identities) {
                caps.addIdentity(identity);
            }

            // Store features.
            List<String> features = getFeaturesFrom(packet);
            for (String feature : features) {
                caps.addFeature(feature);
            }

            Log.trace( "Received response to querying 'ver'. Caps now recognized. Received response from: {}", packet.getFrom() );
            registerCapabilities( packet.getFrom(), caps );
        }

        // Remove cached 'ver' attribute.
        final EntityCapabilities answered = verAttributes.remove(packetId);
        if (answered != null) {
            synchronized (pendingVerAttributes) {
                pendingVerAttributes.remove(answered.getVerAttribute());
            }
        }
    }

    /**
     * Returns the entity capabilities for a specific JID. The specified JID
     * should be a full JID that identified the entity's connection.
     * 
     * @param jid the full JID of entity
     * @return the entity capabilities of jid, or null if these are unavailable.
     */
    public EntityCapabilities getEntityCapabilities(JID jid) {
        String verAttribute = entityCapabilitiesUserMap.get(jid);
        if ( verAttribute == null ) {
            return null;
        }
        return entityCapabilitiesMap.get(verAttribute);
    }

    /**
     * Extracts a list of identities from an IQ packet.
     * 
     * @param packet the packet
     * @return a list of identities
     */
    private static List<String> getIdentitiesFrom(IQ packet) {
        List<String> discoIdentities = new ArrayList<>();
        Element query = packet.getChildElement();
        if (query == null) {
            return discoIdentities;
        }
        Iterator<Element> identitiesIterator = query.elementIterator("identity");
        if (identitiesIterator != null) {
            while (identitiesIterator.hasNext()) {
                Element identityElement = identitiesIterator.next();

                StringBuilder discoIdentity = new StringBuilder();

                String cat = identityElement.attributeValue("category");
                String type = identityElement.attributeValue("type");
                String lang = identityElement.attributeValue("xml:lang");
                String name = identityElement.attributeValue("name");

                if (cat != null) {
                    discoIdentity.append(cat);
                }
                discoIdentity.append('/');

                if (type != null) {
                    discoIdentity.append(type);
                }
                discoIdentity.append('/');

                if (lang != null) {
                    discoIdentity.append(lang);
                }
                discoIdentity.append('/');

                if (name != null) {
                    discoIdentity.append(name);
                }

                discoIdentities.add(discoIdentity.toString());
            }
        }
        return discoIdentities;
    }

    /**
     * Extracts a list of features from an IQ packet.
     * 
     * @param packet the packet
     * @return a list of features
     */
    private static List<String> getFeaturesFrom(IQ packet) {
        List<String> discoFeatures = new ArrayList<>();
        Element query = packet.getChildElement();
        Iterator<Element> featuresIterator = query.elementIterator("feature");
        if (featuresIterator != null) {
            while (featuresIterator.hasNext()) {
                Element featureElement = featuresIterator.next();
                String discoFeature = featureElement.attributeValue("var");
                if (discoFeature == null || discoFeature.isEmpty()) {
                    Log.debug("Disco#info response contains feature with missing or empty var attribute; Ignoring this feature. Offending stanza: {}", packet);
                    continue;
                }
                discoFeatures.add(discoFeature);
            }
        }
        return discoFeatures;
    }

    /**
     * Extracts a list of extended service discovery information from an IQ
     * packet.
     *
     * Per XEP-0115 §5.4 item 3f, forms where the FORM_TYPE field is not of type "hidden" or where the form does not include a
     * FORM_TYPE field are ignored.
     * 
     * @param packet
     *            the packet
     * @return a list of extended service discovery information features.
     */
    private static List<String> getExtendedDataForms(IQ packet) {
        List<String> results = new ArrayList<>();
        Element query = packet.getChildElement();
        if (query == null) {
            return results;
        }
        Iterator<Element> extensionIterator = query.elementIterator(QName.get(
                "x", "jabber:x:data"));
        if (extensionIterator != null) {
            while (extensionIterator.hasNext()) {
                Element extensionElement = extensionIterator.next();

                // Find the FORM_TYPE field first to determine if this form should be included.
                // Per XEP-0115 §5.4 item 3f: if no FORM_TYPE field exists, or if FORM_TYPE is not type='hidden',
                // ignore the form but continue processing other forms.
                Element formTypeField = null;
                Iterator<Element> fieldCheckIterator = extensionElement.elementIterator("field");
                while (fieldCheckIterator != null && fieldCheckIterator.hasNext()) {
                    Element fieldEl = fieldCheckIterator.next();
                    if ("FORM_TYPE".equals(fieldEl.attributeValue("var"))) {
                        formTypeField = fieldEl;
                        break;
                    }
                }

                if (formTypeField == null || !"hidden".equals(formTypeField.attributeValue("type"))) {
                    // Ignore this form as per XEP-0115 §5.4 item 3f.
                    continue;
                }
                final String formTypeValue = formTypeField.element("value") == null ? null : formTypeField.element("value").getText();
                if (formTypeValue == null || formTypeValue.isEmpty()) {
                    // Ignore this form (not _explicitly_ defined in XEP-0115 §5.4 item 3f, but seems close enough).
                    continue;
                }

                final StringBuilder formType = new StringBuilder();
                formType.append(formTypeValue);
                formType.append('<');

                Iterator<Element> fieldIterator = extensionElement
                        .elementIterator("field");
                List<String> vars = new ArrayList<>();
                while (fieldIterator != null && fieldIterator.hasNext()) {
                    final Element fieldElement = fieldIterator.next();
                    if (!"FORM_TYPE".equals(fieldElement.attributeValue("var"))) {
                        final StringBuilder var = new StringBuilder();
                        var.append(fieldElement.attributeValue("var"));
                        var.append('<');
                        Iterator<Element> valIter = fieldElement
                                .elementIterator("value");
                        List<String> values = new ArrayList<>();
                        while (valIter != null && valIter.hasNext()) {
                            Element value = valIter.next();
                            values.add(value.getText());
                        }
                        Collections.sort(values);
                        for (String v : values) {
                            var.append(v);
                            var.append('<');
                        }
                        vars.add(var.toString());
                    }
                }
                Collections.sort(vars);
                for (String v : vars) {
                    formType.append(v);
                }

                results.add(formType.toString());
            }
        }
        return results;
    }

    /**
     * Registers that a particular entity has a particular set of capabilities, invoking event listeners when
     * appropriate.
     *
     * @param entity The entity for which a set of capabilities is detected.
     * @param newCapabilities The capabilities that are detected.
     */
    protected void registerCapabilities( @Nonnull JID entity, @Nonnull EntityCapabilities newCapabilities )
    {
        entityCapabilitiesMap.put( newCapabilities.getVerAttribute(), newCapabilities );
        String oldVerAttribute;

        final Lock lock = entityCapabilitiesUserMap.getLock(entity.asBareJID());
        lock.lock();
        try {
            oldVerAttribute = entityCapabilitiesUserMap.put(entity, newCapabilities.getVerAttribute());
            String updatedVerValue = capabilitiesBeingUpdated.remove(entity);
            if (oldVerAttribute == null) {
                oldVerAttribute = updatedVerValue;
            }
        } finally {
            lock.unlock();
        }

        // Invoke listeners when capabilities changed.
        if (oldVerAttribute == null )
        {
            dispatch( entity, newCapabilities, null );
        }
        else if ( !oldVerAttribute.equals( newCapabilities.getVerAttribute() ) )
        {
            final EntityCapabilities oldCapabilities = entityCapabilitiesMap.get( oldVerAttribute );
            dispatch( entity, newCapabilities, oldCapabilities );
        }

        // If this replaced another 'ver' hash, purge the capabilities if needed.
        if ( oldVerAttribute != null && !oldVerAttribute.equals( newCapabilities.getVerAttribute() ) )
        {
            checkObsolete( oldVerAttribute );
        }
    }

    /**
     * Registers an event listener that will be invoked when the detected entity capabilities for a particular entity
     * have changed.
     *
     * This method supports multiple event listeners per JID. Registration of the same combination of entity and listener
     * will be ignored.
     *
     * @param entity The entity for which to listen for events.
     * @param listener The event listener to be invoked when entity capabilities have changed.
     */
    public void addListener( @Nonnull JID entity, @Nonnull EntityCapabilitiesListener listener ) {
        userSpecificCapabilitiesListener.put( entity, listener );
    }

    /**
     * Removes a previously registered event listener for a particular entity, if such a combination is currently
     * registered.
     *
     * @param entity The entity for which the listener was registered.
     * @param listener The event listener to be removed.
     */
    public void removeListener( @Nonnull JID entity, @Nonnull EntityCapabilitiesListener listener ) {
        userSpecificCapabilitiesListener.remove( entity, listener );
    }

    /**
     * Removes all previously registered event listener for a particular entity, if any were registered.
     *
     * @param entity The entity for which listeners are to removed.
     */
    public void removeListeners( @Nonnull JID entity ) {
        userSpecificCapabilitiesListener.removeAll( entity );
    }

    /**
     * Registers an event listener that will be invoked when the detected entity capabilities for any entity
     * have changed.
     *
     * If the listener already is registered, the invocation of this method will be a no-op.
     *
     * @param listener The event listener to be invoked when entity capabilities have changed.
     */
    public void addListener( @Nonnull EntityCapabilitiesListener listener ) {
        allUserCapabilitiesListeners.add( listener );
    }

    /**
     * Removes a previously registered event listener, if such a listener is currently registered.
     *
     * @param listener The event listener to be removed.
     */
    public void removeListener( @Nonnull EntityCapabilitiesListener listener ) {
        allUserCapabilitiesListeners.remove( listener );
    }

    /**
     * Invokes the entityCapabilitiesChanged method of all currently registered event listeners.
     *
     * It is assumed that this method is used to notify listeners of a change in capabilities for a particular entity.
     *
     * @param entity The entity for which an event is to be dispatched
     * @param updatedEntityCapabilities The most up-to-date capabilities.
     * @param previousEntityCapabilities The capabilities, if any, prior to the update.
     */
    protected void dispatch( @Nonnull JID entity, @Nonnull EntityCapabilities updatedEntityCapabilities, @Nullable EntityCapabilities previousEntityCapabilities ) {
        Log.trace( "Dispatching entity capabilities changed listeners for '{}'", entity );

        // Calculate diffs
        final Set<String> featuresInUpdate = updatedEntityCapabilities.getFeatures();
        final Set<String> featuresExisting = previousEntityCapabilities == null ? Collections.emptySet() : previousEntityCapabilities.getFeatures();
        final Set<String> identitiesInUpdate = updatedEntityCapabilities.getIdentities();
        final Set<String> identitiesExisting = previousEntityCapabilities == null ? Collections.emptySet() :previousEntityCapabilities.getIdentities();

        final Set<String> featuresAdded = new HashSet<>(featuresInUpdate);
        featuresAdded.removeAll( featuresExisting );

        final Set<String> featuresRemoved = new HashSet<>(featuresExisting);
        featuresRemoved.removeAll( featuresInUpdate );

        final Set<String> identitiesAdded = new HashSet<>(identitiesInUpdate);
        identitiesAdded.removeAll( identitiesExisting );

        final Set<String> identitiesRemoved = new HashSet<>(identitiesExisting);
        identitiesRemoved.removeAll( identitiesInUpdate );

        // Invoke event listeners.
        for ( final EntityCapabilitiesListener listener : allUserCapabilitiesListeners ) {
            try {
                listener.entityCapabilitiesChanged( entity, updatedEntityCapabilities, featuresAdded, featuresRemoved, identitiesAdded, identitiesRemoved );
            } catch ( Exception e ) {
                Log.warn( "An exception occurred while dispatching entity capabilities changed event for entity '{}' to listener '{}'.", entity, listener, e );
            }
        }
        final Set<EntityCapabilitiesListener> userSpecificListeners;
        synchronized (userSpecificCapabilitiesListener) {
            userSpecificListeners = new HashSet<>(userSpecificCapabilitiesListener.get(entity));
        }
        for (final EntityCapabilitiesListener listener : userSpecificListeners) {
            try {
                listener.entityCapabilitiesChanged(entity, updatedEntityCapabilities, featuresAdded, featuresRemoved, identitiesAdded, identitiesRemoved);
            } catch (Exception e) {
                Log.warn("An exception occurred while dispatching entity capabilities changed event for entity '{}' to listener '{}'.", entity, listener, e);
            }
        }
    }

    @Override
    public void userDeleting(User user, Map<String, Object> params) {
        // Delete this user's association in entityCapabilitiesUserMap.
        final JID bareJid = XMPPServer.getInstance().createJID(user.getUsername(), null, true);

        final Set<String> deletedUserVerHashes = new HashSet<>();

        // Remember: Caches are not regular maps. The EntrySet is immutable.
        // We'll first find the keys, then remove them in a separate call.
        final Lock lock = entityCapabilitiesUserMap.getLock(bareJid);
        lock.lock();
        try {
            // Iterating over the entire set is not ideal from a performance perspective. Note that this is a
            // local cache. Things would have been much worse if this had been a clustered cache.
            final Set<JID> jidsToRemove = entityCapabilitiesUserMap.keySet().stream()
                .filter(jid -> jid.asBareJID().equals(bareJid))
                .collect(Collectors.toSet());

            for (final JID jidToRemove : jidsToRemove) {
                final String removed = entityCapabilitiesUserMap.remove(jidToRemove);
                if (removed != null) {
                    deletedUserVerHashes.add(removed);
                }
            }
        } finally {
            lock.unlock();
        }

        // If there are no other references to the deleted user's 'ver' hash,
        // it is safe to remove that 'ver' hash's associated entity
        // capabilities from the entityCapabilitiesMap cache.
        deletedUserVerHashes.forEach( this::checkObsolete );
    }

    /**
     * Verifies if the provided 'ver' hash is used for any user. If not, the cache entry
     * containing the entity capabilities are removed from the cache.
     *
     * @param verHash an 'ver' hash (cannot be null).
     */
    protected void checkObsolete( String verHash ) {
        if ( entityCapabilitiesUserMap.containsValue( verHash ) )
        {
            return;
        }

        entityCapabilitiesMap.remove( verHash );
    }

    @Override
    public void userCreated(User user, Map<String, Object> params) {
        // Do nothing.
    }

    @Override
    public void userModified(User user, Map<String, Object> params) {
        // Do nothing.
    }

    /**
     * Returns the 'ver' hash for this server, returning capabilities that are available to anyone (including anonymous
     * users)
     *
     * @return A 'ver' hash, or null if none could be generated.
     */
    public static String getLocalDomainVerHash() {
        return getLocalDomainVerHash(null);
    }

    /**
     * Returns the 'ver' hash for this server, returning capabilities that are avilable to the user identified by the
     * provided username.
     *
     * @param username user for which to return capabilities.
     * @return A 'ver' hash, or null if none could be generated.
     */
    public static String getLocalDomainVerHash(final String username)
    {
        // TODO Cache results to increase performance.
        final IQ discoInfoRequest = new IQ( IQ.Type.get );
        if (username != null) {
            // Needed to get user-specific capabilities (which may differ for users that are or are not authenticated, for example).
            discoInfoRequest.setFrom(XMPPServer.getInstance().createJID(username, null));
        }
        discoInfoRequest.setChildElement( "query", "http://jabber.org/protocol/disco#info" );
        final IQ discoInfoResponse = XMPPServer.getInstance().getIQDiscoInfoHandler().handleIQ( discoInfoRequest );
        if ( discoInfoResponse.getType() == IQ.Type.result )
        {
            return EntityCapabilitiesManager.generateVerHash( discoInfoResponse, "SHA-1" );
        }
        return null;
    }

    @VisibleForTesting
    void clearCaches()
    {
        entityCapabilitiesMap.clear();
        entityCapabilitiesUserMap.clear();
        verAttributes.clear();
        capabilitiesBeingUpdated.clear();
        pendingVerAttributes.clear();
    }

    @Override
    public Iterator<String> getFeatures()
    {
        return Collections.singletonList(NAMESPACE).iterator();
    }
}
