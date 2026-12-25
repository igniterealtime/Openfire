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
package org.jivesoftware.openfire;

import org.dom4j.Element;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.session.ConnectionSettings;
import org.jivesoftware.util.JiveGlobals;
import org.jivesoftware.util.cache.Cache;
import org.jivesoftware.util.cache.CacheFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Verifies multicast delivery when a sender's session ends during local delivery.
 *
 * @author Ignite Realtime Foundation
 */
public class MulticastRouterTest
{
    private static final String REMOTE_DOMAIN = "remote.example";
    private static final JID SENDER = new JID("sender", Fixtures.XMPP_DOMAIN, "resource");
    private static final JID LOCAL = new JID("local", Fixtures.XMPP_DOMAIN, null);
    private static final JID REMOTE = new JID("remote", REMOTE_DOMAIN, null);

    private MulticastRouter multicastRouter;
    private PacketRouter packetRouter;
    private IQRouter iqRouter;
    private SessionManager sessionManager;
    private XMPPServer server;

    @BeforeAll
    public static void setUpClass() throws Exception
    {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @BeforeEach
    public void setUp()
    {
        CacheFactory.createCache("Multicast Service").clear();
        server = Fixtures.mockXMPPServer();
        packetRouter = mock(PacketRouter.class);
        iqRouter = mock(IQRouter.class);
        sessionManager = mock(SessionManager.class);
        doReturn(packetRouter).when(server).getPacketRouter();
        doReturn(iqRouter).when(server).getIQRouter();
        doReturn(sessionManager).when(server).getSessionManager();
        doAnswer(invocation -> !Fixtures.XMPP_DOMAIN.equals(((JID) invocation.getArgument(0)).getDomain()))
            .when(server).isRemote(any(JID.class));
        multicastRouter = new MulticastRouter();
        multicastRouter.initialize(server);
    }

    @AfterEach
    public void tearDown()
    {
        CacheFactory.createCache("Multicast Service").clear();
        Fixtures.clearExistingProperties();
    }

    @ParameterizedTest
    @CsvSource({"true, false", "true, true", "false, false", "false, true"})
    public void remoteDeliveryRetainsAcceptanceTimeAnonymousRestriction(final boolean anonymous, final boolean allowOutbound)
    {
        JiveGlobals.setProperty(ConnectionSettings.Server.ALLOW_ANONYMOUS_OUTBOUND_DATA, Boolean.toString(allowOutbound));
        final AtomicBoolean sessionExists = new AtomicBoolean(true);
        when(sessionManager.isAnonymousClientSession(SENDER)).thenAnswer(invocation -> anonymous && sessionExists.get());
        final List<JID> deliveries = new ArrayList<>();
        doAnswer(invocation -> {
            final Packet packet = invocation.getArgument(0);
            deliveries.add(packet.getTo());
            if (LOCAL.equals(packet.getTo())) {
                sessionExists.set(false);
            }
            return null;
        }).when(packetRouter).route(any(Packet.class));

        final Message message = new Message();
        message.setFrom(SENDER);
        final Element addresses = message.addChildElement("addresses", "http://jabber.org/protocol/address");
        addresses.addElement("address").addAttribute("type", "to").addAttribute("jid", LOCAL.toString());
        addresses.addElement("address").addAttribute("type", "to").addAttribute("jid", REMOTE.toString());
        // A remote domain can contain the local domain as a prefix.
        final JID deceptiveRemote = new JID("remote", Fixtures.XMPP_DOMAIN + ".remote.example", null);
        addresses.addElement("address").addAttribute("type", "to").addAttribute("jid", deceptiveRemote.toString());

        multicastRouter.route(message);

        assertTrue(deliveries.contains(LOCAL), "Local delivery must proceed before the session is removed.");
        assertFalse(sessionExists.get(), "The sender's session must be removed during local delivery.");
        if (anonymous && !allowOutbound) {
            assertEquals(List.of(LOCAL), deliveries, "A restricted anonymous sender must not reach either remote domain.");
            verify(iqRouter, never().description("Restricted anonymous multicast must not start remote discovery.")).route(any(IQ.class));
        } else {
            verify(iqRouter, atLeastOnce().description("Permitted remote multicast must start discovery.")).route(any(IQ.class));
            final IQ answer = new IQ(IQ.Type.result);
            answer.setFrom(REMOTE_DOMAIN);
            answer.setChildElement("query", "http://jabber.org/protocol/disco#info")
                .addElement("feature").addAttribute("var", "http://jabber.org/protocol/address");
            multicastRouter.receivedAnswer(answer);
            assertTrue(deliveries.contains(new JID(REMOTE_DOMAIN)), "Permitted multicast must reach the remote service after the session ends.");
        }
    }

    @Test
    public void restrictedAnonymousSenderCanStillReachLocalComponent()
    {
        final String componentDomain = "conference." + Fixtures.XMPP_DOMAIN;
        final JID componentRecipient = new JID("room", componentDomain, null);
        doReturn(false).when(server).isRemote(componentRecipient);
        doReturn(false).when(server).isRemote(new JID(componentDomain));
        when(sessionManager.isAnonymousClientSession(SENDER)).thenReturn(true);
        final List<JID> deliveries = new ArrayList<>();
        doAnswer(invocation -> {
            deliveries.add(((Packet) invocation.getArgument(0)).getTo());
            return null;
        }).when(packetRouter).route(any(Packet.class));
        final Message message = new Message();
        message.setFrom(SENDER);
        message.addChildElement("addresses", "http://jabber.org/protocol/address")
            .addElement("address").addAttribute("type", "to").addAttribute("jid", componentRecipient.toString());

        multicastRouter.route(message);
        final IQ answer = new IQ(IQ.Type.result);
        answer.setFrom(componentDomain);
        answer.setChildElement("query", "http://jabber.org/protocol/disco#info")
            .addElement("feature").addAttribute("var", "http://jabber.org/protocol/address");
        multicastRouter.receivedAnswer(answer);

        assertEquals(List.of(new JID(componentDomain)), deliveries, "A local component must remain reachable by a restricted anonymous sender.");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void restrictedAnonymousSenderCannotReachRemoteServiceAfterLocalDelivery(final boolean multicastService)
    {
        final String componentDomain = "conference." + Fixtures.XMPP_DOMAIN;
        final JID componentRecipient = new JID("room", componentDomain, null);
        final AtomicBoolean componentLocal = new AtomicBoolean(true);
        doAnswer(invocation -> !componentLocal.get()).when(server).isRemote(componentRecipient);
        when(sessionManager.isAnonymousClientSession(SENDER)).thenAnswer(invocation -> componentLocal.get());
        final Cache<String, String> cache = CacheFactory.createCache("Multicast Service");
        cache.put(componentDomain, multicastService ? REMOTE_DOMAIN : "");
        final List<JID> deliveries = new ArrayList<>();
        doAnswer(invocation -> {
            final JID recipient = ((Packet) invocation.getArgument(0)).getTo();
            deliveries.add(recipient);
            if (LOCAL.equals(recipient)) {
                componentLocal.set(false);
            }
            return null;
        }).when(packetRouter).route(any(Packet.class));
        final Message message = new Message();
        message.setFrom(SENDER);
        final Element addresses = message.addChildElement("addresses", "http://jabber.org/protocol/address");
        addresses.addElement("address").addAttribute("type", "to").addAttribute("jid", LOCAL.toString());
        addresses.addElement("address").addAttribute("type", "to").addAttribute("jid", componentRecipient.toString());

        multicastRouter.route(message);

        assertEquals(List.of(LOCAL), deliveries, "The acceptance-time restriction must apply to the discovered service and fallback recipients.");
    }
}
