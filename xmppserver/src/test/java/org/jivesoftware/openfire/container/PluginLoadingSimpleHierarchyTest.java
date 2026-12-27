/*
 * Copyright (C) 2025-2026 Ignite Realtime Foundation. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jivesoftware.openfire.container;

import com.sun.management.HotSpotDiagnosticMXBean;
import org.jivesoftware.Fixtures;
import org.jivesoftware.openfire.XMPPServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Tests that verify the functionality of {@link PluginManager}, particularly in regard to loading and unloading of
 * plugins.
 *
 * These tests operate on single plugins, or plugins that exist in a small hierarchy (a parent/child, or parent with two
 * children).
 *
 * @author Guus der Kinderen, guus@goodbytes.nl
 */
@ExtendWith(MockitoExtension.class)
public class PluginLoadingSimpleHierarchyTest
{
    /**
     * The system-under-test. A new instance is created before each test starts.
     */
    private PluginManager pluginManager;

    /**
     * The directory used as the base directory for the plugin manager. This is recreated to a new, empty directory
     * before each test starts.
     */
    private Path tempPluginDirectory;

    /**
     * Records the time when a plugin, identified by its canonical name, was last installed.
     */
    private final Map<String, Instant> lastInstallTimes = new HashMap<>();

    /**
     * Records the time when a plugin, identified by its canonical name, was last installed.
     */
    private final Map<String, Instant> lastDestroyTimes = new HashMap<>();

    @BeforeAll
    public static void setUpClass() throws Exception {
        Fixtures.reconfigureOpenfireHome();
        Fixtures.disableDatabasePersistence();
    }

    @BeforeEach
    public void setUp() throws IOException
    {
        // Speed up tests by reducing default timeouts.
        PluginManager.PLUGIN_DIRECTORY_DESTROY_DELAY.setValue(Duration.ofMillis(500));
        PluginManager.PLUGIN_DIRECTORY_DESTROY_TIMEOUT.setValue(Duration.ofMillis(5000));

        // Create a new, empty directory to be used as the base directory for the plugin manager.
        tempPluginDirectory = Files.createTempDirectory("openfire-unittest-pluginloading");
        tempPluginDirectory.toFile().deleteOnExit();

        // Create a new instance of the plugin manager.
        pluginManager = new PluginManager(tempPluginDirectory);

        // Set up listeners to be able to track if (and when) a plugin is installed/removed.
        lastInstallTimes.clear();
        lastDestroyTimes.clear();
        pluginManager.addPluginListener(new PluginListener()
        {
            @Override
            public void pluginCreated(String pluginName, Plugin plugin)
            {
                lastInstallTimes.put(pluginName, Instant.now());
            }

            @Override
            public void pluginDestroyed(String pluginName, Plugin plugin)
            {
                lastDestroyTimes.put(pluginName, Instant.now());
            }
        });
        pluginManager.start();

        // Mock the XMPPServer instance so that it returns our system-under-test.
        final XMPPServer mockServer = Fixtures.mockXMPPServer();
        Mockito.doReturn(pluginManager).when(mockServer).getPluginManager();
        //noinspection deprecation
        XMPPServer.setInstance(mockServer);
    }

    @AfterEach
    public void tearDown() throws IOException
    {
        // Tear down the system-under-test
        pluginManager.shutdown();

        // Delete the temporary directory used as the plugin-dir.
        if (tempPluginDirectory != null) {
            try (final Stream<Path> paths = Files.walk(tempPluginDirectory)) {
                paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }

        Fixtures.clearExistingProperties();
    }

    /**
     * Verifies that a plugin JAR file can be installed.
     */
    @Test
    public void testLoadPlugin() throws Exception
    {
        // Execute system under test.
        final boolean result = installPlugin("node_a");

        // Verify results.
        assertTrue(pluginManager.isInstalled("node_a"), "Expected the 'plugins' directory to contain the plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a"), "An instance of the plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
        assertTrue(result, "Expected the plugin manager to report success after installation (but it did not).");
    }

    /**
     * Verifies that a plugin can be deleted.
     */
    @Test
    public void testDeletePlugin() throws Exception
    {
        // Setup test fixture.
        if (!installPlugin("node_a")) {
            fail("Unable to execute test: the plugin (that is to be deleted as part of this test) could not be installed during the test fixture setup.");
        }

        // Execute system under test.
        pluginManager.deletePlugin("node_a");

        // Verify results.
        assertFalse(pluginManager.isLoaded("node_a"), "An instance of the plugin's class file is no longer expected to be registered with the plugin manager (but it is).");
        assertFalse(pluginManager.isExtracted("node_a"), "Expected the 'plugins' directory to no longer contain a subdirectory that matches the canonical name of the plugin (but it does).");
        assertFalse(pluginManager.isInstalled("node_a"), "Expected the 'plugins' directory to no longer contain the plugin jar file (but it does).");
    }

    /**
     * Verifies that a plugin JAR file can be reloaded.
     */
    @Test
    public void testReloadPlugin() throws Exception
    {
        // Setup test fixture.
        if (!installPlugin("node_a")) {
            fail("Unable to execute test: the plugin (that is to be reloaded as part of this test) could not be installed during the test fixture setup.");
        }
        final Instant installTime = getLastInstallTime("node_a");
        Thread.sleep(1); // Ensure that, upon reinstall, the 'last install time' is different.

        // Execute system under test.
        final boolean result = pluginManager.reloadPlugin("node_a", true);

        // Verify results.
        assertTrue(result, "Expected the plugin manager to report success after reloading (but it did not).");
        final Instant reloadTime = getLastInstallTime("node_a");
        assertTrue(reloadTime.isAfter(installTime), "Expected the plugin to have been re-installed (but it was not).");
        assertTrue(pluginManager.isInstalled("node_a"), "Expected the 'plugins' directory to contain the plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a"), "An instance of the plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
    }

    /**
     * Verifies that a plugin JAR file cannot be fully installed when its designated parent plugin is not installed.
     */
    @Test
    public void testLoadChildWithoutParentPlugin() throws Exception
    {
        // Execute system under test.
        installPlugin("node_a_b");

        // Verify results.
        assertFalse(pluginManager.isLoaded("node_a_b"), "An instance of the plugin's class file is not expected to be registered with the plugin manager (but it is).");
        // TODO Do we care about the plugin being extracted? Maybe just remove this line? assertTrueOrFalse(pluginManager.isExtracted("node_a_b")");
        assertTrue(pluginManager.isInstalled("node_a_b"), "Expected the 'plugins' directory to contain the plugin jar file (but it does not) even if it cannot be loaded (it should be present in case the parent plugin gets installed immediately afterwards).");
    }

    /**
     * Verifies that a child plugin JAR file can be fully installed when its designated parent plugin is installed.
     */
    @Test
    public void testLoadChildWithParentPlugin() throws Exception
    {
        // Setup test fixture.
        if (!installPlugin("node_a")) {
            fail("Unable to execute test: the parent plugin (of the plugin to be installed as part of this test) could not be installed during the test fixture setup.");
        }
        // Execute system under test.
        final boolean result = installPlugin("node_a_b");

        // Verify results.
        assertTrue(pluginManager.isInstalled("node_a_b"), "Expected the 'plugins' directory to contain the child plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a_b"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the child plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a_b"), "An instance of the child plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
        assertTrue(result, "Expected the plugin manager to report success after installation (but it did not).");
    }

    /**
     * Verifies that a child plugin can be deleted, while the parent plugin remains installed (which may mean it gets
     * reinstalled/reloaded automatically).
     */
    @Test
    public void testDeleteChildWithParentPlugin() throws Exception
    {
        // Setup test fixture.
        if (!installPlugin("node_a")) {
            fail("Unable to execute test: the parent plugin (of the plugin to be deleted as part of this test) could not be installed during the test fixture setup.");
        }
        if (!installPlugin("node_a_b")) {
            fail("Unable to execute test: the child plugin (that is to be deleted as part of this test) could not be installed during the test fixture setup.");
        }

        // Execute system under test.
        pluginManager.deletePlugin("node_a_b");

        // Verify results.
        assertFalse(pluginManager.isLoaded("node_a_b"), "An instance of the child plugin's class file is no longer expected to be registered with the plugin manager (but it is).");
        assertFalse(pluginManager.isExtracted("node_a_b"), "Expected the 'plugins' directory to no longer contain a subdirectory that matches the canonical name of the child plugin (but it does).");
        assertFalse(pluginManager.isInstalled("node_a_b"), "Expected the 'plugins' directory to no longer contain the child plugin jar file (but it does).");
        assertTrue(pluginManager.isInstalled("node_a"), "Expected the 'plugins' directory to contain the parent plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the parent plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a"), "An instance of the parent plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
    }

    /**
     * Verifies that a child plugin JAR file can be fully reloaded when its designated parent plugin is installed.
     */
    @Test
    public void testReloadChildWithParentPlugin() throws Exception
    {
        // Setup test fixture.
        if (!installPlugin("node_a")) {
            fail("Unable to execute test: the parent plugin (of the plugin to be reloaded as part of this test) could not be installed during the test fixture setup.");
        }
        if (!installPlugin("node_a_b")) {
            fail("Unable to execute test: the child plugin (that is to be reloaded as part of this test) could not be installed during the test fixture setup.");
        }
        final Instant installTime = getLastInstallTime("node_a_b");
        Thread.sleep(1); // Ensure that, upon reinstall, the 'last install time' is different.

        // Execute system under test.
        final boolean result = pluginManager.reloadPlugin("node_a_b", true);

        // Verify results.
        assertTrue(result, "Expected the plugin manager to report success after reloading (but it did not).");
        final Instant reloadTime = getLastInstallTime("node_a_b");
        assertTrue(reloadTime.isAfter(installTime), "Expected the plugin to have been re-installed (but it was not).");
        assertTrue(pluginManager.isInstalled("node_a_b"), "Expected the 'plugins' directory to contain the child plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a_b"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the child plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a_b"), "An instance of the child plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
    }

    /**
     * Verifies that a parent plugin can be deleted, which causes a child plugin to be unloaded too.
     *
     * Note that it is expected that the JAR file of the parent plugin is removed (as the parent is uninstalled) while
     * the JAR file of the child remains. This allows the child to be loaded again when a new parent is installed.
     */
    @Test
    public void testDeleteParentWithChildPlugin() throws Exception
    {
        // Setup test fixture.
        if (!installPlugin("node_a")) {
            fail("Unable to execute test: the parent plugin (that is to be deleted as part of this test) could not be installed during the test fixture setup.");
        }
        if (!installPlugin("node_a_b")) {
            fail("Unable to execute test: the child plugin (of which the parent is to be deleted as part of this test) could not be installed during the test fixture setup.");
        }

        // Execute system under test.
        pluginManager.deletePlugin("node_a");

        // Verify results.
        assertFalse(pluginManager.isLoaded("node_a"), "An instance of the parent plugin's class file is no longer expected to be registered with the plugin manager (but it is).");
        assertFalse(pluginManager.isExtracted("node_a"), "Expected the 'plugins' directory to no longer contain a subdirectory that matches the canonical name of the parent plugin (but it does).");
        assertFalse(pluginManager.isInstalled("node_a"), "Expected the 'plugins' directory to no longer contain the parent plugin jar file (but it does).");

        assertFalse(pluginManager.isLoaded("node_a_b"), "An instance of the child plugin's class file is not expected to be registered with the plugin manager (but it is).");
        // TODO Do we care about the plugin being extracted? Maybe just remove this line? assertTrueOrFalse(pluginManager.isExtracted("node_a_b")");
        assertTrue(pluginManager.isInstalled("node_a_b"), "Expected the 'plugins' directory to contain the child plugin jar file (but it does not) even if it cannot be loaded (it should be present in case the parent plugin gets installed immediately afterwards).");
    }

    /**
     * Verifies that a parent plugin can be fully reloaded which causes a child plugin to remain functional (which may
     * mean it gets reinstalled/reloaded automatically).
     */
    @Test
    public void testReloadParentWithChildPlugin() throws Exception
    {
        // Setup test fixture.
        if (!installPlugin("node_a")) {
            fail("Unable to execute test: the parent plugin (to be reloaded as part of this test) could not be installed during the test fixture setup.");
        }
        if (!installPlugin("node_a_b")) {
            fail("Unable to execute test: the child plugin (of which the parent is to be reloaded as part of this test) could not be installed during the test fixture setup.");
        }
        final Instant installTime = getLastInstallTime("node_a");
        Thread.sleep(1); // Ensure that, upon reinstall, the 'last install time' is different.

        // Execute system under test.
        final boolean result = pluginManager.reloadPlugin("node_a", true);

        // Verify results.
        assertTrue(result, "Expected the plugin manager to report success after reloading (but it did not).");
        final Instant reloadTime = getLastInstallTime("node_a");
        assertTrue(reloadTime.isAfter(installTime), "Expected the plugin to have been re-installed (but it was not).");
        assertTrue(pluginManager.isInstalled("node_a"), "Expected the 'plugins' directory to contain the parent plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the parent plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a"), "An instance of the parent plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
        assertTrue(pluginManager.isInstalled("node_a_b"), "Expected the 'plugins' directory to contain the child plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a_b"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the child plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a_b"), "An instance of the child plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
    }

    /**
     * Verifies that a child plugin can be deleted, while the parent plugin and other child plugins of that parent
     * remain installed (which may mean it gets reinstalled/reloaded automatically).
     */
    @Test
    public void testDeleteChildWithSiblingPlugin() throws Exception
    {
        // Setup test fixture.
        if (!installPlugin("node_a")) {
            fail("Unable to execute test: the parent plugin (of the plugin to be deleted as part of this test) could not be installed during the test fixture setup.");
        }
        if (!installPlugin("node_a_b")) {
            fail("Unable to execute test: a child plugin (that is to be deleted as part of this test) could not be installed during the test fixture setup.");
        }
        if (!installPlugin("node_a_c")) {
            fail("Unable to execute test: a child plugin (that is a sibling of the plugin to be deleted as part of this test) could not be installed during the test fixture setup.");
        }

        // Execute system under test.
        pluginManager.deletePlugin("node_a_b");

        // Verify results.
        assertFalse(pluginManager.isLoaded("node_a_b"), "An instance of the deleted child plugin's class file is no longer expected to be registered with the plugin manager (but it is).");
        assertFalse(pluginManager.isExtracted("node_a_b"), "Expected the 'plugins' directory to no longer contain a subdirectory that matches the canonical name of the deleted child plugin (but it does).");
        assertFalse(pluginManager.isInstalled("node_a_b"), "Expected the 'plugins' directory to no longer contain the deleted child plugin jar file (but it does).");
        assertTrue(pluginManager.isInstalled("node_a"), "Expected the 'plugins' directory to contain the parent plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the parent plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a"), "An instance of the parent plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
        assertTrue(pluginManager.isInstalled("node_a_c"), "Expected the 'plugins' directory to contain the sibling child plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a_c"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the sibling child plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a_c"), "An instance of the sibling child plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
    }

    /**
     * Verifies that a child plugin can be reloaded, while the parent plugin and other child plugins of that parent
     * remain installed (which may mean it gets reinstalled/reloaded automatically).
     */
    @Test
    public void testReloadChildWithSiblingPlugin() throws Exception
    {
        // Setup test fixture.
        if (!installPlugin("node_a")) {
            fail("Unable to execute test: the parent plugin (of the plugin to be reloaded as part of this test) could not be installed during the test fixture setup.");
        }
        if (!installPlugin("node_a_b")) {
            fail("Unable to execute test: a child plugin (that is to be reloaded as part of this test) could not be installed during the test fixture setup.");
        }
        if (!installPlugin("node_a_c")) {
            fail("Unable to execute test: a child plugin (that is a sibling of the plugin to be reloaded as part of this test) could not be installed during the test fixture setup.");
        }
        final Instant installTime = getLastInstallTime("node_a_b");
        Thread.sleep(1); // Ensure that, upon reinstall, the 'last install time' is different.

        // Execute system under test.
        final boolean result = pluginManager.reloadPlugin("node_a_b", true);

        // Verify results.
        assertTrue(result, "Expected the plugin manager to report success after reloading (but it did not).");
        final Instant reloadTime = getLastInstallTime("node_a_b");
        assertTrue(reloadTime.isAfter(installTime), "Expected the plugin to have been re-installed (but it was not).");
        assertTrue(pluginManager.isInstalled("node_a_b"), "Expected the 'plugins' directory to contain the reloaded child plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a_b"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the reloaded child plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a_b"), "An instance of the reloaded child plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
        assertTrue(pluginManager.isInstalled("node_a"), "Expected the 'plugins' directory to contain the parent plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the parent plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a"), "An instance of the parent plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
        assertTrue(pluginManager.isInstalled("node_a_c"), "Expected the 'plugins' directory to contain the sibling child plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a_c"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the sibling child plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a_c"), "An instance of the sibling child plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
    }

    /**
     * Verifies that a reinstalling a deleted parent plugin causes a child plugin (that is not explictly being
     * reinstalled) to be automatically reinstalled too.
     */
    @Test
    public void testRestoreParentWithChildPlugin() throws Exception
    {
        // Setup test fixture.
        if (!installPlugin("node_a")) {
            fail("Unable to execute test: the parent plugin (that is to be reloaded as part of this test) could not be installed during the test fixture setup.");
        }
        if (!installPlugin("node_a_b")) {
            fail("Unable to execute test: the child plugin (of which the parent is to be deleted as part of this test) could not be installed during the test fixture setup.");
        }
        pluginManager.deletePlugin("node_a");

        // Execute system under test.
        final boolean result = installPlugin("node_a");

        // Verify results.
        assertTrue(pluginManager.isInstalled("node_a"), "Expected the 'plugins' directory to contain the (reinstalled) parent plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the (reinstalled) parent plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a"), "An instance of the (reinstalled) parent plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
        assertTrue(result, "Expected the plugin manager to report success after (re)installation of the parent plugin (but it did not).");
        assertTrue(pluginManager.isInstalled("node_a_b"), "Expected the 'plugins' directory to contain the child plugin jar file (but it does not).");
        assertTrue(pluginManager.isExtracted("node_a_b"), "Expected the 'plugins' directory to contain a subdirectory that matches the canonical name of the child plugin (but it does not).");
        assertTrue(pluginManager.isLoaded("node_a_b"), "An instance of the child plugin's class file is expected to have been created and registered with the plugin manager (but it has not).");
    }

    /**
     * Verifies that the class loader of a plugin can be removed from memory as soon as the plugin has been deleted,
     * without waiting for the JVM to start garbage collection by itself.
     */
    @Test
    public void testDeletedPluginClassLoaderIsCollected() throws Exception
    {
        // Setup test fixture.
        assumeFalse(isExplicitGarbageCollectionDeferred(), "This test requires the JVM to run a full garbage collection when asked to, which -XX:+DisableExplicitGC and -XX:+ExplicitGCInvokesConcurrent prevent.");
        if (!installPlugin("node_a")) {
            fail("Unable to execute test: the plugin (that is to be deleted as part of this test) could not be installed during the test fixture setup.");
        }
        final WeakReference<ClassLoader> classLoader = getClassLoaderReference("node_a");

        // Execute system under test.
        pluginManager.deletePlugin("node_a");

        // Verify result.
        assertNull(classLoader.get(), "Expected the class loader of the deleted plugin to have been removed from memory by garbage collection (but it was not).");
    }

    /**
     * Utility method to remove boilerplate code to install a plugin using PluginManager
     *
     * @param canonicalPluginName The name of the plugin that is to be installed. A jar file is expected to exist in <code>/testplugins/NAME.jar</code>
     * @return the result of the invocation of {@link PluginManager#installPlugin(InputStream, String)}
     */
    private boolean installPlugin(final String canonicalPluginName) throws IOException
    {
        final String fileName = canonicalPluginName + ".jar";
        try (final InputStream is = this.getClass().getResourceAsStream("/testplugins/" + fileName)) {
            return pluginManager.installPlugin(is, fileName);
        }
    }

    /**
     * Returns the time that the plugin was installed (reloaded) last.
     *
     * @param canonicalPluginName The name of the plugin that is expected to be installed.
     * @return the time when the plugin was installed.
     */
    private Instant getLastInstallTime(final String canonicalPluginName) throws IOException
    {
        return lastInstallTimes.get(canonicalPluginName);
    }

    /**
     * Returns a weak reference to the class loader of a loaded plugin. Only a weak reference is returned, so that the
     * caller does not keep the class loader in memory.
     *
     * @param canonicalPluginName The name of the plugin that is expected to be loaded.
     * @return a weak reference to the class loader of the plugin.
     */
    private WeakReference<ClassLoader> getClassLoaderReference(final String canonicalPluginName)
    {
        final Plugin plugin = pluginManager.getPluginByCanonicalName(canonicalPluginName).orElseThrow();
        return new WeakReference<>(pluginManager.getPluginClassloader(plugin));
    }

    /**
     * Checks if the JVM is configured to not run a full garbage collection when System.gc() is called, either by
     * ignoring the call or by only starting a concurrent collection.
     *
     * @return true if System.gc() does not complete a full garbage collection before it returns.
     */
    private static boolean isExplicitGarbageCollectionDeferred()
    {
        final HotSpotDiagnosticMXBean hotSpot = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        if (hotSpot != null) {
            try {
                return Boolean.parseBoolean(hotSpot.getVMOption("DisableExplicitGC").getValue())
                    || Boolean.parseBoolean(hotSpot.getVMOption("ExplicitGCInvokesConcurrent").getValue());
            } catch (IllegalArgumentException e) {
                // The JVM does not know these options. Fall back to the command line.
            }
        }
        // Without the effective values, check the command line for the HotSpot spelling of the options.
        final List<String> arguments = ManagementFactory.getRuntimeMXBean().getInputArguments();
        return arguments.contains("-XX:+DisableExplicitGC") || arguments.contains("-XX:+ExplicitGCInvokesConcurrent");
    }
}
