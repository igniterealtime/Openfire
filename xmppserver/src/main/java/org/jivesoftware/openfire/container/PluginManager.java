/*
 * Copyright (C) 2004-2008 Jive Software, 2017-2026 Ignite Realtime Foundation. All rights reserved.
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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.spi.LoggerContext;
import org.dom4j.Attribute;
import org.dom4j.Document;
import org.dom4j.Element;
import org.dom4j.Node;
import org.jivesoftware.admin.AdminConsole;
import org.jivesoftware.database.DbConnectionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nonnull;
import javax.annotation.concurrent.GuardedBy;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.jar.JarFile;
import java.util.zip.ZipException;

/**
 * Manages plugins.
 *
 * The {@code plugins} directory is monitored for any new plugins, and they are dynamically loaded.
 *
 * An instance of this class can be obtained using: {@code XMPPServer.getInstance().getPluginManager()}
 *
 * These states are defined for plugin management:
 * <ul>
 *     <li><em>installed</em> - the plugin archive file is present in the {@code plugins} directory.</li>
 *     <li><em>extracted</em> - the plugin archive file has been extracted.</li>
 *     <li><em>loaded</em> - the plugin has (successfully) been initialized.</li>
 * </ul>
 *
 * Note that an <em>installed</em> plugin is not per definition an <em>extracted</em> plugin, and an extracted
 * plugin is not per definition a <em>loaded</em> plugin.  A plugin that's extracted might, for instance, fail to
 * load, due to restrictions imposed by its {@code minServerVersion} definition.
 *
 * @author Matt Tucker
 * @see Plugin
 * @see org.jivesoftware.openfire.XMPPServer#getPluginManager()
 */
public class PluginManager
{
    private static final Logger Log = LoggerFactory.getLogger( PluginManager.class );

    /**
     * A delay that is observed between the time a plugin's unloading starts, and the plugin directory actually being removed.
     */
    public static final SystemProperty<Duration> PLUGIN_DIRECTORY_DESTROY_DELAY = SystemProperty.Builder.ofType(Duration.class)
        .setKey("plugins.unloading.directory.destroy.delay")
        .setChronoUnit(ChronoUnit.MILLIS)
        .setDefaultValue(Duration.ofSeconds(2))
        .setDynamic(true)
        .setMinValue(Duration.ZERO)
        .build();

    /**
     * The maximum time that Openfire will wait for a plugin directory to be destroyed after the plugin is unloaded.
     */
    public static final SystemProperty<Duration> PLUGIN_DIRECTORY_DESTROY_TIMEOUT = SystemProperty.Builder.ofType(Duration.class)
        .setKey("plugins.unloading.directory.destroy.timeout")
        .setChronoUnit(ChronoUnit.MILLIS)
        .setDefaultValue(Duration.ofSeconds(40))
        .setDynamic(true)
        .setMinValue(Duration.ZERO)
        .build();

    private final Path pluginDirectory;

    /**
     * Plugins that are loaded, mapped by their canonical name.
     */
    @GuardedBy("this")
    private final Map<String, Plugin> pluginsLoaded = new TreeMap<>( String.CASE_INSENSITIVE_ORDER );

    /**
     * The plugin classloader for each loaded plugin.
     */
    @GuardedBy("this")
    private final Map<Plugin, PluginClassLoader> classloaders = new HashMap<>();

    /**
     * The directory in which a plugin is extracted, mapped by canonical name. This collection contains loaded plugins,
     * as well as extracted (but not loaded) plugins.
     *
     * Typically, these directories are subdirectories of {@code plugins}.
     */
    @GuardedBy("this")
    private final Map<String, Path> pluginDirs = new HashMap<>();

    /**
     * Plugin metadata for all extracted plugins, mapped by canonical name.
     */
    @GuardedBy("this")
    private final Map<String, PluginMetadata> pluginMetadata = Collections.synchronizedMap(new TreeMap<>(String.CASE_INSENSITIVE_ORDER));

    @GuardedBy("this")
    private final Map<Plugin, List<String>> parentPluginMap = new HashMap<>();

    @GuardedBy("this")
    private final Map<Plugin, String> childPluginMap = new HashMap<>();

    // CopyOnWriteArraySet is thread safe
    private final Set<PluginListener> pluginListeners = new CopyOnWriteArraySet<>();

    // CopyOnWriteArraySet is thread safe
    private final Set<PluginManagerListener> pluginManagerListeners = new CopyOnWriteArraySet<>();

    @GuardedBy("this")
    private final Map<String, Integer> failureToLoadCount = new HashMap<>();

    @GuardedBy("this")
    private final Map<String, String> lastLoadWarnings = new HashMap<>();

    private final PluginMonitor pluginMonitor;
    private boolean executed = false;

    /**
     * Constructs a new plugin manager.
     *
     * @param pluginDir the directory containing all Openfire plugins, typically OPENFIRE_HOME/plugins/
     */
    public PluginManager( Path pluginDir )
    {
        this.pluginDirectory = pluginDir;
        pluginMonitor = new PluginMonitor( this );
    }

    /**
     * Starts plugins and the plugin monitoring service.
     */
    public synchronized void start()
    {
        pluginMonitor.start();
    }

    /**
     * Shuts down all running plugins.
     */
    public synchronized void shutdown()
    {
        Log.info( "Shutting down. Unloading all loaded plugins..." );

        // Stop the plugin monitoring service.
        pluginMonitor.stop();

        // Shutdown all loaded plugins.
        for ( Map.Entry<String, Plugin> plugin : pluginsLoaded.entrySet() )
        {
            try
            {
                plugin.getValue().destroyPlugin();
                Log.info( "Unloaded plugin '{}'.", plugin.getKey() );
            }
            catch ( Exception e )
            {
                Log.error( "An exception occurred while trying to unload plugin '{}':", plugin.getKey(), e );
            }
        }
        pluginsLoaded.clear();
        pluginDirs.clear();
        pluginMetadata.clear();
        classloaders.clear();
        childPluginMap.clear();
        failureToLoadCount.clear();
        lastLoadWarnings.clear();
    }

    /**
     * Returns the directory that contains all plugins. This typically is OPENFIRE_HOME/plugins.
     *
     * @return The directory that contains all plugins.
     */
    public Path getPluginsDirectory()
    {
        return pluginDirectory;
    }

    /**
     * Installs or updates an existing plugin.
     *
     * @param in the input stream that contains the new plugin definition.
     * @param pluginFilename the filename of the plugin to create or update.
     * @return true if the plugin was successfully installed or updated.
     */
    public boolean installPlugin( InputStream in, String pluginFilename )
    {
        if ( pluginFilename == null || pluginFilename.isEmpty() )
        {
            Log.error( "Error installing plugin: pluginFilename was null or empty." );
            return false;
        }
        if ( in == null )
        {
            Log.error( "Error installing plugin '{}': Input stream was null.", pluginFilename );
            return false;
        }

        try ( final BufferedInputStream bin = new BufferedInputStream( in ) )
        {
            // Check magic bytes to ensure this is a JAR file.
            final boolean magicNumberCheckEnabled = JiveGlobals.getBooleanProperty("plugins.upload.magic-number-check.enabled", true);
            if ( magicNumberCheckEnabled && ! validMagicNumbers( bin ) )
            {
                Log.error( "Error installing plugin '{}': This does not appear to be a JAR file (unable to find a magic byte match).", pluginFilename );
                return false;
            }

            // If pluginFilename is a path instead of a simple file name, we only want the file name
            pluginFilename = Paths.get(pluginFilename).getFileName().toString();
            // Absolute path to the plugin file
            Path absolutePath = pluginDirectory.resolve( pluginFilename );
            Path partFile = pluginDirectory.resolve( pluginFilename + ".part" );
            // Save input stream contents to a temp file
            Files.copy( bin, partFile, StandardCopyOption.REPLACE_EXISTING );

            // Check if zip file, else ZipException caught below.
            try (JarFile pluginJar = new JarFile(partFile.toFile())) {
                final boolean pluginXMLCheckEnabled = JiveGlobals.getBooleanProperty("plugins.upload.pluginxml-check.enabled", true);
                // Check if the zip file contains a plugin.xml file.
                if ( pluginXMLCheckEnabled && pluginJar.getEntry( "plugin.xml" ) == null ) {
                    Log.error( "Error installing plugin '{}': Unable to find 'plugin.xml' in archive.", pluginFilename );
                    Files.deleteIfExists( partFile );
                    return false;
                }
            } catch (ZipException e) {
                Log.error( "Error installing plugin '{}': Cannot parse file into a JAR format.", pluginFilename, e);
                Files.deleteIfExists(partFile);
                return false;
            }

            // Rename temp file to .jar
            Files.move( partFile, absolutePath, StandardCopyOption.REPLACE_EXISTING );
            // Ask the plugin monitor to update the plugin immediately.
            pluginMonitor.runNow( true );
        }
        catch ( IOException e )
        {
            Log.error( "An exception occurred while installing new version of plugin '{}':", pluginFilename, e );
            return false;
        }
        return true;
    }

    /**
     * Returns true if the plugin by the specified name is installed. Specifically, this checks if the plugin
     * archive file is present in the {@code plugins} directory.
     *
     * Note that an <em>installed</em> plugin is not per definition an <em>extracted</em> plugin, and an extracted
     * plugin is not per definition a <em>loaded</em> plugin.  A plugin that's extracted might, for instance, fail to
     * load, due to restrictions imposed by its {@code minServerVersion} definition.
     *
     * @param canonicalName the canonical filename of the plugin (cannot be null).
     * @return true if the plugin is installed, otherwise false.
     */
    public boolean isInstalled( final String canonicalName )
    {
        final DirectoryStream.Filter<Path> filter = entry -> {
            final String name = entry.getFileName().toString();
            return Files.exists(entry) && !Files.isDirectory(entry) &&
                (name.equalsIgnoreCase(canonicalName + ".jar") || name.equalsIgnoreCase(canonicalName + ".war"));
        };

        try ( final DirectoryStream<Path> paths = Files.newDirectoryStream( pluginDirectory, filter ) )
        {
            return paths.iterator().hasNext();
        }
        catch ( IOException e )
        {
            Log.error( "Unable to determine if plugin '{}' is installed.", canonicalName, e );

            // return the next best guess
            synchronized ( this )
            {
                return pluginsLoaded.containsKey(canonicalName);
            }
        }
    }

    /**
     * Returns true if the plugin by the specified name is extracted. Specifically, this checks if the {@code plugins}
     * directory contains a subdirectory that matches the canonical name of the plugin.
     *
     * Note that an <em>installed</em> plugin is not per definition an <em>extracted</em> plugin, and an extracted
     * plugin is not per definition a <em>loaded</em> plugin.  A plugin that's extracted might, for instance, fail to
     * load, due to restrictions imposed by its {@code minServerVersion} definition.
     *
     * @param canonicalName the canonical filename of the plugin (cannot be null).
     * @return true if the plugin is extracted, otherwise false.
     */
    public synchronized boolean isExtracted( final String canonicalName )
    {
        return pluginMetadata.containsKey( canonicalName );
    }

    /**
     * Returns true if the plugin by the specified name is loaded. Specifically, this checks if an instance was created
     * for the plugin class file.
     *
     * Note that an <em>installed</em> plugin is not per definition an <em>extracted</em> plugin, and an extracted
     * plugin is not per definition a <em>loaded</em> plugin.  A plugin that's extracted might, for instance, fail to
     * load, due to restrictions imposed by its {@code minServerVersion} definition.
     *
     * @param canonicalName the canonical filename of the plugin (cannot be null).
     * @return true if the plugin is extracted, otherwise false.
     */
    public synchronized boolean isLoaded( final String canonicalName )
    {
        return pluginsLoaded.containsKey( canonicalName );
    }

    /**
     * Returns metadata for all extracted plugins, mapped by their canonical name.
     *
     * The collection is alphabetically sorted, by plugin name.
     *
     * Note that an <em>installed</em> plugin is not per definition an <em>extracted</em> plugin, and an extracted
     * plugin is not per definition a <em>loaded</em> plugin.  A plugin that's extracted might, for instance, fail to
     * load, due to restrictions imposed by its {@code minServerVersion} definition.
     *
     * @return A collection of metadata (possibly empty, never null).
     */
    public synchronized Map<String, PluginMetadata> getMetadataExtractedPlugins()
    {
        return Collections.unmodifiableMap(new TreeMap<>(this.pluginMetadata));
    }

    /**
     * Returns metadata for an extracted plugin, or null when the plugin is extracted nor loaded.
     *
     * Note that an <em>installed</em> plugin is not per definition an <em>extracted</em> plugin, and an extracted
     * plugin is not per definition a <em>loaded</em> plugin.  A plugin that's extracted might, for instance, fail to
     * load, due to restrictions imposed by its {@code minServerVersion} definition.
     *
     * @param canonicalName the canonical name (lower case JAR/WAR file without exception) of the plugin
     * @return A collection of metadata (possibly empty, never null).
     */
    public synchronized PluginMetadata getMetadata( String canonicalName )
    {
        return this.pluginMetadata.get( canonicalName );
    }

    /**
     * Returns a Collection of all loaded plugins.
     *
     * The returned collection will not include plugins that have been downloaded, but not loaded.
     *
     * @return a Collection of all loaded plugins.
     */
    public Collection<Plugin> getPlugins()
    {
        final List<Plugin> plugins;
        synchronized ( this )
        {
            plugins = Arrays.asList(pluginsLoaded.values().toArray(new Plugin[0]));
        }
        return Collections.unmodifiableCollection( plugins );
    }

    /**
     * Returns the canonical name for a loaded plugin.
     *
     * @param plugin A plugin (cannot be null).
     * @return The canonical name for the plugin (never null).
     */
    public synchronized String getCanonicalName( Plugin plugin )
    {
        for ( Map.Entry<String, Plugin> entry : pluginsLoaded.entrySet() )
        {
            if ( entry.getValue().equals( plugin ) )
            {
                return entry.getKey();
            }
        }
        return null;
    }

    /**
     * Returns a loaded plugin by its canonical name or {@code null} if a plugin with that name does not exist. The
     * canonical name is the lowercase-name of the plugin archive, without the file extension. For example: "broadcast".
     *
     * Note that the canonical name of the plugin is sensitive to filenames outside of the plugin's author direct
     * control. Prefer using {@link #getPluginByName(String)}.
     *
     * @param canonicalName the name of the plugin.
     * @return the plugin.
     */
    public synchronized Optional<Plugin> getPluginByCanonicalName( String canonicalName )
    {
        return Optional.ofNullable(pluginsLoaded.get( canonicalName.toLowerCase() ));
    }

    /**
     * Returns a loaded plugin by the name contained in the plugin.xml &lt;name/&gt; tag, ignoring case.
     * For example: "broadcast".
     *
     * @param pluginName the name of the plugin.
     * @return the plugin, if found
     * @since Openfire 4.4
     */
    public synchronized Optional<Plugin> getPluginByName(final String pluginName) {
        return pluginMetadata.values().stream()
            // Find the matching metadata
            .filter(pluginMetadata -> pluginName.equalsIgnoreCase(pluginMetadata.getName()))
            .findAny()
            // Find the canonical name for this plugin
            .map(PluginMetadata::getCanonicalName)
            // Finally, find the plugin
            .flatMap(canonicalName -> Optional.ofNullable(pluginsLoaded.get(canonicalName)));
    }

    /**
     * Returns the plugin's directory.
     *
     * @param plugin the plugin.
     * @return the plugin's directory.
     * @since Openfire 4.1
     */
    public synchronized Path getPluginPath( Plugin plugin )
    {
        final String canonicalName = getCanonicalName( plugin );
        if ( canonicalName != null )
        {
            return pluginDirs.get( canonicalName );
        }
        return null;
    }

    /**
     * Returns true if at least one attempt to load plugins has been done. A true value does not mean
     * that available plugins have been loaded nor that plugins to be added in the future are already
     * loaded. :)<p>
     *
     * @return true if at least one attempt to load plugins has been done.
     */
    public boolean isExecuted()
    {
        return executed;
    }

    /**
     * Loads a plugin.
     *
     * @param pluginDir the plugin directory.
     */
    synchronized boolean loadPlugin( String canonicalName, Path pluginDir )
    {
        final PluginMetadata metadata = PluginMetadata.getInstance( pluginDir );
        pluginMetadata.put( canonicalName, metadata );

        // Only load the admin plugin during setup mode.
        if ( XMPPServer.getInstance().isSetupMode() && !( canonicalName.equals( "admin" ) ) )
        {
            return false;
        }

        final Integer loadFailures = failureToLoadCount.get(canonicalName);
        if (loadFailures != null && loadFailures > JiveGlobals.getIntProperty("plugins.loading.retries", 5))
        {
            Log.debug("The unloaded file for plugin '{}' is silently ignored, as it has failed to load repeatedly.", canonicalName);
            return false;
        }

        // Clean up any warnings that were recorded during a previous attempt to load the plugin.
        lastLoadWarnings.remove(canonicalName);

        Log.debug( "Loading plugin '{}'...", canonicalName );
        try
        {
            final Path pluginConfig = pluginDir.resolve( "plugin.xml" );
            if ( !Files.exists( pluginConfig ) )
            {
                Log.warn( "Plugin '{}' could not be loaded: no plugin.xml file found.", canonicalName );
                failureToLoadCount.put( canonicalName, Integer.MAX_VALUE ); // Don't retry - this cannot be recovered from.
                lastLoadWarnings.put(canonicalName, LocaleUtils.getLocalizedString("plugin.admin.failed.invalidJar"));
                return false;
            }

            final Version currentServerVersion = XMPPServer.getInstance().getServerInfo().getVersion();

            // See if the plugin specifies a minimum version of Openfire required to run.
            if ( metadata.getMinServerVersion() != null )
            {
                // OF-1338: Ignore release status when comparing minimum server version requirement.
                if (metadata.getMinServerVersion().isNewerThan(currentServerVersion.ignoringReleaseStatus())) {
                    Log.warn( "Ignoring plugin '{}': requires server version {}. Current server version is {}.", canonicalName, metadata.getMinServerVersion(), currentServerVersion );
                    failureToLoadCount.put( canonicalName, Integer.MAX_VALUE ); // Don't retry - this cannot be recovered from.
                    lastLoadWarnings.put(canonicalName, LocaleUtils.getLocalizedString("plugin.admin.failed.minserverversion", List.of(metadata.getMinServerVersion().toString())));
                    return false;
                }
            }

            // See if the plugin specifies a maximum version of Openfire required to run.
            if ( metadata.getPriorToServerVersion() != null )
            {
                // OF-1338: Ignore release status when comparing maximum server version requirement.
                final Version compareVersion = new Version( currentServerVersion.getMajor(), currentServerVersion.getMinor(), currentServerVersion.getMicro(), null, -1 );
                if ( !metadata.getPriorToServerVersion().isNewerThan( compareVersion ) )
                {
                    Log.warn( "Ignoring plugin '{}': compatible with server versions up to but excluding {}. Current server version is {}.", canonicalName, metadata.getPriorToServerVersion(), currentServerVersion );
                    failureToLoadCount.put( canonicalName, Integer.MAX_VALUE ); // Don't retry - this cannot be recovered from.
                    lastLoadWarnings.put(canonicalName, LocaleUtils.getLocalizedString("plugin.admin.failed.priortoserverversion", List.of(metadata.getPriorToServerVersion().toString())));
                    return false;
                }
            }

            // See if the plugin specifies a minimum version of Java required to run.
            if ( metadata.getMinJavaVersion() != null )
            {
                final JavaSpecVersion runtimeVersion = new JavaSpecVersion( System.getProperty( "java.specification.version" ) );
                if ( metadata.getMinJavaVersion().isNewerThan( runtimeVersion ) )
                {
                    Log.warn( "Ignoring plugin '{}': requires Java specification version {}. Openfire is currently running in Java {}.", canonicalName, metadata.getMinJavaVersion(), System.getProperty( "java.specification.version" ) );
                    failureToLoadCount.put( canonicalName, Integer.MAX_VALUE ); // Don't retry - this cannot be recovered from.
                    lastLoadWarnings.put(canonicalName, LocaleUtils.getLocalizedString("plugin.admin.failed.minJavaVersion", List.of(metadata.getMinJavaVersion().toString(), runtimeVersion.getVersionString())));
                    return false;
                }
            }

            // Initialize the plugin class loader, which is either a new instance, or the loader from a parent plugin.
            final PluginClassLoader pluginLoader;

            // Check to see if this is a child plugin of another plugin. If it is, we re-use the parent plugin's class
            // loader so that the plugins can interact.
            String parentPluginName = null;
            Plugin parentPlugin = null;

            final String parentCanonicalName = PluginMetadataHelper.getParentPlugin( pluginDir );
            if ( parentCanonicalName != null )
            {
                // The name of the parent plugin as specified in plugin.xml might have incorrect casing. Lookup the correct name.
                for ( final Map.Entry<String, Plugin> entry : pluginsLoaded.entrySet() )
                {
                    if ( entry.getKey().equalsIgnoreCase( parentCanonicalName ) )
                    {
                        parentPluginName = entry.getKey();
                        parentPlugin = entry.getValue();
                        break;
                    }
                }

                // See if the parent is loaded.
                if ( parentPlugin == null )
                {
                    Log.info( "Unable to load plugin '{}': parent plugin '{}' has not been loaded.", canonicalName, parentCanonicalName );
                    Integer count = failureToLoadCount.get( canonicalName );
                    if ( count == null ) {
                        count = 0;
                    }
                    failureToLoadCount.put( canonicalName, ++count );
                    lastLoadWarnings.put(canonicalName, LocaleUtils.getLocalizedString("plugin.admin.failed.missingParent", List.of(parentCanonicalName)));
                    return false;
                }
                pluginLoader = classloaders.get( parentPlugin );
            }
            else
            {
                // This is not a child plugin, so create a new class loader.
                pluginLoader = new PluginClassLoader();
            }

            // Add the plugin sources to the class loader.
            pluginLoader.addDirectory( pluginDir.toFile() );

            // Initialise a logging context, if necessary
            final Path path = pluginDir.resolve("classes/log4j2.xml");
            if (Files.isRegularFile(path)) {
                synchronized (PluginManager.class) {
                    final LoggerContext loggerContext = LogManager.getContext(pluginLoader, false, path.toUri());
                    loggerContext.getLogger("To avoid LOG4J2-1094");
                }
            }

            // Instantiate the plugin!
            final Document pluginXML = SAXReaderUtil.readDocument( pluginConfig.toFile() );

            final String className = pluginXML.selectSingleNode( "/plugin/class" ).getText().trim();
            final Plugin plugin;
            final ClassLoader originalClassLoader = Thread.currentThread().getContextClassLoader();
            try {
                Thread.currentThread().setContextClassLoader(pluginLoader);
                plugin = (Plugin) pluginLoader.loadClass(className).newInstance();
            } finally {
                Thread.currentThread().setContextClassLoader(originalClassLoader);
            }
            // Bookkeeping!
            classloaders.put( plugin, pluginLoader );
            pluginsLoaded.put( canonicalName, plugin );
            pluginDirs.put( canonicalName, pluginDir );

            // If this is a child plugin, register it as such.
            if ( parentPlugin != null )
            {
                List<String> childrenPlugins = parentPluginMap.get( parentPlugin );
                if ( childrenPlugins == null )
                {
                    childrenPlugins = new ArrayList<>();
                    parentPluginMap.put( parentPlugin, childrenPlugins );
                }
                childrenPlugins.add( canonicalName );

                // Also register child to parent relationship.
                childPluginMap.put( plugin, parentPluginName );
            }

            // Check the plugin's database schema (if it requires one).
            if ( !DbConnectionManager.getSchemaManager().checkPluginSchema( plugin ) )
            {
                // The schema was not there and auto-upgrade failed.
                Log.error( "Error while loading plugin '{}': {}", canonicalName, LocaleUtils.getLocalizedString( "upgrade.database.failure" ) );
                lastLoadWarnings.put(canonicalName, LocaleUtils.getLocalizedString("plugin.admin.failed.databaseScript"));
                // Does not prevent the plugin from being loaded, as many database script errors are benign.
            }

            // Load any JSP's defined by the plugin.
            final Path webXML = pluginDir.resolve( "web" ).resolve( "WEB-INF" ).resolve( "web.xml" );
            if ( Files.exists( webXML ) )
            {
                PluginServlet.registerServlets( this, plugin, webXML.toFile() );
            }

            // Load any custom-defined servlets.
            final Path customWebXML = pluginDir.resolve( "web" ).resolve( "WEB-INF" ).resolve( "web-custom.xml" );
            if ( Files.exists( customWebXML ) )
            {
                PluginServlet.registerServlets( this, plugin, customWebXML.toFile() );
            }

            // Configure caches of the plugin
            configureCaches( pluginDir, canonicalName );

            // Initialze the plugin.
            final ClassLoader oldLoader = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader( pluginLoader );
            plugin.initializePlugin( this, pluginDir.toFile() );
            Log.debug( "Initialized plugin '{}'.", canonicalName );
            Thread.currentThread().setContextClassLoader( oldLoader );

            // If there is an <adminconsole> section defined, register it.
            final Element adminElement = (Element) pluginXML.selectSingleNode( "/plugin/adminconsole" );
            if ( adminElement != null )
            {
                final Element appName = (Element) adminElement.selectSingleNode( "/plugin/adminconsole/global/appname" );
                if ( appName != null )
                {
                    // Set the plugin name so that the proper i18n String can be loaded.
                    appName.addAttribute( "plugin", canonicalName );
                }

                // If global images are specified, override their URL.
                Element imageEl = (Element) adminElement.selectSingleNode( "/plugin/adminconsole/global/logo-image" );
                if ( imageEl != null )
                {
                    imageEl.setText( "plugins/" + canonicalName + "/" + imageEl.getText() );
                    imageEl.addAttribute( "plugin", canonicalName ); // Set the plugin name so that the proper i18n String can be loaded.
                }
                imageEl = (Element) adminElement.selectSingleNode( "/plugin/adminconsole/global/login-image" );
                if ( imageEl != null )
                {
                    imageEl.setText( "plugins/" + canonicalName + "/" + imageEl.getText() );
                    imageEl.addAttribute( "plugin", canonicalName ); // Set the plugin name so that the proper i18n String can be loaded.
                }

                // Modify all the URL's in the XML so that they are passed through the plugin servlet correctly.
                final List<Node> urls = adminElement.selectNodes( "//@url" );
                for ( final Node url : urls )
                {
                    final Attribute attr = (Attribute) url;
                    attr.setValue( "plugins/" + canonicalName + "/" + attr.getValue() );
                }

                // In order to internationalize the names and descriptions in the model, we add a "plugin" attribute to
                // each tab, sidebar, and item so that the renderer knows where to load the i18n Strings from.
                final String[] elementNames = new String[]{ "tab", "sidebar", "item" };
                for ( final String elementName : elementNames )
                {
                    final List<Node> values = adminElement.selectNodes( "//" + elementName );
                    for ( final Node value : values )
                    {
                        final Element element = (Element) value;
                        // Make sure there's a name or description. Otherwise, no need to i18n settings.
                        if ( element.attribute( "name" ) != null || element.attribute( "value" ) != null )
                        {
                            element.addAttribute( "plugin", canonicalName );
                        }
                    }
                }

                AdminConsole.addModel( canonicalName, adminElement );
            }
            firePluginCreatedEvent( canonicalName, plugin );
            if (metadata.getVersion() != null) {
                Log.info( "Successfully loaded plugin '{}-{}'.", canonicalName, metadata.getVersion());
            } else {
                Log.info( "Successfully loaded plugin '{}'.", canonicalName);
            }

            failureToLoadCount.remove(canonicalName);
            return true;
        }
        catch ( Throwable e )
        {
            Log.error( "An exception occurred while loading plugin '{}':", canonicalName, e );
            Integer count = failureToLoadCount.get( canonicalName );
            if ( count == null ) {
                count = 0;
            }
            failureToLoadCount.put( canonicalName, ++count );
            lastLoadWarnings.put(canonicalName, LocaleUtils.getLocalizedString("plugin.admin.failed.unknown"));
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }

    private void configureCaches( Path pluginDir, String pluginName )
    {
        Path cacheConfig = pluginDir.resolve( "cache-config.xml" );
        if ( Files.exists( cacheConfig ) )
        {
            PluginCacheConfigurator configurator = new PluginCacheConfigurator();
            try
            {
                configurator.setInputStream( new BufferedInputStream( Files.newInputStream( cacheConfig ) ) );
                configurator.configure( pluginName );
            }
            catch ( Exception e )
            {
                Log.error( "An exception occurred while trying to configure caches for plugin '{}':", pluginName, e );
            }
        }
    }

    /**
     * Delete a plugin, which removes the plugin.jar/war file after which the plugin is unloaded.
     * @param pluginName the plugin to delete
     */
    public void deletePlugin( final String pluginName )
    {
        Log.debug( "Deleting plugin '{}'...", pluginName );

        try ( final DirectoryStream<Path> ds = Files.newDirectoryStream( getPluginsDirectory(), path -> {
            if (Files.isDirectory(path)) {
                return false;
            }

            final String fileName = path.getFileName().toString().toLowerCase();
            return (fileName.equals(pluginName + ".jar") || fileName.equals(pluginName + ".war"));
        }) )
        {
            for ( final Path pluginFile : ds )
            {
                try
                {
                    Files.delete( pluginFile );
                    pluginMonitor.runNow( true ); // trigger unload by running the monitor (which is more thread-safe than calling unloadPlugin directly).
                }
                catch ( IOException ex )
                {
                    Log.warn( "Unable to delete plugin '{}', as the plugin jar/war file cannot be deleted. File path: {}", pluginName, pluginFile, ex );
                }
            }
        }
        catch ( Throwable e )
        {
            Log.error( "An unexpected exception occurred while deleting plugin '{}'.", pluginName, e );
        }
    }

    /**
     * Starts the process of reloading a plugin. Does not wait for the process to conclude.
     *
     * @param pluginName The name of the plugin to be reloaded.
     * @return if the process could be started.
     */
    public boolean reloadPlugin( String pluginName )
    {
        return reloadPlugin(pluginName, false);
    }

    /**
     * Starts the process of reloading a plugin. Does not wait for the process to conclude.
     *
     * Note that the return value does not indicate that the reload was successful. It only indicates if an attempt was
     * made.
     *
     * @param pluginName The name of the plugin to be reloaded.
     * @return if the process could be started.
     */
    public boolean reloadPlugin(String pluginName, boolean blockUntilDone)
    {
        Log.debug( "Reloading plugin '{}'...", pluginName );

        final Plugin plugin = pluginsLoaded.get( pluginName.toLowerCase() );
        if ( plugin == null )
        {
            Log.warn( "Unable to reload plugin '{}'. No such plugin loaded.", pluginName );
            return false;
        }

        final Path path = getPluginPath( plugin );
        if ( path == null )
        {
            // When there's a plugin, there should be a path. If there isn't, our code is buggy.
            throw new IllegalStateException( "Unable to determine installation path of plugin: " + pluginName );
        }

        pluginMonitor.flagForReload( PluginMetadataHelper.getCanonicalName(plugin) );
        pluginMonitor.runNow( blockUntilDone );
        return true;
    }

    /**
     * An operation that can be executed against a plugin.
     *
     * @param <String> The canonical name of the plugin against which the operation is to be applied.
     * @param <Plugin> The plugin instance against which the operation is to be applied.
     */
    @FunctionalInterface
    private interface PluginOperation<String, Plugin>
    {
        void perform(String canonicalName, Plugin plugin);
    }

    /**
     * Execute an operation on all plugins that exist in the hierarchy of the provided plugin.
     *
     * Note that the operation is executed against all plugins in the hierarchy, including any descendant, ancestor or
     * sibling, as well as their descendants, ancestors and siblings. The operation as also executed against the
     * provided plugin itself.
     *
     * This is a recursive method that guards against circular hierarchies (by delegating to the overloaded
     * {@link #doInPluginHierarchy(String, Plugin, Set, PluginOperation)} method).
     *
     * @param canonicalName The name of the plugin
     * @param plugin a plugin instance, possibly part of a hierarchy of plugins
     * @param pluginOperation An operation to be executed against every plugin that is in the same hierarchy as the provided plugin.
     */
    private void doInPluginHierarchy(@Nonnull final String canonicalName, @Nonnull final Plugin plugin, @Nonnull final PluginOperation<String, Plugin> pluginOperation)
    {
        doInPluginHierarchy(canonicalName, plugin, new HashSet<>(), pluginOperation);
    }

    /**
     * Execute an operation on all plugins that exist in the hierarchy of the provided plugin.
     *
     * Note that the operation is executed against all plugins in the hierarchy, including any descendant, ancestor or
     * sibling, as well as their descendants, ancestors and siblings. The operation as also executed against the
     * provided plugin itself.
     *
     * This is a recursive method that guards against circular hierarchies (using the `seen` argument)
     *
     * @param canonicalName The name of the plugin
     * @param plugin a plugin instance, possibly part of a hierarchy of plugins
     * @param seen canonical names of plugins against which the operation has already been executed.
     * @param pluginOperation An operation to be executed against every plugin that is in the same hierarchy as the provided plugin.
     */
    private void doInPluginHierarchy(@Nonnull final String canonicalName, @Nonnull final Plugin plugin, @Nonnull final Set<String> seen, @Nonnull final PluginOperation<String, Plugin> pluginOperation)
    {
        // Guard against circular recursion
        if (!seen.add(canonicalName)) {
            return;
        }

        // Recursively perform this in all children of the provided Plugin instance.
        final List<String> childPluginNames = parentPluginMap.getOrDefault(plugin, Collections.emptyList());
        for (final String childPluginName : childPluginNames) {
            final Plugin childPlugin = pluginsLoaded.get(childPluginName);
            if (childPlugin != null) {
                doInPluginHierarchy(childPluginName, childPlugin, seen, pluginOperation);
            }
        }

        // Recursively perform this in the parent of the provided Plugin instance.
        final String parentPluginName = childPluginMap.get(plugin);
        if (parentPluginName != null) {
            final Plugin parentPlugin = pluginsLoaded.get(parentPluginName);
            if (parentPlugin != null) {
                doInPluginHierarchy(parentPluginName, parentPlugin, seen, pluginOperation);
            }
        }

        // Perform this in the provided Plugin instance itself.
        pluginOperation.perform(canonicalName, plugin);
    }

    /**
     * Destroys a plugin, by:
     *
     * <ol>
     * <li>unregistering its web components</li>
     * <li>invoking its {@link Plugin#destroyPlugin()} method</li>
     * <li>removing its System Properties</li>
     * <li>removing its metadata from PluginManager</li>
     * </ol>
     *
     * @param canonicalName The name of the plugin to be destroyed.
     * @param plugin the instance to be destroyed.
     */
    private void doDestroyPlugin(@Nonnull final String canonicalName, @Nonnull final Plugin plugin)
    {
        Path webXML = pluginDirectory.resolve(canonicalName).resolve("web").resolve("WEB-INF").resolve("web.xml");
        if (Files.exists(webXML)) {
            AdminConsole.removeModel(canonicalName);
            PluginServlet.unregisterServlets(webXML.toFile());
        }
        Path customWebXML = pluginDirectory.resolve(canonicalName).resolve("web").resolve("WEB-INF").resolve("web-custom.xml");
        if (Files.exists(customWebXML)) {
            PluginServlet.unregisterServlets(customWebXML.toFile());
        }

        // Wrap destroying the plugin in a try/catch block. Otherwise, an exception raised
        // in the destroy plugin process will disrupt the whole unloading process. It's still
        // possible that classloader destruction won't work in the case that destroying the plugin
        // fails. In that case, Openfire may need to be restarted to fully cleanup the plugin
        // resources.
        try {
            plugin.destroyPlugin();
            Log.debug("Destroyed plugin '{}'.", canonicalName);
        } catch (Exception e) {
            Log.error("An exception occurred while unloading plugin '{}':", canonicalName, e);
        }

        // Remove references to the plugin so it can be unloaded from memory
        // If plugin still fails to be removed then we will add references back
        // Anyway, for a few seconds admins may not see the plugin in the admin console
        // and in a subsequent refresh it will appear if failed to be removed
        PluginMetadata metadata = getMetadata(canonicalName);
        if (metadata != null) {
            final String pluginName = getMetadata(canonicalName).getName();
            Log.info("Removing all System Properties for the plugin '{}'", pluginName);
            SystemProperty.removePropertiesForPlugin(pluginName);
        }
        pluginMetadata.remove(canonicalName);
    }

    /**
     * Destroys a PluginClassLoader associated to a plugin.
     *
     * WHen no class loader is associated to the plugin, this method is a no-op.
     *
     * @param canonicalName The name of the plugin for which to destroy the class loader.
     * @param plugin the instance of the plugin for which to destroy the class loader.
     */
    private void doDestroyClassLoader(final String canonicalName, final Plugin plugin)
    {
        PluginClassLoader pluginLoader = classloaders.remove( plugin );

        // try to close the cached jar files from the plugin class loader
        if ( pluginLoader != null )
        {
            pluginLoader.unloadJarFiles();

            try {
                pluginLoader.close(); // OF-2348
            } catch (IOException e) {
                Log.warn( "Closing plugin loader failed for '{}':", canonicalName , e);
            }
        }
        else
        {
            Log.warn( "No plugin loader found for '{}'.", canonicalName );
        }
    }

    /**
     * Deletes the directory in which the plugin's jar file is extracted.
     *
     * On Unix-like systems this typically succeeds immediately. On Windows, the JVM holds mandatory file locks on
     * JAR/class files that were opened via the plugin's class loader; those locks are only released once the underlying
     * {@code ZipFile}/{@code JarFile} handles are garbage-collected. The method therefore retries several times,
     * requesting GC and finalization between attempts. If the directory still cannot be deleted after all retries,
     * every remaining file and the directory itself are registered with {@link java.io.File#deleteOnExit()} so they are
     * removed when the JVM exits.
     *
     * @param canonicalName The name of the plugin for which to delete the plugin directory.
     * @param plugin the instance of the plugin for which to delete the plugin directory.
     * @see <a href="https://igniterealtime.atlassian.net/browse/OF-3208">OF-3208</a>
     */
    private void doDestroyExtractedFiles(final String canonicalName, final Plugin plugin)
    {
        // Try to remove the folder where the plugin was exploded. If this works then
        // the plugin was successfully removed. Otherwise, some objects created by the
        // plugin are still in memory.
        Path dir = pluginDirectory.resolve( canonicalName );
        try
        {
            // Ask the system to clean up references (OF-3208)
            System.gc();
            System.runFinalization();

            // Give the plugin some time to unload.
            if (!PLUGIN_DIRECTORY_DESTROY_DELAY.getValue().isNegative() && PLUGIN_DIRECTORY_DESTROY_DELAY.getValue().isZero())
            {
                Thread.sleep(PLUGIN_DIRECTORY_DESTROY_DELAY.getValue().toMillis());

                // Ask the system to clean up references (OF-3208)
                System.gc();
                System.runFinalization();
            }

            final int maxIterations = 20;
            if (!PLUGIN_DIRECTORY_DESTROY_TIMEOUT.getValue().isNegative() && !PLUGIN_DIRECTORY_DESTROY_TIMEOUT.getValue().isZero())
            {
                final Duration iterationDuration = PLUGIN_DIRECTORY_DESTROY_TIMEOUT.getValue().dividedBy(maxIterations);

                int count = 0;
                while ( !deleteDir( dir ) && count++ < maxIterations )
                {
                    Log.debug( "Unable to remove files for the unloaded plugin '{}'. Will attempt again for attempt {} of {} in {}.", canonicalName, count, maxIterations, iterationDuration );
                    Thread.sleep( iterationDuration.toMillis() );

                    // Ask the system to clean up references.
                    System.gc();
                    System.runFinalization();
                }
            }

            // If the directory still exists after all retries (common on Windows, where the JVM holds mandatory file
            // locks on JAR/class files until they are garbage-collected), register every remaining file and directory
            // for deletion when the JVM exits. postVisitDirectory registers each directory *after* its contents, which
            // matches the JVM's LIFO deleteOnExit processing order and ensures no directory is deleted while it still
            // has children.
            if ( Files.exists( dir ) ) {
                Log.warn( "Unable to fully delete plugin directory for '{}' after {} retries. Registering remaining files for deletion on JVM exit: {}", canonicalName, maxIterations, dir );
                try {
                    Files.walkFileTree( dir, new SimpleFileVisitor<>() {
                        @Nonnull
                        @Override
                        public FileVisitResult visitFile(@Nonnull Path file, @Nonnull BasicFileAttributes attrs) {
                            file.toFile().deleteOnExit();
                            return FileVisitResult.CONTINUE;
                        }

                        @Nonnull
                        @Override
                        public FileVisitResult visitFileFailed(@Nonnull Path file, @Nonnull IOException exc) {
                            Log.warn("Unable to register file for deletion on exit for plugin '{}': {}", canonicalName, file, exc);
                            file.toFile().deleteOnExit();
                            final Path parent = file.getParent();
                            if (parent != null) {
                                parent.toFile().deleteOnExit();
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Nonnull
                        @Override
                        public FileVisitResult postVisitDirectory(@Nonnull Path subDir, IOException exc) {
                            subDir.toFile().deleteOnExit();
                            return FileVisitResult.CONTINUE;
                        }
                    } );
                }
                catch (IOException e) {
                    Log.warn( "Unable to register plugin '{}' directory for deletion on exit: {}", canonicalName, dir, e );
                    dir.toFile().deleteOnExit(); // Even when traversal fails, at least attempt to delete the plugin directory itself on JVM exit.
                }
            }

            pluginDirs.remove(canonicalName);
        }
        catch ( InterruptedException e )
        {
            Log.debug( "Stopped waiting for plugin '{}' to be fully unloaded.", canonicalName, e );
        }
    }

    /**
     * Unregisters the caches that were registered for a plugin.
     *
     * @param canonicalName The name of the plugin for which to unregister caches.
     * @param plugin the instance of the plugin for which to unregister caches.
     */
    private void doDestroyCaches(final String canonicalName, final Plugin plugin)
    {
        // Unregister plugin caches
        PluginCacheRegistry.getInstance().unregisterCaches( canonicalName );
    }

    /**
     * Unloads a plugin. The {@link Plugin#destroyPlugin()} method will be called and then any resources will be
     * released. The name should be the canonical name of the plugin (based on the plugin directory name) and not the
     * human-readable name as given by the plugin meta-data.
     *
     * This method only removes the plugin but does not delete the plugin JAR file. Therefore, if the plugin JAR still
     * exists after this method is called, the plugin will be started again the next time the plugin monitor process
     * runs. This is useful for "restarting" plugins. To completely remove the plugin, use {@link #deletePlugin(String)}
     * instead.`
     *
     * This method is called automatically when a plugin's JAR file is deleted.
     *
     * When the plugin that is unloaded is part of a hierarchy of parent/child plugins, all plugins in the hierarchy are
     * unloaded.
     *
     * After a plugin is unloaded, this method asks the JVM to run garbage collection, so that the classes of the plugin
     * can be removed from memory before a new version of the plugin is loaded.
     *
     * @param canonicalName the canonical name of the plugin to unload.
     */
    synchronized void unloadPlugin( String canonicalName )
    {
        if (destroyPluginHierarchy(canonicalName)) {
            // OF-3541: until the classes of the unloaded plugin are removed from memory, caches (like Hazelcast's) can
            // hand them out to a new version of the plugin. Garbage collection can only remove them now that Openfire
            // has released its references to the plugin (see destroyPluginHierarchy).
            Log.debug( "Requesting garbage collection after unloading plugin '{}'.", canonicalName );
            System.gc();
        }
    }

    /**
     * Unloads a plugin, and all other plugins in its hierarchy of parent/child plugins, as described in
     * {@link #unloadPlugin(String)}.
     *
     * @param canonicalName the canonical name of the plugin to unload.
     * @return true if a plugin was unloaded, false if no plugin of this name was loaded.
     */
    private boolean destroyPluginHierarchy( String canonicalName )
    {
        Log.debug( "Unloading plugin '{}'...", canonicalName );

        failureToLoadCount.remove(canonicalName);
        lastLoadWarnings.remove(canonicalName);

        Plugin plugin = pluginsLoaded.get( canonicalName );
        if (plugin == null) {
            return false;
        }

        doInPluginHierarchy(canonicalName, plugin, this::doDestroyPlugin);
        doInPluginHierarchy(canonicalName, plugin, this::doDestroyClassLoader);

        // Remove from the loaded-plugin registry immediately after the classloader is torn down, so that isLoaded()
        // reflects the logical state even if physical file deletion is slow (e.g. on Windows where the JVM holds file
        // locks until GC). See OF-3208
        doInPluginHierarchy(canonicalName, plugin, (String name, Plugin plug) -> {
            pluginsLoaded.remove(name);
            childPluginMap.remove(plug);
            parentPluginMap.remove(plug);
        });

        doInPluginHierarchy(canonicalName, plugin, this::doDestroyExtractedFiles);
        doInPluginHierarchy(canonicalName, plugin, this::doDestroyCaches); // TODO document if/why this is done here (and not as part of doDestroyPlugin, for example).
        doInPluginHierarchy(canonicalName, plugin, this::firePluginDestroyedEvent);

        Log.info( "Successfully unloaded plugin '{}'.", canonicalName );
        return true;
    }

    /**
     * Returns a human-readable, localized message related to a failure while trying to load a plugin. When the last
     * time that this plugin was loaded was successful (or when a plugin of this name was never attempted to be loaded
     * at all), this method returns null.
     *
     * @param canonicalPluginName The canonical name of a plugin
     * @return An optional human-readable, localized failure message.
     */
    public String getLoadWarning(final String canonicalPluginName) {
        return lastLoadWarnings.get(canonicalPluginName);
    }

    /**
     * Checks if there were any problems while loading plugins.
     *
     * @return true when at least one plugin has failed to load, otherwise false.
     */
    public boolean hasLoadWarnings() {
        return !lastLoadWarnings.isEmpty();
    }

    /**
     * Loads a class from the classloader of a plugin.
     *
     * @param plugin the plugin.
     * @param className the name of the class to load.
     * @return the class.
     * @throws ClassNotFoundException if the class was not found.
     */
    public Class<?> loadClass( Plugin plugin, String className ) throws ClassNotFoundException {
        final PluginClassLoader loader;
        synchronized ( this ) {
            loader = classloaders.get( plugin );
        }
        return loader.loadClass( className );
    }

    /**
     * Returns the classloader of a plugin.
     *
     * @param plugin the plugin.
     * @return the classloader of the plugin.
     */
    public synchronized PluginClassLoader getPluginClassloader( Plugin plugin )
    {
        return classloaders.get( plugin );
    }

    /**
     * Verifies that the first few bytes of the input stream correspond to any of the known 'magic numbers' that
     * are known to represent a JAR archive.
     *
     * This method uses the mark/reset functionality of InputStream. This ensures that the input stream is reset
     * back to its original position after execution of this method.
     *
     * @param bin The input to read (cannot be null).
     * @return true if the stream first few bytes are equal to any of the known magic number sequences, otherwise false.
     */
    public static boolean validMagicNumbers( final BufferedInputStream bin ) throws IOException
    {
        final List<String> validMagicBytesCollection = JiveGlobals.getListProperty( "plugins.upload.magic-number.values.expected-value", Arrays.asList( "504B0304", "504B0506", "504B0708" ) );
        for ( final String entry : validMagicBytesCollection )
        {
            final byte[] validMagicBytes = StringUtils.decodeHex( entry );
            bin.mark( validMagicBytes.length );
            try
            {
                final byte[] magicBytes = new byte[validMagicBytes.length];
                int remaining = validMagicBytes.length;
                while (remaining > 0) {
                    final int location = validMagicBytes.length - remaining;
                    final int count = bin.read(magicBytes, location, remaining);
                    if (count == -1) {
                        break;
                    }
                    remaining -= count;
                }
                if ( remaining <= 0 && Arrays.equals( validMagicBytes, magicBytes ) )
                {
                    return true;
                }
            }
            finally
            {
                bin.reset();
            }
        }

        return false;
    }

    /**
     * Deletes a directory.
     *
     * @param dir the directory to delete.
     * @return true if the directory was deleted.
     */
    static boolean deleteDir( Path dir )
    {
        try
        {
            if ( Files.isDirectory( dir ) )
            {
                Files.walkFileTree( dir, new SimpleFileVisitor<>()
                {
                    @Nonnull
                    @Override
                    public FileVisitResult visitFile(@Nonnull Path file, @Nonnull BasicFileAttributes attrs) throws IOException
                    {
                        try {
                            Files.deleteIfExists(file);
                        } catch (IOException e) {
                            Log.debug("Plugin removal: could not delete: {}", file);
                            throw e;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Nonnull
                    @Override
                    public FileVisitResult postVisitDirectory(@Nonnull Path dir, IOException exc) throws IOException
                    {
                        try {
                            Files.deleteIfExists(dir);
                        } catch (IOException e) {
                            Log.debug("Plugin removal: could not delete: {}", dir);
                            throw e;
                        }
                        return FileVisitResult.CONTINUE;
                    }
                } );
            }
            return Files.notExists( dir ) || Files.deleteIfExists( dir );
        }
        catch ( IOException e )
        {
            return Files.notExists( dir );
        }
    }

    /**
     * Registers a PluginListener, which will now start receiving events regarding plugin creation and destruction.
     *
     * When the listener was already registered, this method will have no effect.
     *
     * @param listener the listener to be notified (cannot be null).
     */
    public void addPluginListener( PluginListener listener )
    {
        pluginListeners.add( listener );
    }

    /**
     * Deregisters a PluginListener, which will no longer receive events.
     *
     * When the listener was never added, this method will have no effect.
     *
     * @param listener the listener to be removed (cannot be null).
     */
    public void removePluginListener( PluginListener listener )
    {
        pluginListeners.remove( listener );
    }

    /**
     * Registers a PluginManagerListener, which will now start receiving events regarding plugin management.
     *
     * @param listener the listener to be notified (cannot be null).
     */
    public void addPluginManagerListener( PluginManagerListener listener )
    {
        pluginManagerListeners.add( listener );
        if ( isExecuted() )
        {
            firePluginsMonitored(listener);
        }
    }

    /**
     * Deregisters a PluginManagerListener, which will no longer receive events.
     *
     * When the listener was never added, this method will have no effect.
     *
     * @param listener the listener to be notified (cannot be null).
     */
    public void removePluginManagerListener( PluginManagerListener listener )
    {
        pluginManagerListeners.remove( listener );
    }

    /**
     * Notifies all registered PluginListener instances that a new plugin was created.
     *
     * @param name The name of the plugin
     * @param plugin the plugin.
     */
    void firePluginCreatedEvent( String name, Plugin plugin )
    {
        for ( final PluginListener listener : pluginListeners )
        {
            try
            {
                listener.pluginCreated( name, plugin );
            }
            catch ( Exception ex )
            {
                Log.warn( "An exception was thrown when one of the pluginManagerListeners was notified of a 'created' event for plugin '{}'!", name, ex );
            }
        }
    }

    /**
     * Notifies all registered PluginListener instances that a plugin was destroyed.
     *
     * @param name The name of the plugin
     * @param plugin the plugin.
     */
    void firePluginDestroyedEvent( String name, Plugin plugin )
    {
        for ( final PluginListener listener : pluginListeners )
        {
            try
            {
                listener.pluginDestroyed( name, plugin );
            }
            catch ( Exception ex )
            {
                Log.warn( "An exception was thrown when one of the pluginManagerListeners was notified of a 'destroyed' event for plugin '{}'!", name, ex );
            }
        }
    }

    /**
     * Notifies all registered PluginManagerListener instances that the service monitoring for plugin changes completed a
     * periodic check.
     */
    void firePluginsMonitored()
    {
        // Set that at least one iteration was done. That means that "all available" plugins
        // have been loaded by now.
        if ( !XMPPServer.getInstance().isSetupMode() )
        {
            executed = true;
        }

        for ( final PluginManagerListener listener : pluginManagerListeners )
        {
            firePluginsMonitored(listener);
        }
    }

    private void firePluginsMonitored(final PluginManagerListener listener) {
        try
        {
            listener.pluginsMonitored();
        }
        catch ( Exception ex )
        {
            Log.warn( "An exception was thrown when one of the pluginManagerListeners was notified of a 'monitored' event!", ex );
        }
    }

    public boolean isMonitorTaskRunning()
    {
        return pluginMonitor.isTaskRunning();
    }
}
