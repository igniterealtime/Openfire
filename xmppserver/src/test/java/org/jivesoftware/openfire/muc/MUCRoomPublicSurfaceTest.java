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
package org.jivesoftware.openfire.muc;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that a room offers no public way into federated group chat (XEP-0289): no caller reaches FMUC through the
 * room, and the operations that FMUC performs on a room (admitting, updating, renaming and removing the occupants that
 * another node announces, and applying what another node sends) are not public methods of the room. FMUC performs
 * them through one class in the room's package.
 *
 * @author Matthew Vivian
 */
public class MUCRoomPublicSurfaceTest
{
    /**
     * The operations that FMUC performs on a room.
     */
    private static final Set<String> FMUC_OPERATIONS = Set.of(
        "admitRemoteOccupant",
        "updateRemoteOccupant",
        "removeRemoteOccupant",
        "renameRemoteOccupant",
        "removeLocalOccupantForConflict",
        "deliverFederatedPrivateMessage",
        "applyFederatedSubject",
        "applyFederatedJoinSubject",
        "restampFederatedSubject",
        "mergeFederatedHistory");

    @Test
    public void roomHasNoPublicFmucOperations() {
        // Arrange
        final Method[] declared = MUCRoom.class.getDeclaredMethods();

        // Act
        final List<String> publicFmucMethods = Arrays.stream(declared)
            .filter(method -> Modifier.isPublic(method.getModifiers()))
            .map(Method::getName)
            .filter(name -> name.equals("getFmucHandler") || FMUC_OPERATIONS.contains(name))
            .distinct()
            .sorted()
            .toList();

        // Assert
        assertEquals(List.of(), publicFmucMethods, "a room must offer neither its FMUC handler nor the operations that FMUC performs on it as public methods");
    }
}
