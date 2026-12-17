/*
 * Copyright 2016 SimplifyOps, Inc. (http://simplifyops.com)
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

package rundeck.services

import com.codahale.metrics.MetricRegistry
import com.dtolabs.rundeck.core.common.FrameworkProject
import com.dtolabs.rundeck.core.common.INodeSet
import com.dtolabs.rundeck.core.common.IProjectNodes
import com.dtolabs.rundeck.core.common.IProjectNodesFactory
import com.dtolabs.rundeck.core.common.IRundeckProjectConfig
import com.dtolabs.rundeck.core.common.NodeSourceLoader
import com.dtolabs.rundeck.core.common.ProjectNodeSupport
import com.dtolabs.rundeck.core.common.SourceDefinition
import com.dtolabs.rundeck.core.nodes.ProjectNodeService
import com.dtolabs.rundeck.core.plugins.Closeables
import com.dtolabs.rundeck.core.plugins.configuration.Property
import com.dtolabs.rundeck.core.plugins.configuration.PropertyResolverFactory
import com.dtolabs.rundeck.core.plugins.configuration.PropertyScope
import com.dtolabs.rundeck.core.plugins.configuration.StringRenderingConstants
import com.dtolabs.rundeck.core.resources.ResourceModelSourceService
import com.dtolabs.rundeck.core.resources.SourceFactory
import com.dtolabs.rundeck.plugins.ServiceNameConstants
import com.dtolabs.rundeck.plugins.util.PropertyBuilder
import com.google.common.cache.CacheBuilder
import com.google.common.cache.CacheLoader
import com.google.common.cache.LoadingCache
import com.google.common.cache.RemovalCause
import com.google.common.cache.RemovalListener
import com.google.common.cache.RemovalNotification
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.ListenableFutureTask
import groovy.transform.CompileStatic
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import org.rundeck.app.config.SysConfigProp
import org.rundeck.app.config.SystemConfig
import org.rundeck.app.config.SystemConfigurable
import org.rundeck.app.spi.Services
import org.rundeck.core.projects.ProjectConfigurable
import org.rundeck.core.projects.ProjectPluginListConfigurable
import org.springframework.beans.factory.InitializingBean
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.core.task.AsyncTaskExecutor
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import rundeck.services.nodes.CachedProjectNodes

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Provides asynchronous loading and caching of nodesets for projects
 */
class NodeService implements InitializingBean, ProjectConfigurable, IProjectNodesFactory, ProjectNodeService, ProjectPluginListConfigurable, SystemConfigurable {
    public static final String PROJECT_NODECACHE_DELAY = 'project.nodeCache.delay'
    public static final String PROJECT_NODECACHE_ENABLED = 'project.nodeCache.enabled'
    public static final String PROJECT_NODECACHE_FIRSTLOAD_SYNCH = 'project.nodeCache.firstLoadSynch'
    static transactional = false
    public static final String DEFAULT_CACHE_SPEC = "refreshInterval=30s"
    /** Micrometer gauge: node count per project, tagged {@code project}. */
    public static final String PROJECT_NODES_GAUGE = 'rundeck.project.nodes'
    /** Micrometer gauge: epoch seconds of the last completed node load per project, including loads with failed sources, tagged {@code project}. */
    public static final String PROJECT_NODES_LAST_LOAD_GAUGE = 'rundeck.project.nodes.last_load_timestamp_seconds'
    /** Config key (rundeck.metrics.project.nodes.enabled) to disable the per-project node gauges, default true. */
    public static final String PROJECT_NODES_METRICS_ENABLED = 'metrics.project.nodes.enabled'
    /** Full System Configuration key for {@link #PROJECT_NODES_METRICS_ENABLED}. */
    public static final String PROJECT_NODES_METRICS_CONFIG_KEY = 'rundeck.' + PROJECT_NODES_METRICS_ENABLED

    def metricService
    @Autowired(required = false)
    MeterRegistry meterRegistry
    def frameworkService
    def configurationService
    def projectManagerService
    def pluginService
    def AsyncTaskExecutor nodeTaskExecutor
    def Services rundeckSpiBaseServicesProvider

    def nodeSourceLoaderService

    @Override
    Map<String, String> getCategories() {
        [enabled: 'resourceModelSource', delay: 'resourceModelSource', firstLoadSynch: 'resourceModelSource', loadThreads: 'resourceModelSource']
    }
    @Override
    List<Property> getProjectConfigProperties() {
        [
                PropertyBuilder.builder().with {
                    booleanType 'enabled'
                    title 'Use Asynchronous Cache'
                    description 'Use asynchronous cache for all Node Source results in this project'
                    required(false)
                    defaultValue 'true'
                    renderingOption(StringRenderingConstants.GROUP_NAME, 'Node Sources')
                }.build(),
                PropertyBuilder.builder().with {
                    integer 'delay'
                    title 'Cache Delay'
                    description 'Delay in seconds, at least 30.\n\nRefresh results after this many seconds have passed. Results may be this many seconds old. Cache refreshes no more frequently that 30s.'
                    required(false)
                    defaultValue '30'
                    renderingOption(StringRenderingConstants.GROUP_NAME, 'Node Sources')
                }.build(),
                PropertyBuilder.builder().with {
                    booleanType  'firstLoadSynch'
                    title 'Synchronous First Load'
                    description 'When the cache is empty, forces the first load to happen synchronously to prevent empty node results.'
                    required(false)
                    defaultValue 'true'
                    renderingOption(StringRenderingConstants.GROUP_NAME, 'Node Sources')
                }.build(),
                PropertyBuilder.builder().with {
                    integer 'loadThreads'
                    title 'Load Threads'
                    description "Number of Node Sources queried concurrently when loading nodes.\n\nThe default of 1 queries Node Sources one at a time. Higher values reduce load time for projects with many Node Sources, but increase concurrent requests to the systems behind them, which may throttle. At most ${ProjectNodeSupport.MAX_LOAD_THREADS} Node Sources are queried in parallel at once in each project."
                    required(false)
                    defaultValue '1'
                    renderingOption(StringRenderingConstants.GROUP_NAME, 'Node Sources')
                }.build()
        ]
    }
    String serviceName= ServiceNameConstants.ResourceModelSource
    String propertyPrefix = FrameworkProject.RESOURCES_SOURCE_PROP_PREFIX

    @Override
    Map<String, String> getPropertiesMapping() {
        ['delay': PROJECT_NODECACHE_DELAY, 'enabled': PROJECT_NODECACHE_ENABLED, 'firstLoadSynch': PROJECT_NODECACHE_FIRSTLOAD_SYNCH, 'loadThreads': ProjectNodeSupport.PROJECT_RESOURCES_LOAD_THREADS]
    }

    //basic creation, created via spec string in afterPropertiesSet()
    private LoadingCache<String, CachedProjectNodes> nodeCache =
            CacheBuilder.newBuilder()
                        .refreshAfterWrite(30, TimeUnit.SECONDS)
                        .build(
                    new CacheLoader<String, CachedProjectNodes>() {
                        public CachedProjectNodes load(String key) {
                            return loadNodes(key,null);
                        }
                    }
            );


    // Latest values per project, read by that project's gauges. Scrapes read these only; they never trigger a node
    // source load. Registration and removal run inside the map's per-key atomic operations, so a late load cannot
    // re-create a deleted project's gauges.
    private final ConcurrentHashMap<String, ProjectNodeValues> projectNodeSamples = new ConcurrentHashMap<>()

    /**
     * Counts a project's node cache invalidations, so loads that started before one can be told from current loads.
     */
    static class ProjectNodeGeneration {
        /** Incremented, under the instance's lock, each time the project's node cache is invalidated. */
        volatile long value
    }

    private final ConcurrentHashMap<String, ProjectNodeGeneration> projectNodeGenerations = new ConcurrentHashMap<>()

    private ProjectNodeGeneration projectNodeGeneration(final String project) {
        projectNodeGenerations.computeIfAbsent(project) { new ProjectNodeGeneration() }
    }

    /**
     * What the last load of a project published, read by that project's gauges.
     */
    static class ProjectNodeValues {
        /** Number of nodes in the loaded node set; a partial set after a partly failed load. */
        volatile int count
        /** Epoch seconds when the load completed, also when some sources failed; 0 before the first load. */
        volatile long lastLoad
    }

    private File _frameworkVarDir

    private File getFrameworkVarDir(){
        if (null == _frameworkVarDir) {
            // loaded after startup to avoid repeated queries for framework props value which would not change
            _frameworkVarDir = frameworkService.getFrameworkVarDir()
        }
        return _frameworkVarDir
    }

    @Override
    void afterPropertiesSet() throws Exception {
        def spec = configurationService?.getString('nodeService.nodeCache.spec', DEFAULT_CACHE_SPEC)?:DEFAULT_CACHE_SPEC

        log.debug("nodeCache: creating from spec: ${spec}")

        nodeCache = CacheBuilder.from(spec)
                                .recordStats()
                                .removalListener(
                new RemovalListener<String, CachedProjectNodes>() {
                    @Override
                    void onRemoval(final RemovalNotification<String, CachedProjectNodes> notification) {
                        //a refresh that keeps the same value still reports it as replaced, do not close it then
                        if (notification.cause == RemovalCause.REPLACED &&
                            nodeCache.getIfPresent(notification.key).is(notification.value)) {
                            return
                        }
                        Closeables.closeQuietly(notification.getValue()?.nodeSupport)
                    }
                }
        )
                                .build(
                new CacheLoader<String, CachedProjectNodes>() {
                    public CachedProjectNodes load(String key) {
                        return loadNodes(key,null);
                    }

                    @Override
                    ListenableFuture<CachedProjectNodes> reload(final String key, final CachedProjectNodes oldValue)
                            throws Exception
                    {
                        if (needsReload(key, oldValue)) {
                            ListenableFutureTask<CachedProjectNodes> task = ListenableFutureTask.create{ loadNodes(key,oldValue) }
                            nodeTaskExecutor.execute(task);
                            return task;
                        } else {
                            return Futures.immediateFuture(oldValue)
                        }
                    }
                }
        )

        MetricRegistry registry = metricService?.getMetricRegistry()
        Util.addCacheMetrics(this.class.name + ".nodeCache", registry, nodeCache)
    }
    boolean isCacheEnabled(IRundeckProjectConfig projectConfig){
        def globalEnabled = configurationService.getBoolean('nodeService.nodeCache.enabled', true)
        return globalEnabled && projectNodeCacheEnabledConfig(projectConfig)
    }

    boolean isCacheFirstloadSynchEnabled(IRundeckProjectConfig projectConfig, Boolean defval) {
        projectConfig.hasProperty(PROJECT_NODECACHE_FIRSTLOAD_SYNCH) ?
        Boolean.parseBoolean(projectConfig.getProperty(PROJECT_NODECACHE_FIRSTLOAD_SYNCH)) :
        defval
    }

    boolean needsReload(String project, CachedProjectNodes oldNodes) {
        if (oldNodes.loading) {
            log.debug("first load still running, not reloading for ${project}")
            return false
        }
        def framework = frameworkService.getRundeckFramework()
        def rdprojectconfig = framework.projectManager.loadProjectConfig(project)
        def now = new Date()
        def delay = projectNodeCacheDelayConfig(rdprojectconfig)
        def loadedTime = oldNodes.loadedTime ?: oldNodes.cacheTime
        log.debug("check needs reload ${project} delay ${delay}, elapsed ${now.time - loadedTime.time}...")
        if(rdprojectconfig.configLastModifiedTime > oldNodes.cacheTime){
            log.debug("config changed, forcing node reload for ${project}")
            //refresh if config has changed
            return true
        }
        if(now.time - loadedTime.time < delay){
            log.debug("within cache duration, not reloading for ${project}")
            return false
        }
        log.debug("Elapsed cache duration, will reload for ${project}")
        return true
    }

    /**
     * Return project config for node cache delay
     * @param project
     * @return
     */
    long projectNodeCacheDelayConfig(final IRundeckProjectConfig projectConfig) {
        projectConfig.hasProperty(PROJECT_NODECACHE_DELAY)?
                Long.parseLong(projectConfig.getProperty(PROJECT_NODECACHE_DELAY))*1000 :
        (30*1000)
    }
    /**
     * Return project config for node cache delay
     * @param project
     * @param s @return
     */
    boolean projectNodeCacheEnabledConfig(final IRundeckProjectConfig projectConfig) {
        projectConfig.hasProperty(PROJECT_NODECACHE_ENABLED)?
                Boolean.parseBoolean(projectConfig.getProperty(PROJECT_NODECACHE_ENABLED)) :
        true
    }

    /**
     * Create the project nodes object for a project.
     * @param project project name
     * @param oldValue old value if present, null if this is the first load
     * @return project nodes object
     */
    CachedProjectNodes loadNodes(final String project, final CachedProjectNodes oldValue) {
        //the invalidation generation this load starts under: a load that finishes after an invalidation must not
        //publish its obsolete node count, whichever instance it runs on (first load or cache refresh)
        long loadGeneration = projectNodeGeneration(project).value
        def framework = frameworkService.getRundeckFramework()
        def rdprojectconfig = framework.getFrameworkProjectMgr().loadProjectConfig(project)
        def enabled = isCacheEnabled(rdprojectconfig)
        log.debug("loadNodes for ${project}... (cacheEnabled: ${enabled})")

        def resourceModelSourceService = framework.getResourceModelSourceService()

        def nodeSupport = new ProjectNodeSupport(
            getFrameworkVarDir(),
            rdprojectconfig,
            framework.getResourceFormatGeneratorService(),
            resourceModelSourceService,
            nodeSourceLoaderService
        )

        def preloadedNodes = null

        if(enabled){
            /**
             * Use a loading cache to preload data if it is cached on disk
             */
            def loadingCache = nodeSupport.createCachingSource(
                    SourceFactory.staticSource(null),
                    "cache",
                    "(cache)",
                    SourceFactory.CacheType.LOAD_ONLY,
                    false
            )
            preloadedNodes = loadingCache.nodes

        }

        log.debug("Preload nodes cache for ${project} size: ${preloadedNodes?.nodes?.size() ?: 0}")

        /**
         * Create a caching source to write data loaded from nodeSupport to disk when successful
         */
        def source = ProjectNodeSupport.asModelSource(nodeSupport)
        if(enabled) {
            source = nodeSupport.createCachingSource(
                    source,
                    "cache",
                    "(cache)",
                    SourceFactory.CacheType.STORE_ONLY,
                    true
            )
        }

        /**
         * actual object used for project node loading, using preloaded node data,
         * and writing successful loads to disk.  Uses nodeSupport as delegate for other IProjectNodes method calls.
         */
        def cachedNodes = new CachedProjectNodes(
                cacheTime: new Date(),
                nodeSupport: nodeSupport,
                doCache: enabled,
                nodes: preloadedNodes,
                source: source
        )

        //record gauges on every reload, cached refresh or uncached getNodeSet()
        cachedNodes.onLoad = { INodeSet loaded -> onProjectNodesLoaded(project, loaded, loadGeneration) }

        /**
         * asynchronous first load, unless disabled by configuration
         */
        def asynchronousFirstLoad = configurationService.getBoolean('nodeService.nodeCache.firstLoadAsynch', false)
        //project config will override app config
        asynchronousFirstLoad = !isCacheFirstloadSynchEnabled(rdprojectconfig, !asynchronousFirstLoad)
        def firstLoadInBg = null==oldValue && (preloadedNodes?.nodes?.size()>0 || asynchronousFirstLoad)
        if(null==oldValue && !firstLoadInBg){
            log.debug("Empty preload cache, loading nodes synchronously for $project ...")
        }

        Closure clos = {
            long start=System.currentTimeMillis()
            def result = cachedNodes.reloadNodeSet()
            log.debug("Finish reloadNodeSet for ${project} in ${System.currentTimeMillis()-start}")
            result
        }
        if (firstLoadInBg) {
            //want to return something asap, and have some cache data, so perform first reload in background thread
            cachedNodes.loading = true
            nodeTaskExecutor.execute {
                try {
                    metricService?.withTimer(this.class.name, "project.${project}.loadNodes", clos) ?: clos()
                } finally {
                    //count the cache delay from when the first load finished; cacheTime stays the load start, so a
                    //config change made during the load still triggers a reload
                    cachedNodes.loadedTime = new Date()
                    cachedNodes.loading = false
                }
            }
        } else {
            //we are refreshing the data in asynch thread already, so can perform this synchronously
            //or we have no preloaded cache data, so force synchronous first load
            metricService?.withTimer(this.class.name, "project.${project}.loadNodes", clos) ?: clos()
        }

        cachedNodes
    }

    @Override
    void refreshProjectNodes(final String name) {
        //bump first: loads already running, including a cache refresh not yet stored, then fail the generation check
        def generation = projectNodeGeneration(name)
        synchronized (generation) {
            generation.value++
        }
        nodeCache.invalidate(name)
        removeProjectNodeGaugesIfDeleted(name)
    }

    /**
     * Called after every reload of a project's nodes. Records the node count of the loaded set, which for a partly
     * failed load is the partial set that the UI also shows.
     * {@link ProjectNodeSupport} catches source failures and returns a partial or empty merged set.
     * Never throws, so metrics cannot break node loading.
     * @param project project name
     * @param loaded the freshly loaded node set
     * @param loadGeneration the invalidation generation the load started under, null to publish unconditionally
     */
    void onProjectNodesLoaded(final String project, final INodeSet loaded, final Long loadGeneration = null) {
        try {
            recordProjectNodeCount(project, loaded, loadGeneration)
        } catch (Exception e) {
            log.warn("Unable to record node count metrics for project ${project}: ${e.message}")
        }
    }

    /**
     * Record the node count after a load of a project's nodes. Registers the per-project gauges on first use.
     * The last load timestamp advances on every load, also when sources failed, so it shows when the project's nodes
     * were last loaded.
     * No-op without a MeterRegistry. When disabled via {@link #PROJECT_NODES_METRICS_ENABLED}, removes any gauges
     * registered earlier instead of recording.
     * @param project project name
     * @param nodes the freshly loaded node set
     * @param loadGeneration the invalidation generation the load started under. The load publishes only if the
     * project was not invalidated since, checked atomically with the write. Null publishes unconditionally.
     */
    @CompileStatic
    void recordProjectNodeCount(final String project, final INodeSet nodes, final Long loadGeneration = null) {
        if (!meterRegistry) {
            return
        }
        if (!projectNodeMetricsEnabled()) {
            //disabled at runtime: drop the gauges instead of leaving them exposed with frozen values
            removeAllProjectNodeGauges()
            return
        }
        //a load that started before an invalidation must not even register gauges. Rechecked atomically at the write.
        if (loadGeneration != null && projectNodeGeneration(project).value != loadGeneration) {
            return
        }
        //common case: already registered, so no project lookup per load. A project removed meanwhile only leaves
        //this load writing to a sample that is no longer registered.
        def sample = projectNodeSamples.get(project)
        if (sample == null) {
            //checked inside the per-key atomic registration: a load that read "enabled" before a runtime disable, or
            //finishes after project deletion, must not register gauges
            //the project lookup is a DB query that runs under the map's bin lock on purpose: it must be atomic with the
            //registration. It runs once per project, and loads of registered projects take the lock-free get above.
            sample = projectNodeSamples.computeIfAbsent(project) { String key ->
                (projectNodeMetricsEnabled() && projectExists(key)) ? registerProjectNodeGauges(key) : null
            }
            if (sample == null) {
                return
            }
            //a disable whose cleanup ran while this registration was in progress did not see the new entry. The entry is
            //in the map now, so a repeat check here either sees the disable and cleans up, or the disable has not
            //started its cleanup yet and will find the entry.
            if (!projectNodeMetricsEnabled()) {
                removeAllProjectNodeGauges()
                return
            }
        }
        //overlapping loads of one project write the pair together, so the stored pair always comes from a single load.
        //Each gauge reads its own field, so one scrape can still pair a count and a timestamp of two consecutive loads.
        def generation = projectNodeGeneration(project)
        synchronized (generation) {
            //an invalidation bumps the generation under this lock, so a load that started before it cannot publish after
            if (loadGeneration != null && generation.value != loadGeneration) {
                return
            }
            synchronized (sample) {
                sample.count = nodes?.nodes?.size() ?: 0
                sample.lastLoad = (long) (System.currentTimeMillis() / 1000)
            }
        }
    }

    /**
     * Register one project's two gauges, which read the returned values.
     */
    private ProjectNodeValues registerProjectNodeGauges(final String project) {
        def values = new ProjectNodeValues()
        def tags = [Tag.of('project', project)]
        Gauge.builder(PROJECT_NODES_GAUGE, values) { ProjectNodeValues v -> v.count as double }
             .tags(tags).register(meterRegistry)
        Gauge.builder(PROJECT_NODES_LAST_LOAD_GAUGE, values) { ProjectNodeValues v -> v.lastLoad as double }
             .tags(tags).register(meterRegistry)
        values
    }

    /**
     * @param project project name
     * @return true if the framework project manager knows the project
     */
    private boolean projectExists(final String project) {
        frameworkService.getRundeckFramework().frameworkProjectMgr.existsFrameworkProject(project)
    }

    /**
     * Enabled by default.
     */
    private boolean projectNodeMetricsEnabled() {
        configurationService.getBoolean(PROJECT_NODES_METRICS_ENABLED, true)
    }

    /**
     * Drop the gauges for a project that no longer exists, so they do not linger as stale series.
     * Called from {@link #refreshProjectNodes}, which project deletion triggers inside the deleting transaction. Never
     * throws, so metrics cannot break project delete, create or config save. Until
     * that transaction commits, another thread's load still sees the project, and may register its gauges after
     * this ran. So inside a transaction the check runs after the commit, when no load can still see the project.
     */
    private void removeProjectNodeGaugesIfDeleted(final String project) {
        if (!meterRegistry) {
            return
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                void afterCommit() {
                    removeGaugesWhenProjectGone(project)
                }
            })
        } else {
            removeGaugesWhenProjectGone(project)
        }
    }

    /**
     * Remove the gauges of a project if it no longer exists, atomically with respect to a concurrent registration
     * for the same project. Runs after the delete transaction commits, when {@link #projectExists} is accurate.
     * @param project project name
     */
    private void removeGaugesWhenProjectGone(final String project) {
        //runs in afterCommit, after the project row is deleted: a failure here must not surface to the caller
        try {
            //refreshProjectNodes also runs on project create, config save and load, where the project exists. Look it up
            //outside the map's bin lock, so those calls never hold the lock during a DB query. Do not skip this on an
            //untracked project: a first registration may be in progress and not published yet.
            if (projectExists(project)) {
                return
            }
            //the project looks deleted, so this is the delete path. computeIfPresent waits for a registration in
            //progress for this key, then looks up again under the bin lock, so removal is atomic with that registration
            //and a project recreated meanwhile keeps its gauges.
            projectNodeSamples.computeIfPresent(project) { String key, ProjectNodeValues sample ->
                if (projectExists(key)) {
                    return sample
                }
                removeProjectNodeMeters(key)
                null
            }
        } catch (Exception e) {
            log.warn("Unable to remove node count metrics for project ${project}: ${e.message}")
        }
    }

    /**
     * Remove the gauges of every tracked project, when the metrics are disabled at runtime.
     */
    private void removeAllProjectNodeGauges() {
        projectNodeSamples.keySet().each { String project ->
            projectNodeSamples.computeIfPresent(project) { String key, ProjectNodeValues sample ->
                removeProjectNodeMeters(key)
                null
            }
        }
    }

    /**
     * Remove one project's gauges from the registry.
     */
    private void removeProjectNodeMeters(final String project) {
        [PROJECT_NODES_GAUGE, PROJECT_NODES_LAST_LOAD_GAUGE].each { String name ->
            meterRegistry.find(name).tag('project', project).meters().each { meterRegistry.remove(it) }
        }
    }

    /**
     * Exposes {@code rundeck.metrics.project.nodes.enabled} on the System Configuration page.
     */
    @Override
    List<SysConfigProp> getSystemConfigProps() {
        [
            SystemConfig.builder().with {
                key PROJECT_NODES_METRICS_CONFIG_KEY
                label "Project Node Count Metrics"
                description "Expose rundeck_project_nodes and " +
                    "rundeck_project_nodes_last_load_timestamp_seconds gauges, tagged by project, on /monitoring/prometheus. One series per project."
                defaultValue "true"
                required false
                restart false
                datatype "Boolean"
                visibility 'Advanced'
                category 'Metrics'
                authRequired "app_admin"
                build()
            }
        ] as List<SysConfigProp>
    }

    INodeSet getNodeSet(final String name) {
        getNodes(name).nodeSet
    }

    @Override
    INodeSet getNodeSet(String name, List<String> excludePlugins) {
        getNodes(name).nodeSet
    }

    IProjectNodes getNodes(final String name) {
        def framework = frameworkService.getRundeckFramework()
        if (!framework.frameworkProjectMgr.existsFrameworkProject(name)) {
            throw new IllegalArgumentException("Project does not exist: " + name)
        }
        def result = nodeCache.get(name)
        if (!result) {
            throw new IllegalArgumentException("Project does not exist: " + name)
        }
        result
    }

}
