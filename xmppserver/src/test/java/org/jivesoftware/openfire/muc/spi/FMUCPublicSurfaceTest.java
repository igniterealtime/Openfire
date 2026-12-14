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
package org.jivesoftware.openfire.muc.spi;

import org.jivesoftware.openfire.muc.HistoryStrategy;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MUCRoomHistory;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the public and protected members through which plugins and other callers can reach federated group
 * chat (XEP-0289) are those that the FMUC profile lists in its section "Plugins and other callers", so that every
 * change to them is listed as an API change (ADR-010) rather than found by a plugin at run time.
 *
 * The members compared are those of every public class in the packages {@code org.jivesoftware.openfire.muc} and
 * {@code org.jivesoftware.openfire.muc.spi} whose name contains "FMUC" or "Federation", including their public nested
 * classes, and the members of the shared group chat classes ({@link MUCRoom}, {@link MUCOccupant},
 * {@link MUCRoomHistory}, {@link HistoryStrategy}) whose name contains "fmuc" or "federat", in any case.
 *
 * @author Matthew Vivian
 */
public class FMUCPublicSurfaceTest
{
    /**
     * The profile, relative to the module that runs the test.
     */
    private static final Path PROFILE = Paths.get("..", "doc", "plans", "2026-11-28-fmuc-federated-muc-rework.md");

    private static final String SURFACE_START = "<!-- fmuc-public-surface:start -->";
    private static final String SURFACE_END = "<!-- fmuc-public-surface:end -->";
    private static final String REMOVED_START = "<!-- fmuc-removed-or-narrowed:start -->";
    private static final String REMOVED_END = "<!-- fmuc-removed-or-narrowed:end -->";

    private static final List<String> PACKAGES = List.of("org.jivesoftware.openfire.muc", "org.jivesoftware.openfire.muc.spi");

    private static final List<Class<?>> SHARED_CLASSES = List.of(MUCRoom.class, MUCOccupant.class, MUCRoomHistory.class, HistoryStrategy.class);

    private static final Pattern FMUC_CLASS_NAME = Pattern.compile("FMUC|Federation");

    private static final Pattern FMUC_MEMBER_NAME = Pattern.compile("(?i)fmuc|federat");

    @Test
    public void publicMembersAreThoseListed() throws Exception {
        // Arrange
        final Set<String> listed = new TreeSet<>(listIn(SURFACE_START, SURFACE_END));

        // Act
        final Set<String> actual = new TreeSet<>();
        for (final Class<?> type : classesInScope()) {
            actual.addAll(surfaceOf(type, null));
        }
        for (final Class<?> type : SHARED_CLASSES) {
            actual.addAll(surfaceOf(type, FMUC_MEMBER_NAME));
        }

        // Assert
        final Set<String> unlisted = new TreeSet<>(actual);
        unlisted.removeAll(listed);
        final Set<String> absent = new TreeSet<>(listed);
        absent.removeAll(actual);
        assertEquals(Set.of(), unlisted, "every public or protected FMUC member must be listed in the profile, so that a change to it is listed as an API change");
        assertEquals(Set.of(), absent, "every FMUC member that the profile lists as public must exist and be public or protected");
    }

    @Test
    public void removedAndNarrowedMembersAreNotReachable() throws Exception {
        // Arrange
        final List<String> listed = listIn(REMOVED_START, REMOVED_END);
        assertFalse(listed.isEmpty(), "the profile must list the members that were removed or narrowed");

        // Act
        final List<String> reachable = new ArrayList<>();
        for (final String entry : listed) {
            final int hash = entry.indexOf('#');
            final String className = hash < 0 ? entry : entry.substring(0, hash);
            final Class<?> type = find(className);
            if (type == null || !isReachable(type)) {
                continue; // The class is gone, or not reachable, and its members with it.
            }
            if (hash >= 0 && surfaceOf(type, null).contains(entry)) {
                reachable.add(entry);
            } else if (hash < 0) {
                reachable.add(entry);
            }
        }

        // Assert
        assertEquals(List.of(), reachable, "a member that the profile lists as removed or narrowed must not be public or protected");
    }

    @Test
    public void serverSwitchKeepsItsKeyAndDefault() {
        // Act
        final String key = FMUCServiceCoordinator.FMUC_ENABLED.getKey();
        final Boolean defaultValue = FMUCServiceCoordinator.FMUC_ENABLED.getDefaultValue();

        // Assert
        assertEquals("xmpp.muc.room.fmuc.enabled", key, "the server-wide switch must keep the key under which an administrator stored it");
        assertEquals(Boolean.FALSE, defaultValue, "the server-wide switch must stay off by default");
    }

    /**
     * Reads the entries of a fenced block between two markers in the profile: one entry on each line.
     */
    private static List<String> listIn(final String start, final String end) throws IOException {
        assertTrue(Files.isRegularFile(PROFILE), "the profile must be at " + PROFILE.toAbsolutePath());
        final List<String> lines = Files.readAllLines(PROFILE);
        final int from = lines.indexOf(start);
        final int to = lines.indexOf(end);
        assertTrue(from >= 0 && to > from, "the profile must mark its list with " + start + " and " + end);
        return lines.subList(from + 1, to).stream()
            .map(String::trim)
            .filter(line -> !line.isEmpty() && !line.startsWith("```"))
            .collect(Collectors.toList());
    }

    /**
     * Returns the public classes of the two packages whose name names FMUC or a federation.
     */
    private static List<Class<?>> classesInScope() throws URISyntaxException, IOException, ClassNotFoundException {
        final Path root = Paths.get(MUCRoom.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        final List<Class<?>> result = new ArrayList<>();
        for (final String pkg : PACKAGES) {
            final Path dir = root.resolve(pkg.replace('.', '/'));
            try (Stream<Path> files = Files.list(dir)) {
                for (final Path file : files.sorted().toList()) {
                    final String name = file.getFileName().toString();
                    if (!name.endsWith(".class") || name.contains("$")) {
                        continue;
                    }
                    final String simple = name.substring(0, name.length() - ".class".length());
                    if (!FMUC_CLASS_NAME.matcher(simple).find()) {
                        continue;
                    }
                    final Class<?> type = Class.forName(pkg + "." + simple, false, FMUCPublicSurfaceTest.class.getClassLoader());
                    if (Modifier.isPublic(type.getModifiers())) {
                        result.add(type);
                    }
                }
            }
        }
        return result;
    }

    /**
     * Returns the public and protected members that a type declares, with those of its public and protected nested
     * classes, each as {@code Type#name(ParameterTypes)} for a method, {@code Type#new(ParameterTypes)} for a
     * constructor, {@code Type#NAME} for a field and {@code Type} for the type itself.
     *
     * @param filter when not null, only members whose name it finds are returned, and not the type itself.
     */
    private static Set<String> surfaceOf(final Class<?> type, final Pattern filter) {
        final Set<String> result = new TreeSet<>();
        final String name = nameOf(type);
        if (filter == null) {
            result.add(name);
        }
        for (final Constructor<?> constructor : type.getDeclaredConstructors()) {
            if (reachable(constructor.getModifiers()) && !constructor.isSynthetic() && filter == null && !type.isEnum()) {
                result.add(name + "#new(" + parameters(constructor) + ")");
            }
        }
        for (final Method method : type.getDeclaredMethods()) {
            if (!reachable(method.getModifiers()) || method.isSynthetic() || method.isBridge()) {
                continue;
            }
            if (type.isEnum() && (method.getName().equals("values") || method.getName().equals("valueOf"))) {
                continue;
            }
            if (filter == null || filter.matcher(method.getName()).find()) {
                result.add(name + "#" + method.getName() + "(" + parameters(method) + ")");
            }
        }
        for (final Field field : type.getDeclaredFields()) {
            if (reachable(field.getModifiers()) && !field.isSynthetic() && (filter == null || filter.matcher(field.getName()).find())) {
                result.add(name + "#" + field.getName());
            }
        }
        if (filter == null) {
            for (final Class<?> nested : type.getDeclaredClasses()) {
                if (reachable(nested.getModifiers())) {
                    result.addAll(surfaceOf(nested, null));
                }
            }
        }
        return result;
    }

    private static boolean reachable(final int modifiers) {
        return Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers);
    }

    private static boolean isReachable(final Class<?> type) {
        for (Class<?> t = type; t != null; t = t.getEnclosingClass()) {
            if (!reachable(t.getModifiers())) {
                return false;
            }
        }
        return true;
    }

    private static String nameOf(final Class<?> type) {
        return type.getEnclosingClass() == null ? type.getSimpleName() : nameOf(type.getEnclosingClass()) + "." + type.getSimpleName();
    }

    private static String parameters(final Executable executable) {
        return Arrays.stream(executable.getParameterTypes()).map(Class::getSimpleName).collect(Collectors.joining(","));
    }

    /**
     * Finds a class of the two packages by its name as the profile writes it ({@code Outer.Inner} for a nested class).
     */
    private static Class<?> find(final String name) {
        for (final String pkg : PACKAGES) {
            try {
                return Class.forName(pkg + "." + name.replace('.', '$'), false, FMUCPublicSurfaceTest.class.getClassLoader());
            } catch (final ClassNotFoundException e) {
                // Try the next package.
            }
        }
        return null;
    }
}
