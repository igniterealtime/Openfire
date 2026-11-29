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
package org.jivesoftware.openfire.commands;

import org.dom4j.Element;
import org.jivesoftware.Fixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.PacketError;

import javax.annotation.Nonnull;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests that verify the implementation of {@link AdHocCommandManager}.
 *
 * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3450">OF-3450</a>
 */
public class AdHocCommandManagerTest
{
    private static final String NAMESPACE = "http://jabber.org/protocol/commands";
    private static final JID OWNER = new JID("admin", "example.org", "desktop");

    private AdHocCommandManager manager;
    private TestCommand command;

    /**
     * Sets up an Openfire home directory and disables database persistence, so that configuration can be read.
     */
    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    /**
     * Creates a command manager that offers one command with a single stage.
     */
    @BeforeEach
    public void setUp() {
        manager = new AdHocCommandManager();
        command = new TestCommand();
        manager.addCommand(command);
    }

    /**
     * Removes any configuration that a test changed.
     */
    @AfterEach
    public void tearDown() {
        manager.stop();
        Fixtures.clearExistingProperties();
    }

    /**
     * Verifies that the owner of a command session can complete it while it still has permission to execute the
     * command.
     */
    @Test
    public void testOwnerWithPermissionCanComplete() {
        // Setup test fixture.
        final String sessionId = start();

        // Execute system under test.
        final IQ result = manager.process(createContinueRequest(OWNER, sessionId, "complete"));

        // Verify result.
        assertEquals(IQ.Type.result, result.getType(), "The owner of a command session that still has permission should be able to complete the command.");
        assertTrue(command.executed, "The command should have been executed when its owner completed the session.");
    }

    /**
     * Verifies that a command session cannot be completed by its owner after the owner's permission to execute the
     * command was revoked.
     */
    @Test
    public void testOwnerWithRevokedPermissionCannotComplete() {
        // Setup test fixture.
        final String sessionId = start();
        command.permitted = false;

        // Execute system under test.
        final IQ result = manager.process(createContinueRequest(OWNER, sessionId, "complete"));

        // Verify result.
        assertEquals(IQ.Type.error, result.getType(), "A command session should not be completed after the permission of its owner was revoked.");
        assertEquals(PacketError.Condition.forbidden, result.getError().getCondition(), "Completing a command session after permission was revoked should be refused with 'forbidden'.");
        assertFalse(command.executed, "The command should not have been executed after the permission of the session owner was revoked.");
    }

    /**
     * Verifies that a command session that was refused because its owner lost permission is released, so that it no
     * longer counts towards the owner's limit of simultaneous sessions, even when permission is restored afterwards.
     */
    @Test
    public void testSessionReleasedAfterPermissionRevoked() {
        // Setup test fixture.
        final String sessionId = start();
        command.permitted = false;
        manager.process(createContinueRequest(OWNER, sessionId, "complete"));
        command.permitted = true;

        // Execute system under test.
        final IQ result = manager.process(createContinueRequest(OWNER, sessionId, "complete"));

        // Verify result.
        assertEquals(IQ.Type.error, result.getType(), "A command session that was refused after its owner lost permission should not be usable any more.");
        assertEquals(PacketError.Condition.bad_request, result.getError().getCondition(), "A released command session should be reported as unknown ('bad-request').");
        assertFalse(command.executed, "The command should not have been executed using a released session.");
    }

    /**
     * Verifies that a command session is released when its owner tries to use it after the command was removed, so
     * that it does not stay behind when the command is added again later.
     */
    @Test
    public void testSessionReleasedAfterCommandRemoved() {
        // Setup test fixture.
        final String sessionId = start();
        manager.removeCommand(command);
        final IQ refused = manager.process(createContinueRequest(OWNER, sessionId, "complete"));
        manager.addCommand(command);

        // Execute system under test.
        final IQ result = manager.process(createContinueRequest(OWNER, sessionId, "complete"));

        // Verify result.
        assertEquals(PacketError.Condition.forbidden, refused.getError().getCondition(), "Continuing a command session after its command was removed should be refused with 'forbidden'.");
        assertEquals(IQ.Type.error, result.getType(), "A command session that was refused after its command was removed should not be usable any more.");
        assertEquals(PacketError.Condition.bad_request, result.getError().getCondition(), "A released command session should be reported as unknown ('bad-request').");
        assertFalse(command.executed, "The command should not have been executed using a released session.");
    }

    /**
     * Verifies that a command session cannot be completed by an entity other than the one that started it, even when
     * that entity has permission to execute the command, and that the owner can still complete it afterwards.
     */
    @Test
    public void testOtherEntityCannotComplete() {
        // Setup test fixture.
        final String sessionId = start();
        final JID other = new JID("someone", "example.org", "laptop");

        // Execute system under test.
        final IQ result = manager.process(createContinueRequest(other, sessionId, "complete"));

        // Verify result.
        assertEquals(IQ.Type.error, result.getType(), "A command session should not be completed by an entity other than its owner.");
        assertEquals(PacketError.Condition.forbidden, result.getError().getCondition(), "Completing another entity's command session should be refused with 'forbidden'.");
        assertFalse(command.executed, "The command should not have been executed by an entity other than the session owner.");
        assertEquals(IQ.Type.result, manager.process(createContinueRequest(OWNER, sessionId, "complete")).getType(), "A refused attempt by another entity should not prevent the owner from completing its session.");
    }

    /**
     * Starts a command session as the owner, and returns its session ID.
     */
    private String start() {
        final IQ request = new IQ(IQ.Type.set);
        request.setFrom(OWNER);
        request.setTo(new JID(null, "example.org", null));
        request.setChildElement("command", NAMESPACE).addAttribute("node", TestCommand.CODE);
        final IQ result = manager.process(request);
        assertEquals(IQ.Type.result, result.getType(), "Starting the command session should succeed (test fixture setup).");
        return result.getChildElement().attributeValue("sessionid");
    }

    /**
     * Creates a request that continues a command session with the provided action.
     */
    private static IQ createContinueRequest(final JID from, final String sessionId, final String action) {
        final IQ request = new IQ(IQ.Type.set);
        request.setFrom(from);
        request.setTo(new JID(null, "example.org", null));
        final Element command = request.setChildElement("command", NAMESPACE);
        command.addAttribute("node", TestCommand.CODE);
        command.addAttribute("sessionid", sessionId);
        command.addAttribute("action", action);
        return request;
    }

    /**
     * A command with one stage, of which the permission check can be controlled by the test.
     */
    private static class TestCommand extends AdHocCommand
    {
        static final String CODE = "urn:example:unittest:command";

        boolean permitted = true;
        boolean executed = false;

        @Override
        public boolean hasPermission(final JID requester) {
            return permitted;
        }

        @Override
        public String getCode() {
            return CODE;
        }

        @Override
        public String getDefaultLabel() {
            return "Unit test command";
        }

        @Override
        public int getMaxStages(@Nonnull final SessionData data) {
            return 1;
        }

        @Override
        public void execute(@Nonnull final SessionData data, final Element command) {
            executed = true;
        }

        @Override
        protected void addStageInformation(@Nonnull final SessionData data, final Element command) {
            // This command has no data form.
        }

        @Override
        protected List<Action> getActions(@Nonnull final SessionData data) {
            return List.of(Action.complete);
        }

        @Override
        protected Action getExecuteAction(@Nonnull final SessionData data) {
            return Action.complete;
        }
    }
}
