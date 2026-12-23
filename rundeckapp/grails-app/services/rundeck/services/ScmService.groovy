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

import com.dtolabs.rundeck.core.authorization.AuthContextProvider
import com.dtolabs.rundeck.core.utils.ClientErrorMessages
import com.dtolabs.rundeck.core.common.PropertyRetriever
import com.dtolabs.rundeck.core.authorization.UserAndRolesAuthContext
import com.dtolabs.rundeck.core.jobs.JobReference
import com.dtolabs.rundeck.core.plugins.CloseableProvider
import com.dtolabs.rundeck.core.plugins.Closeables
import com.dtolabs.rundeck.core.plugins.configuration.ConfigurationException
import com.dtolabs.rundeck.core.plugins.configuration.Property
import com.dtolabs.rundeck.plugins.scm.JobExportReference
import com.dtolabs.rundeck.core.jobs.JobRevReference
import com.dtolabs.rundeck.core.plugins.configuration.PropertyScope
import com.dtolabs.rundeck.core.plugins.configuration.Validator
import com.dtolabs.rundeck.core.plugins.views.Action
import com.dtolabs.rundeck.core.plugins.views.BasicInputView
import com.dtolabs.rundeck.plugins.jobs.JobChangeListener
import com.dtolabs.rundeck.plugins.scm.JobChangeEvent
import com.dtolabs.rundeck.plugins.scm.JobImportReference
import com.dtolabs.rundeck.plugins.scm.JobImportState
import com.dtolabs.rundeck.plugins.scm.JobScmReference
import com.dtolabs.rundeck.plugins.scm.JobSerializer
import com.dtolabs.rundeck.plugins.scm.JobState
import com.dtolabs.rundeck.plugins.scm.ScmDiffResult
import com.dtolabs.rundeck.plugins.scm.ScmExportPlugin
import com.dtolabs.rundeck.plugins.scm.ScmExportPluginFactory
import com.dtolabs.rundeck.plugins.scm.ScmExportResult
import com.dtolabs.rundeck.plugins.scm.ScmExportSynchState
import com.dtolabs.rundeck.plugins.scm.ScmImportDiffResult
import com.dtolabs.rundeck.plugins.scm.ScmImportPlugin
import com.dtolabs.rundeck.plugins.scm.ScmImportPluginFactory
import com.dtolabs.rundeck.plugins.scm.ScmImportSynchState
import com.dtolabs.rundeck.plugins.scm.ScmImportTrackedItem
import com.dtolabs.rundeck.plugins.scm.ScmOperationContext
import com.dtolabs.rundeck.plugins.scm.ScmOperationContextBuilder
import com.dtolabs.rundeck.plugins.scm.ScmPluginException
import com.dtolabs.rundeck.plugins.scm.ScmPluginInvalidInput
import com.dtolabs.rundeck.plugins.scm.ScmUserInfo
import com.dtolabs.rundeck.plugins.scm.ScmUserInfoMissing
import com.dtolabs.rundeck.core.plugins.DescribedPlugin
import com.dtolabs.rundeck.core.plugins.ValidatedPlugin
import com.dtolabs.rundeck.server.plugins.services.ScmExportPluginProviderService
import com.dtolabs.rundeck.server.plugins.services.ScmImportPluginProviderService
import groovy.transform.CompileStatic
import org.hibernate.ObjectNotFoundException
import org.rundeck.app.components.RundeckJobDefinitionManager
import org.rundeck.app.data.providers.v1.user.UserDataProvider
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import rundeck.ScheduledExecution
import rundeck.User
import rundeck.data.job.reference.JobRevReferenceImpl
import rundeck.services.scm.ContextJobImporter
import rundeck.services.scm.ResolvedJobImporter
import rundeck.services.scm.ScmPluginConfig
import rundeck.services.scm.ScmPluginConfigData
import rundeck.services.scm.ScmSecurityConfigLookup
import rundeck.services.scm.ScmUser

import java.nio.file.Path
import java.util.function.Function
import java.util.function.Predicate


/**
 * Manages scm integration
 */
class ScmService {
    public static final String EXPORT = 'export'
    public static final String IMPORT = 'import'
    public static final String IMPORT_PREF = 'scm.import'
    public static final String EXPORT_PREF = 'scm.export'
    public static final String STORAGE_NAME_IMPORT = 'scm-import'
    public static final String STORAGE_NAME_EXPORT = 'scm-export'
    public static final Map<String, String> PREFIXES = [export: EXPORT_PREF, import: IMPORT_PREF]
    public static final Map<String, String> STORAGE_NAMES = [export: STORAGE_NAME_EXPORT, import: STORAGE_NAME_IMPORT]
    public static final ArrayList<String> INTEGRATIONS = [EXPORT, IMPORT]


    def JobEventsService jobEventsService
    def ContextJobImporter scmJobImporter
    ConfigurationService configurationService
    def frameworkService
    AuthContextProvider rundeckAuthContextProvider
    ScmExportPluginProviderService scmExportPluginProviderService
    ScmImportPluginProviderService scmImportPluginProviderService
    PluginService pluginService
    ScheduledExecutionService scheduledExecutionService
    JobMetadataService jobMetadataService
    PluginConfigService pluginConfigService
    def StorageService storageService
    RundeckJobDefinitionManager rundeckJobDefinitionManager
    UserDataProvider userDataProvider
    final Set<String> initedProjects = Collections.synchronizedSet(new HashSet())
    /**
     * Tracks projects/integrations that recently failed to connect to their SCM remote, keyed by
     * "project-integration", mapped to the epoch millis timestamp of the next allowed retry attempt.
     * Consulted by {@link #initProject} to short-circuit repeated network calls while the remote
     * is unreachable, without requiring the plugin to be permanently disabled (RUN-4525).
     */
    final Map<String, Long> scmRetryState = Collections.synchronizedMap([:])
    Map<String, CloseableProvider<ScmExportPlugin>> loadedExportPlugins = Collections.synchronizedMap([:])
    Map<String, CloseableProvider<ScmImportPlugin>> loadedImportPlugins = Collections.synchronizedMap([:])
    Map<String, JobChangeListener> loadedExportListeners = Collections.synchronizedMap([:])
    Map<String, JobChangeListener> loadedImportListeners = Collections.synchronizedMap([:])

    def initialize() {
        if(!isScmInitDeferred()) {
            for (String project : frameworkService.projectNames()) {
                initProject(project)
            }
        }
    }

    boolean isScmInitDeferred(){
        return configurationService.getBoolean("scm.startup.initDeferred", false)
    }

    /**
     * Initialize integrations for the project.
     * @param project
     */
    def initProject(String project){
        for (String integration : INTEGRATIONS) {
            initProject(project, integration)
        }
    }

    def initProject(String project, String integration){
        def pluginConfig = loadScmConfig(project, integration)
        if (!pluginConfig?.enabled) {
            initedProjects.remove(integration + '/' + project)
            return false
        }
        if (isInRetryCooldown(project, integration)) {
            return false
        }
        synchronized (initedProjects) {
            if (initedProjects.contains(integration + '/' + project)) {
                return true
            }
        }

        log.debug("Loading '${integration}' plugin ${pluginConfig.type} for ${project}...")

        def username = pluginConfig.getSetting("username")
        def roles = pluginConfig.getSettingList("roles")

        if (!username || !roles) {
            log.error(
                    "SCM ${integration} config not valid (missing username or roles) for project: ${project}: ${pluginConfig}"
            )
            return false
        }

        try {
            def context = scmOperationContext(username, roles, project)
            try{
                initPlugin(integration, context, pluginConfig.type, pluginConfig.config, true, false)
            }catch(ScmPluginException validationException){
                log.error("Unable to initialize SCM for project ${project} for integration ${integration}", validationException)
                return false
            }
            initedProjects.add(integration + '/' + project)
            clearRetryState(project, integration)
            return true
        } catch (Throwable e) {
            log.error(
                    "Failed to initialize SCM ${integration} plugin ${pluginConfig.type} for ${project}: ${e.message}",
                    e
            )
        }
    }

    /**
     * @return true if project/integration recently failed to connect and is still within its
     * slow-poll cooldown window (RUN-4525)
     */
    boolean isInRetryCooldown(String project, String integration) {
        Long nextRetryAt = scmRetryState.get(project + '-' + integration)
        nextRetryAt != null && System.currentTimeMillis() < nextRetryAt
    }

    /**
     * @return true if project/integration has a recorded slow-poll retry-state entry (whether or not
     * its cooldown window has elapsed) — i.e. it previously failed and has not yet succeeded or had
     * its config change. Used to tell a fresh fast-retry attempt apart from a slow-poll retry attempt
     * (which should be a single try, not another full fast-retry burst) (RUN-4525).
     */
    boolean hasRetryState(String project, String integration) {
        scmRetryState.containsKey(project + '-' + integration)
    }

    /**
     * Record that project/integration failed to connect, and should not be retried again until nextRetryAt.
     */
    void markRetryFailure(String project, String integration, long nextRetryAt) {
        scmRetryState.put(project + '-' + integration, nextRetryAt)
    }

    /**
     * Clear any recorded retry/cooldown state for project/integration, e.g. after a successful
     * connection or a plugin config change.
     */
    void clearRetryState(String project, String integration) {
        scmRetryState.remove(project + '-' + integration)
    }

    ScmExportPlugin getLoadedExportPluginFor(String project){
        initProject(project, EXPORT)
        loadedExportPlugins[project]?.provider
    }
    ScmImportPlugin getLoadedImportPluginFor(String project){
        initProject(project, IMPORT)
        loadedImportPlugins[project]?.provider
    }

    def listPlugins(String integration) {
        switch (integration) {
            case EXPORT:
                return pluginService.listPlugins(ScmExportPluginFactory, scmExportPluginProviderService)
            case IMPORT:
                return pluginService.listPlugins(ScmImportPluginFactory, scmImportPluginProviderService)
        }
    }

    def getPluginDescriptor(String integration, String type) {
        switch (integration) {
            case EXPORT:
                return getExportPluginDescriptor(type)
            case IMPORT:
                return getImportPluginDescriptor(type)
        }
    }

    def getExportPluginDescriptor(String type) {
        pluginService.getPluginDescriptor(
                type,
                scmExportPluginProviderService
        )
    }

    def getImportPluginDescriptor(String type) {
        pluginService.getPluginDescriptor(
                type,
                scmImportPluginProviderService
        )
    }

    def projectHasConfiguredPlugin(String integration, String project) {
        switch (integration) {
            case IMPORT:
                return projectHasConfiguredImportPlugin(project)
            case EXPORT:
                return projectHasConfiguredExportPlugin(project)
        }
    }

    def projectHasConfiguredExportPlugin(String project) {
        // Check persisted config only — do not trigger initProject() here.
        // initProject() calls the git plugin which requires network access; a transient
        // connectivity failure would cause unregisterPlugin() to discard an otherwise valid
        // configuration, forcing users to manually re-activate the plugin after recovery.
        def pluginConfig = loadScmConfig(project, EXPORT)
        return pluginConfig?.enabled ?: false
    }

    def projectHasConfiguredImportPlugin(String project) {
        // Check persisted config only — same reasoning as projectHasConfiguredExportPlugin.
        def pluginConfig = loadScmConfig(project, IMPORT)
        return pluginConfig?.enabled ?: false
    }

    BasicInputView getInputView(UserAndRolesAuthContext auth, String integration, String project, String actionId) {
        switch (integration) {
            case EXPORT:
                return getExportInputView(auth, project, actionId)
            case IMPORT:
                return getImportInputView(auth, project, actionId)
        }

    }

    BasicInputView getExportInputView(UserAndRolesAuthContext auth, String project, String actionId) {
        def plugin = getLoadedExportPluginFor project
        if (plugin) {
            def context = scmOperationContext(auth, project)
            plugin.getInputViewForAction(context, actionId)
        }
    }

    BasicInputView getImportInputView(UserAndRolesAuthContext auth, String project, String actionId) {
        def plugin = getLoadedImportPluginFor project
        if (plugin) {
            def context = scmOperationContext(auth, project)
            plugin.getInputViewForAction(context, actionId)
        }
    }

    def getSetupProperties(String integration, String project, String type) {
        switch (integration) {
            case IMPORT:
                return getImportSetupProperties(project, type)
            case EXPORT:
                return getExportSetupProperties(project, type)
        }
    }

    private def getExportSetupProperties(String project, String type) {
        DescribedPlugin<ScmExportPluginFactory> plugin = getExportPluginDescriptor(type)
        File baseDir = new File(frameworkService.rundeckFramework.frameworkProjectsBaseDir, project)

        plugin.instance.getSetupPropertiesForBasedir(baseDir)
    }

    private def getImportSetupProperties(String project, String type) {
        DescribedPlugin<ScmImportPluginFactory> plugin = getImportPluginDescriptor(type)
        File baseDir = new File(frameworkService.rundeckFramework.frameworkProjectsBaseDir, project)

        plugin.instance.getSetupPropertiesForBasedir(baseDir)
    }

    /**
     * Return the descriptor for the configured plugin for the project, or null
     * @param project project
     * @param integration integration
     * @return description, or null
     */
    def loadProjectPluginDescriptor(String project, String integration) {
        def config = loadScmConfig(project, integration)
        config?.enabled ? getPluginDescriptor(integration,config.type): null
    }
    ScmPluginConfigData loadScmConfig(String project, String integration) {
        pluginConfigService.loadScmConfig(project, pathForConfigFile(integration), PREFIXES[integration])
    }

    private String pathForConfigFile(String integration) {
        if(frameworkService.isClusterModeEnabled()){ //universal config for cluster
            return "etc/scm-${integration}.properties"
        }
        if (frameworkService.serverUUID) {
            return "${frameworkService.serverUUID}/etc/scm-${integration}.properties"
        }
        "etc/scm-${integration}.properties"
    }


    def storeConfig(ScmPluginConfigData scmPluginConfig, String project, String integration) {
        pluginConfigService.storeConfig(scmPluginConfig, project, pathForConfigFile(integration))
    }

    def ValidatedPlugin validatePluginSetup(String integration, String project, String name, Map config) {
        switch (integration) {
            case EXPORT:
                return validateExportPluginSetup(project, name, config)
            case IMPORT:
                return validateImportPluginSetup(project, name, config)

        }
    }

    def ValidatedPlugin validateExportPluginSetup(String project, String name, Map config) {
        return pluginService.validatePlugin(name, scmExportPluginProviderService,
                                            frameworkService.pluginConfigFactory(project, config),
                                            PropertyScope.Instance,
                                            PropertyScope.Project
        )
    }

    def ValidatedPlugin validateImportPluginSetup(String project, String name, Map config) {
        return pluginService.validatePlugin(name, scmImportPluginProviderService,
                                            frameworkService.pluginConfigFactory(project, config),
                                            PropertyScope.Instance,
                                            PropertyScope.Project
        )
    }

    def Validator.Report validatePluginConfigProperties(String project, List<Property> properties, Map config) {
        Validator.validateProperties(
                frameworkService.getFrameworkPropertyResolver(project, config),
                properties,
                PropertyScope.Instance,
                PropertyScope.Project
        )
    }

    private Map validateAndNormalizeScmConfig(
            String integration,
            String project,
            String type,
            Map config,
            boolean enforceProjectContainment = true
    )
            throws ScmPluginInvalidInput
    {
        if (!isGitScmPlugin(integration, type)) {
            return config
        }
        if (!config?.containsKey('dir') || config.dir == null || config.dir.toString().trim().length() == 0) {
            throw invalidScmDir("Base Directory is required.")
        }

        File projectBase = projectBaseDir(project)
        File requestedDir
        try {
            requestedDir = new File(config.dir as String).canonicalFile
        } catch (IOException e) {
            throw invalidScmDir("Base Directory could not be resolved.", e.message)
        }

        if (enforceProjectContainment && !isContainedBy(projectBase, requestedDir)) {
            throw invalidScmDir(
                    "Base Directory must be within the Rundeck project directory: ${projectBase.absolutePath}.",
                    requestedDir.absolutePath
            )
        }

        Map normalized = new LinkedHashMap(config)
        normalized.dir = requestedDir.absolutePath
        normalized
    }

    private boolean isGitScmPlugin(String integration, String type) {
        (integration == EXPORT && type == 'git-export') || (integration == IMPORT && type == 'git-import')
    }

    private File projectBaseDir(String project) {
        new File(frameworkService.rundeckFramework.frameworkProjectsBaseDir, project).canonicalFile
    }

    private static boolean isContainedBy(File parent, File child) {
        Path parentPath = parent.toPath()
        Path childPath = child.toPath()
        childPath.startsWith(parentPath)
    }

    private static ScmPluginInvalidInput invalidScmDir(String message, String detail = null) {
        String fullMessage = detail ? "${message} ${detail}" : message
        new ScmPluginInvalidInput(fullMessage, Validator.errorReport('dir', fullMessage))
    }

    private ScmPluginInvalidInput validateSafeGitReconfiguration(
            String integration,
            String project,
            String type,
            Map config
    ) {
        if (!isGitScmPlugin(integration, type)) {
            return null
        }

        ScmPluginConfigData existingConfig = loadScmConfig(project, integration)
        if (existingConfig?.type != type || !existingConfig.config?.dir) {
            return null
        }

        File existingDir = new File(existingConfig.config.dir as String).canonicalFile
        File requestedDir = new File(config.dir as String).canonicalFile
        if (existingDir != requestedDir) {
            return null
        }

        if (existingConfig.config.url != config.url || existingConfig.config.branch != config.branch) {
            return invalidScmDir(
                    "Base Directory is already used by the current SCM configuration.",
                    "Choose a different directory when changing the Git URL or branch."
            )
        }

        null
    }

    /**
     * Track deleted jobs by repo path
     * Project->[ repoPath -> [id: jobid, jobAndGroupPath: String] ]
     */
    private Map<String, Map<String, Map<String, String>>> deletedJobsCache = Collections.synchronizedMap([:])

    /**
     * cache info about a deleted job for the repo path
     * @param project project name
     * @param path repo path
     * @param ident job info map
     * @return
     */
    private recordDeletedJob(String project, String path, Map ident) {
        if (!deletedJobsCache[project]) {
            deletedJobsCache[project] = Collections.synchronizedMap([:])
        }
        log.debug "Record deleted job ${ident} for ${project}, path: ${path}"
        deletedJobsCache[project][path] = ident
    }

    /**
     * Return a cached job info map for the deleted path, if present
     * @param project project
     * @param path repo path
     * @return job info map
     */
    public Map deletedJobForPath(String project, String path) {
        log.debug "Get deleted job for ${project}, path: ${path}"
        return deletedJobsCache[project]?.get(path)
    }

    /**
     * Remove cache info about deleted jobs
     * @param project project
     * @param paths set of repo paths to forget about
     */
    private void forgetDeletedPaths(String project, Collection<String> paths) {
        log.debug "Forget deleted jobs for ${project}, paths: ${paths}"
        if (deletedJobsCache[project]) {
            paths.each { deletedJobsCache[project].remove(it) }
        }
    }
    /**
     * Track renamed jobs by job id and old repoPath
     *
     * Project -> [ jobid: repopath]
     */
    private Map<String, Map<String, String>> renamedJobsCache = Collections.synchronizedMap([:])

    /**
     * Cache the old repo path for a renamed job
     * @param project project
     * @param jobid job id
     * @param path old path
     * @return
     */
    private recordRenamedJob(String project, String jobid, String path) {
        if (!renamedJobsCache[project]) {
            renamedJobsCache[project] = Collections.synchronizedMap([:])
        }
        log.debug "Record renamed job ${jobid} for ${project}, path: ${path}"
        renamedJobsCache[project][jobid] = path
    }
    /**
     * Return a cached repo path for a job id, if present
     * @param project project
     * @param jobid job id
     * @return repo path for original job name
     */
    public String getRenamedPathForJobId(String project, String jobid) {
        return renamedJobsCache[project]?.get(jobid)
    }
    /**
     * Remove cached repo path about renamed jobs
     * @param project project
     * @param jobids set of job ids
     */
    private void forgetRenamedJobs(String project, Collection<String> jobids) {
        log.debug "Forget renamed jobs for ${project}, paths: ${jobids}"
        if (renamedJobsCache[project]) {
            jobids.each { renamedJobsCache[project].remove(it) }
        }
    }
    /**
     * Return a map of [ jobid: originalPath]
     * @param jobs
     * @return
     */
    Map<String, String> getRenamedJobPathsForProject(String project) {
        new HashMap<>(renamedJobsCache[project] ?: [:])
    }

    /**
     * Create new plugin config and load it
     * @param context context
     * @param config
     * @param modifiedListeners used when running validation, so it doesn't add the plugin to the listeners
     * @param enforceProjectContainment whether a Git base directory must be inside the project directory
     * @param validateSetup whether plugin configuration properties should be validated before loading
     * @return
     */
    def initPlugin(
            String integration,
            ScmOperationContext context,
            String type,
            Map config,
            modifiedListeners = true,
            boolean enforceProjectContainment = true,
            boolean validateSetup = true
    ) {
        def candidate = initPluginCandidate(
                integration,
                context,
                type,
                config,
                modifiedListeners,
                null,
                true,
                enforceProjectContainment,
                validateSetup
        )
        registerPlugin(integration, candidate.loaded, candidate.changeListener, context.frameworkProject)
        candidate.plugin
    }

    /**
     * Load an SCM plugin candidate before it replaces any registered plugin.
     *
     * @param integration SCM integration type
     * @param context operation context
     * @param type plugin provider name
     * @param config plugin configuration
     * @param modifiedListeners whether modified-job listeners should be used
     * @param importTrackedItems submitted import tracking state
     * @param loadStoredImportTrackedItems whether persisted import tracking state should be loaded
     * @param enforceProjectContainment whether a Git base directory must be inside the project directory
     * @param validateSetup whether plugin configuration properties should be validated before loading
     * @return loaded plugin candidate and its listener
     */
    private Map initPluginCandidate(
            String integration,
            ScmOperationContext context,
            String type,
            Map config,
            boolean modifiedListeners,
            List<String> importTrackedItems,
            boolean loadStoredImportTrackedItems,
            boolean enforceProjectContainment = true,
            boolean validateSetup = true
    ) {
        if (validateSetup) {
            def validation = validatePluginSetup(integration, context.frameworkProject, type, config)
            if (!validation) {
                throw new ScmPluginException("Plugin could not be loaded: " + type)
            }
            if (!(validation?.valid)) {
                throw new ScmPluginInvalidInput(
                        "Validation failed for ${type} plugin: " + validation?.report,
                        validation?.report
                )
            }
        }
        Map normalizedConfig = validateAndNormalizeScmConfig(
                integration,
                context.frameworkProject,
                type,
                config,
                enforceProjectContainment
        )
        def loaded = loadPluginWithConfig(
                integration,
                context,
                type,
                normalizedConfig,
                true,
                importTrackedItems,
                loadStoredImportTrackedItems,
                enforceProjectContainment
        )

        def plugin
        JobChangeListener changeListener
        if (integration == EXPORT) {
            plugin = loaded.provider as ScmExportPlugin
            changeListener = listenerForExportPlugin(plugin, context)
        } else {
            plugin = loaded.provider as ScmImportPlugin
            changeListener = listenerForImportPlugin(plugin)
        }

        [loaded: loaded, plugin: plugin, changeListener: changeListener]
    }

    private void closePluginCandidate(Map candidate) {
        try {
            candidate?.loaded?.close()
        } finally {
            candidate?.plugin?.cleanup()
        }
    }

    private JobChangeListener listenerForImportPlugin(
            ScmImportPlugin plugin
    )
    {
        { JobChangeEvent event, JobSerializer serializer ->
            log.debug("job change event: " + event)
            def scmRef = scmJobRef(event.jobReference, false, serializer)
            def origScmRef = event.originalJobReference?scmOrigJobRef(event.originalJobReference, false, null):null
            plugin.jobChanged(new StoredJobChangeEvent(
                    eventType: event.eventType,
                    originalJobReference: origScmRef,
                    jobReference: scmRef
            ), scmRef )
            if (event.eventType == JobChangeEvent.JobChangeEventType.DELETE) {
                jobMetadataService.removeJobPluginMetaAll(event.jobReference.project, event.jobReference.id)
            }
        } as JobChangeListener

    }

    @CompileStatic
    static class ExportChangeListener implements JobChangeListener{
        ScmService service
        ScmExportPlugin plugin
        ScmOperationContext context
        @Override
        void jobChangeEvent(final JobChangeEvent event, final JobSerializer serializer) {
            log.debug("job change event: " + event)
            JobScmReference scmRef = service.scmJobRef(event.jobReference,true, serializer)
            JobScmReference origScmRef = event.originalJobReference?service.scmOrigJobRef(event.originalJobReference, true,null):null
            if (event.eventType == JobChangeEvent.JobChangeEventType.DELETE) {
                //record deleted path
                service.recordDeletedJob(
                    context.frameworkProject,
                    plugin.getRelativePathForJob(scmRef),
                    [
                        id             : event.jobReference.id,
                        jobName        : event.jobReference.getJobName(),
                        groupPath      : event.jobReference.getGroupPath(),
                        jobNameAndGroup: event.jobReference.getJobAndGroup(),
                    ]
                )
            } else if (event.eventType == JobChangeEvent.JobChangeEventType.MODIFY_RENAME) {
                //record original path for renamed job, if it is different
                def origpath = plugin.getRelativePathForJob(origScmRef)
                def newpath = plugin.getRelativePathForJob(scmRef)
                if (origpath != newpath) {
                    service.recordRenamedJob(context.frameworkProject, event.jobReference.id, origpath)
                }
            }

            plugin.jobChanged(
                new StoredJobChangeEvent(
                    eventType: event.eventType,
                    originalJobReference: origScmRef,
                    jobReference: scmRef
                ),
                scmRef
            )
        }
    }

    private JobChangeListener listenerForExportPlugin(
            ScmExportPlugin plugin,
            ScmOperationContext context
    )
    {
        new ExportChangeListener(service: this, plugin: plugin, context: context)
    }

    /**
     * Create new plugin config and load it
     * @param project
     * @param ndx
     * @param config
     * @param capabilities
     * @return
     */
    def savePluginSetup(UserAndRolesAuthContext auth, String integration, String project, String type, Map config) {
        def validation = validatePluginSetup(integration, project, type, config)
        if (!validation || !validation.valid) {
            return [valid: false, report: validation?.report]
        }

        Map normalizedConfig
        try {
            normalizedConfig = validateAndNormalizeScmConfig(integration, project, type, config)
            ScmPluginInvalidInput reconfigurationError = validateSafeGitReconfiguration(
                    integration,
                    project,
                    type,
                    normalizedConfig
            )
            if (reconfigurationError) {
                return [valid: false, report: reconfigurationError.report]
            }
        } catch (ScmPluginInvalidInput e) {
            return [valid: false, report: e.report]
        }

        def scmPluginConfig = new ScmPluginConfig(new Properties(), PREFIXES[integration])
        scmPluginConfig.config = normalizedConfig
        scmPluginConfig.type = type
        scmPluginConfig.enabled = true
        scmPluginConfig.setSetting("username", auth.username)
        scmPluginConfig.setSetting("roles", auth.roles as List)
        Map candidate
        try {
            def context = scmOperationContext(auth, project)
            candidate = integration == IMPORT ?
                    initPluginCandidate(integration, context, type, normalizedConfig, true, [], false) :
                    initPluginCandidate(integration, context, type, normalizedConfig, true, null, true)
            try {
                storeConfig(scmPluginConfig, project, integration)
            } catch (Exception e) {
                closePluginCandidate(candidate)
                return [error: true, message: e.message]
            }
            registerPlugin(integration, candidate.loaded, candidate.changeListener, project)
            def plugin = candidate.plugin
            if (integration == IMPORT) {
                def nextAction = plugin.getSetupAction(context)
                if (nextAction) {
                    return [valid: true, plugin: plugin, nextAction: nextAction]
                }
            }
            return [valid: true, plugin: plugin]
        } catch (ScmPluginInvalidInput e) {
            return [valid: false, report: e.report]
        } catch (ConfigurationException e) {
            return [error: true, message: e.message]
        } catch (ScmPluginException e) {
            log.error("Failed to set up SCM plugin ${type} for project ${project}", e)
            return [error: true, message: ClientErrorMessages.publicMessage(e)]
        }
    }

    /**
     * Construct an ScmOperationContext with an auth context
     * @param auth auth context
     * @param project project
     * @return
     */
    ScmOperationContext scmOperationContext(UserAndRolesAuthContext auth, String project, String job = null) {
        scmOperationContext {
            authContext auth
            frameworkProject project
            userInfo lookupUserInfo(auth.username)
            storageTree(storageService.storageTreeWithContext(auth))
            jobId job
            runtimePropertyRetriever(scmSecurityPropertyRetriever())
        }
    }

    /**
     * Git SCM security properties, read on each operation.
     * System Configuration and rundeck-config.properties win when non-blank.
     * framework.properties applies when those sources leave the key blank.
     *
     * @return live property retriever
     */
    private PropertyRetriever scmSecurityPropertyRetriever() {
        new ScmSecurityConfigLookup(
            configurationService,
            frameworkService?.rundeckFramework?.propertyRetriever as PropertyRetriever
        )
    }

    /**
     * Construct an ScmOperationContext with username and role list
     * @param username username
     * @param roles role list
     * @param project project
     * @return
     */
    ScmOperationContext scmOperationContext(String username, List<String> roles, String project) {
        scmOperationContext(rundeckAuthContextProvider.getAuthContextForUserAndRolesAndProject(username, roles, project), project)
    }

    /**
     * Disable a previously enabled and configured plugin
     * @param integration integration name
     * @param project project name
     * @param type plugin type
     * @return
     */
    def disablePlugin(String integration, String project, String type) {
        ScmPluginConfigData scmPluginConfig = pluginConfigService.loadScmConfig(
                project,
                pathForConfigFile(integration),
                PREFIXES[integration]
        )

        if (scmPluginConfig) {
            if (scmPluginConfig.type != type) {
                throw new IllegalArgumentException("Plugin type ${type} for ${integration} is not configured")
            }
            scmPluginConfig.enabled = false
            storeConfig(scmPluginConfig, project, integration)
        }
        if (initedProjects.contains(integration + '/' + project)) {
            initedProjects.remove(integration + '/' + project)
        }

        unregisterPlugin(integration, project)
    }


    /**
     * First unregister and plugin already registered, then register this plugin
     * @param integration
     * @param context
     * @param loaded
     * @param changeListener @param project @param project
     */
    public void registerPlugin(
            String integration,
            CloseableProvider<? extends Object> loaded,
            JobChangeListener changeListener,
            String project
    ) {
        unregisterPlugin(integration, project)
        def registeredListener = jobEventsService.addListenerForProject changeListener, project
        if (integration == EXPORT) {
            loadedExportPlugins[project] = loaded
            loadedExportListeners[project] = registeredListener
        } else {
            loadedImportPlugins[project] = loaded
            loadedImportListeners[project] = registeredListener
        }
    }

    /**
     * Unregister and close a loaded plugin, remove listeners, if present
     * @param integration
     * @param project
     */
    public void unregisterPlugin(String integration, String project) {
        def loaded
        if (integration == EXPORT) {
            loaded = loadedExportPlugins.remove(project)
            loaded?.close()
            def changeListener = loadedExportListeners.remove(project)
            jobEventsService.removeListener(changeListener)
            //clear cached rename/delete info
            renamedJobsCache.remove(project)
            deletedJobsCache.remove(project)
        } else {
            loaded = loadedImportPlugins.remove(project)
            loaded?.close()
            def changeListener = loadedImportListeners.remove(project)
            jobEventsService.removeListener(changeListener)
        }
        initedProjects.remove(integration + '/' + project)
        loaded?.provider?.cleanup()
    }

    /**
     * Clean a previously configured plugin
     * @param integration integration name
     * @param project project name
     * @param type plugin type
     * @return
     */
    def cleanPlugin(String integration, String project, String type,UserAndRolesAuthContext auth) {
        ScmPluginConfigData scmPluginConfig = pluginConfigService.loadScmConfig(
                project,
                pathForConfigFile(integration),
                PREFIXES[integration]
        )

        if (scmPluginConfig) {
            if (scmPluginConfig.type != type) {
                throw new IllegalArgumentException("Plugin type ${type} for ${integration} is not configured")
            }
        } else {
            return [valid: false, message: "No ${integration} plugin configured"]
        }

        def context = scmOperationContext(auth, project)
        Map normalizedConfig
        try {
            normalizedConfig = validateAndNormalizeScmConfig(integration, project, type, scmPluginConfig.config)
        } catch (ScmPluginInvalidInput e) {
            return [valid: false, message: e.message, report: e.report, cleanupSkipped: true]
        }

        try{
            scmPluginConfig.config = normalizedConfig
            scmPluginConfig.enabled = false
            storeConfig(scmPluginConfig, project, integration)
            def loaded = loadPluginWithConfig(integration, context, type, normalizedConfig, false)
            try{
                jobMetadataService.removeProjectPluginMeta(project, integration == EXPORT ? STORAGE_NAME_EXPORT:STORAGE_NAME_IMPORT)
                loaded?.provider?.totalClean()
            }finally{
                loaded?.close()
            }
        }catch (ScmPluginInvalidInput e) {
            log.error("Failed to clean SCM ${integration} plugin for project ${project}", e)
            return [valid: false, message: ClientErrorMessages.publicMessage(e)]
        }
    }




    /**
     * Disable and remove all plugins for a project
     * @param project project
     * @return
     */
    def removeAllPluginConfiguration(String project) {
        def importConfig = loadScmConfig(project, IMPORT)
        if(importConfig?.type) {
            removePluginConfiguration(IMPORT, project, importConfig.type)
        }
        def exportConfig = loadScmConfig(project, EXPORT)
        if(exportConfig?.type){
            removePluginConfiguration(EXPORT, project, exportConfig.type)
        }
    }

    /**
     * Disable and remove configuration for a plugin
     * @param integration integration
     * @param project project
     * @param type type
     * @return
     */
    def removePluginConfiguration(String integration, String project, String type) {
        unregisterPlugin(integration, project)
        pluginConfigService.removePluginConfiguration(project, pathForConfigFile(integration))
    }
    /**
     * Enable a disabled plugin
     * @param project
     * @param integration integration name
     * @param type plugin type
     * @return a map [valid:true/false, report: Report, plugin: instance], will
     */
    def enablePlugin(UserAndRolesAuthContext auth, String integration, String project, String type) {
        ScmPluginConfigData scmPluginConfig = pluginConfigService.loadScmConfig(
                project,
                pathForConfigFile(integration),
                PREFIXES[integration]
        )
        if (scmPluginConfig.type != type) {
            return [error:true,message:"Plugin type ${type} for ${integration} is not configured"]
        }
        if (!getPluginDescriptor(integration, type)) {
            return [error:true,message:"Plugin type ${type} for ${integration} was not found"]
        }

        try {
            def context = scmOperationContext(auth, project)
            def plugin = initPlugin(integration, context, type, scmPluginConfig.config, true, false, false)
            scmPluginConfig.enabled = true
            scmPluginConfig.properties.put("flagToReturnProcess", "true")
            storeConfig(scmPluginConfig, project, integration)
            if (integration == IMPORT) {
                def nextAction = plugin.getSetupAction(context)
                if (nextAction) {
                    return [valid: true, plugin: plugin, nextAction: nextAction]
                }
            }
            return [valid: true, plugin: plugin]
        } catch (ScmPluginInvalidInput e) {
            return [valid: false, report: e.report]
        } catch (ScmPluginException e) {
            log.error("Failed to enable SCM plugin ${type} for project ${project}", e)
            return [error: true, message: ClientErrorMessages.publicMessage(e)]
        }
    }

    def loadPluginWithConfig(String integration, ScmOperationContext context, String type, Map config, boolean initialize = true) {
        loadPluginWithConfig(integration, context, type, config, initialize, null, true, true)
    }

    def loadPluginWithConfig(
            String integration,
            ScmOperationContext context,
            String type,
            Map config,
            boolean initialize,
            List<String> importTrackedItems,
            boolean loadStoredImportTrackedItems
    ) {
        loadPluginWithConfig(
                integration,
                context,
                type,
                config,
                initialize,
                importTrackedItems,
                loadStoredImportTrackedItems,
                true
        )
    }

    def loadPluginWithConfig(
            String integration,
            ScmOperationContext context,
            String type,
            Map config,
            boolean initialize,
            List<String> importTrackedItems,
            boolean loadStoredImportTrackedItems,
            boolean enforceProjectContainment
    ) {
        Map normalizedConfig = validateAndNormalizeScmConfig(
                integration,
                context.frameworkProject,
                type,
                config,
                enforceProjectContainment
        )
        switch (integration) {
            case EXPORT:
                return loadExportPluginWithConfig(context, type, normalizedConfig, initialize)
            case IMPORT:
                return loadImportPluginWithConfig(
                        context,
                        type,
                        normalizedConfig,
                        initialize,
                        importTrackedItems,
                        loadStoredImportTrackedItems
                )
        }

    }

    CloseableProvider<ScmExportPlugin> loadExportPluginWithConfig(
            ScmOperationContext context,
            String type,
            Map config,
            boolean initialize = true
    )
    {
        CloseableProvider<ScmExportPluginFactory> providerReference = pluginService.retainPlugin(
                type,
                scmExportPluginProviderService
        )
        def plugin = providerReference.provider.createPlugin(context, config, initialize)
        return Closeables.closeableProvider(plugin, providerReference)
    }

    CloseableProvider<ScmImportPlugin> loadImportPluginWithConfig(
            ScmOperationContext context,
            String type,
            Map config,
            boolean initialize = true,
            List<String> importTrackedItems = null,
            boolean loadStoredImportTrackedItems = true
    )
    {
        CloseableProvider<ScmImportPluginFactory> providerReference = pluginService.retainPlugin(
                type,
                scmImportPluginProviderService
        )

        def list = loadStoredImportTrackedItems ? loadInputTrackingItems(context.frameworkProject) : importTrackedItems

        def plugin = providerReference.provider.createPlugin(context, config, list, initialize)
        return Closeables.closeableProvider(plugin, providerReference)
    }

    /**
     * @param jobs list of {@link ScheduledExecution} objects
     * @return map of job ID to file path
     */
    Map<String, String> exportFilePathsMapForJobs(String project, List<ScheduledExecution> jobs, Map<String,Map> jobMetadata=[:]) {
        def files = [:]
        def plugin = getLoadedExportPluginFor project
        if (plugin) {
            jobs.each { ScheduledExecution job ->
                Map metadata = jobMetadata[job.extid] ?: getJobPluginMeta(job, STORAGE_NAME_EXPORT)
                files[job.extid] = plugin.getRelativePathForJob(scmJobRef(job, null, metadata))
            }
        }
        files
    }

    /**
     * @param jobs list of {@link ScheduledExecution} objects
     * @return map of job ID to file path
     */
    Map<String, String> importFilePathsMapForJobs(String project, List<ScheduledExecution> jobs, Map<String,Map> jobMetadata=[:]) {
        def files = [:]
        def plugin = getLoadedImportPluginFor project
        if (plugin) {
            jobs.each { ScheduledExecution job ->
                Map metadata = jobMetadata[job.extid] ?: getJobPluginMeta(job, STORAGE_NAME_IMPORT)
                files[job.extid] = plugin.getRelativePathForJob(scmJobRef(job, null, metadata))
            }
        }
        files
    }

    List<JobRevReference> jobRefsForIds(List<String> ids) {
        jobRefsForJobs(
                ids.collect {
                    ScheduledExecution.getByIdOrUUID(it)
                }.grep { it }
        )
    }

    List<JobRevReference> jobRefsForJobs(List<ScheduledExecution> jobs) {
        jobs.collect { ScheduledExecution entry ->
            jobRevReference(entry)
        }
    }

    static JobRevReference jobRevReference(ScheduledExecution entry) {
        new JobRevReferenceImpl(
                id: entry.extid,
                jobName: entry.jobName,
                groupPath: entry.groupPath,
                project: entry.project,
                version: entry.version
        )
    }

    static JobRevReference jobOrigRevReference(JobReference entry) {
        new JobRevReferenceImpl(
                id: entry.id,
                jobName: entry.jobName,
                groupPath: entry.groupPath,
                project: entry.project,
                version: -1
        )
    }

    List<JobExportReference> exportjobRefsForJobs(List<ScheduledExecution> jobs, Map<String, Map> jobsPluginMeta = null) {
        jobs.collect { ScheduledExecution job ->
            if(jobsPluginMeta){
                def jobPluginMeta = jobsPluginMeta.get(job.uuid)
                exportJobRef(job, jobPluginMeta)
            }else{
                scmJobRef(job, true)
            }

        }
    }

    private JobExportReference exportJobRef(ScheduledExecution job, Map jobPluginMeta=null) {
        scmJobRef(job, null, jobPluginMeta)
    }

    static class LazySerializer implements JobSerializer {
        ScheduledExecution job
        RundeckJobDefinitionManager rundeckJobDefinitionManager

        @Override
        void serialize(final String format, final OutputStream outputStream) throws IOException {
            rundeckJobDefinitionManager.createJobSerializer(job).serialize(format, outputStream)
        }

        @Override
        void serialize(final String format, final OutputStream os, final boolean preserveUuid, String sourceId)
                throws IOException
        {
            rundeckJobDefinitionManager.createJobSerializer(job).serialize(format, os, preserveUuid, sourceId)
        }
    }

    private JobSerializer lazySerializerForJob(ScheduledExecution job) {
        new LazySerializer(job: job, rundeckJobDefinitionManager: rundeckJobDefinitionManager)
    }


    List<JobScmReference> scmJobRefsForJobs(List<ScheduledExecution> jobs, Map<String, Map> jobsPluginMeta = null) {
        jobs.collect { ScheduledExecution job ->
            if(jobsPluginMeta){
                def jobPluginMeta = jobsPluginMeta.get(job.uuid)
                scmJobRef(job, null, jobPluginMeta)
            }else{
                scmJobRef(job, false)
            }

        }
    }

    /**
     * Create reference for job with scm import metadata and serializer
     * @param job job
     * @param serializer predefined serializer, or null to create lazy serializer
     * @return JobScmReference
     */
    JobScmReference scmJobRef(ScheduledExecution job, boolean exportIntegration) {
        def metadata = getJobPluginMeta(job, exportIntegration? STORAGE_NAME_EXPORT: STORAGE_NAME_IMPORT)
        scmJobRef(job, null, metadata)
    }

    /**
     * Get metadata for a single job
     * @param job
     * @return metadata map
     */
    public Map getJobPluginMeta(ScheduledExecution job, String type) {
        Map meta = jobMetadataService.getJobPluginMeta(job, type)

        if(type == STORAGE_NAME_EXPORT){
            def importPluginMeta = jobMetadataService.getJobPluginMeta(job, STORAGE_NAME_IMPORT)

            def importSourceId = null
            if(importPluginMeta && importPluginMeta["srcId"]){
                importSourceId = importPluginMeta["srcId"]
            }

            if(importSourceId){
                if (!meta){
                    meta = ["srcId":importSourceId]
                }else{
                    if(!meta["srcId"]) {
                        meta["srcId"] = importSourceId
                    }
                }
            }
        }

        meta
    }

    JobScmReference scmJobRef(ScheduledExecution job, JobSerializer serializer = null, Map metadata) {
        def impl = new JobImportReferenceImpl(
                jobRevReference(job),
                metadata?.version != null ? metadata.version : -1L,
                metadata?.pluginMeta,
                metadata?.srcId
        )
        impl.jobSerializer = serializer ?: lazySerializerForJob(job)
        impl
    }
    /**
     * Create reference for job with scm import metadata and serializer
     * @param job job
     * @param serializer predefined serializer, or null to create lazy serializer
     * @return JobScmReference
     */
    JobScmReference scmOrigJobRef(JobReference reference, boolean exportIntegration, JobSerializer serializer) {
        if (reference instanceof JobRevReference) {
            return scmJobRef((JobRevReference) reference, exportIntegration, (JobSerializer)serializer)
        } else {
            return scmJobRef(jobOrigRevReference(reference), exportIntegration, (JobSerializer) serializer, )
        }
    }
    /**
     * Create reference for job with scm import metadata and serializer
     * @param job job
     * @param serializer predefined serializer, or null to create lazy serializer
     * @return JobScmReference
     */
    JobScmReference scmJobRef(JobRevReference reference, boolean exportIntegration, JobSerializer serializer) {
        def metadata = jobMetadataService.getJobPluginMeta(reference.project, reference.id, exportIntegration?STORAGE_NAME_EXPORT:STORAGE_NAME_IMPORT)

        if(exportIntegration){
            def importMetadata = jobMetadataService.getJobPluginMeta(reference.project, reference.id, STORAGE_NAME_IMPORT)
            if(importMetadata && importMetadata["srcId"]){
                if(!metadata){
                    metadata = ["srcId": importMetadata["srcId"]]
                }else{
                    if(!metadata["srcId"]) {
                        metadata["srcId"] = importMetadata["srcId"]
                    }
                }
            }
        }


        scmJobRef(reference, metadata, serializer)
    }
    /**
     * Create reference for job with scm import metadata and serializer
     * @param job job
     * @param serializer predefined serializer, or null to create lazy serializer
     * @return JobScmReference
     */
    static JobScmReference scmJobRef(
            JobRevReference reference, Map metadata, JobSerializer serializer = null
    )
    {
        def impl = new JobImportReferenceImpl(
                reference,
                metadata?.version != null ? metadata.version : -1L,
                metadata?.pluginMeta,
                metadata?.srcId
        )
        impl.jobSerializer = serializer
        impl
    }

    /**
     * List of tracked items for the action
     * @param project
     * @param actionId
     * @return
     */
    List<ScmImportTrackedItem> getTrackingItemsForAction(String project, String actionId) {
        def plugin = getLoadedImportPluginFor project
        if (plugin) {
            return plugin.getTrackedItemsForAction(actionId)
        }
        null
    }
    /**
     * Get the synch status overall
     * @param project
     * @return
     */
    def getPluginStatus(UserAndRolesAuthContext auth, String integration, String project) {
        switch (integration) {
            case EXPORT:
                return exportPluginStatus(auth, project)
            case IMPORT:
                return importPluginStatus(auth, project)
        }
    }
    /**
     * Get the synch status overall
     * @param project
     * @return
     */
    ScmExportSynchState exportPluginStatus(UserAndRolesAuthContext auth, String project) throws ScmPluginException {
        def plugin = getLoadedExportPluginFor project
        if (plugin) {
            try{
                return plugin.getStatus(scmOperationContext(auth, project))
            }catch (ScmPluginException e){
                // Propagate — includes git connectivity errors reported by the plugin
                throw e
            }catch (Throwable t){
                log.error("Failed to get status for SCM export plugin in project ${project}: $t",t)
                return null
            }
        }
        // Plugin is configured on disk but not loaded in memory.
        // Signal callers explicitly rather than returning null (which would silently show stale status).
        if (loadScmConfig(project, EXPORT)?.enabled) {
            throw new ScmPluginException(
                "SCM export plugin for project ${project} is configured but currently unavailable. " +
                "Check Git server connectivity and credentials, or reconfigure the plugin."
            )
        }
        null
    }
    /**
     * Get the synch status overall
     * @param project
     * @return
     */
    ScmImportSynchState importPluginStatus(UserAndRolesAuthContext auth, String project) throws ScmPluginException {
        def plugin = getLoadedImportPluginFor project
        if (plugin) {
            return plugin.getStatus(scmOperationContext(auth, project))
        }
        // Plugin is configured on disk but not loaded in memory.
        if (loadScmConfig(project, IMPORT)?.enabled) {
            throw new ScmPluginException(
                "SCM import plugin for project ${project} is configured but currently unavailable. " +
                "Check Git server connectivity and credentials, or reconfigure the plugin."
            )
        }
        null
    }
    /**
     * Get the actions for the plugin
     * @param project
     * @return
     */
    List<Action> exportPluginActions(UserAndRolesAuthContext auth, String project) {
        def plugin = getLoadedExportPluginFor project
        if (plugin) {
            def context = scmOperationContext(auth, project)
            return plugin.actionsAvailableForContext(context)
        }
        null
    }
    /**
     * Get the actions for the plugin
     * @param project
     * @return
     */
    List<Action> exportPluginActionsForJob(UserAndRolesAuthContext auth, ScheduledExecution job) {
        def plugin = getLoadedExportPluginFor job.project
        if (plugin) {
            def context = scmOperationContext(auth, job.project, job.extid)
            return plugin.actionsAvailableForContext(context)
        }
        null
    }

    /**
     * Get the actions for the plugin
     * @param project
     * @return
     */
    List<Action> importPluginActions(UserAndRolesAuthContext auth, String project, ScmImportSynchState status = null) {
        def plugin = getLoadedImportPluginFor project
        if (plugin) {
            def context = scmOperationContext(auth, project)
            return plugin.actionsAvailableForContext(context, status)
        }
        null
    }

    /**
     * Return a k(boolean)/v(string) structure if the user has access to the SCM integration configured ssh or password
     * @param auth: UserAndRolesAuthContext object from the controller
     * @param integration: import, export, etc.
     * @return [true/false , message]
     */
    @CompileStatic
    boolean userHasAccessToScmConfiguredKeyOrPassword(UserAndRolesAuthContext auth, String integration, String project){
        def ctx = scmOperationContext(auth, project)

        switch(integration){
            case IMPORT:
                def plugin = getLoadedImportPluginFor project
                if( plugin ){
                    return plugin.userHasAccessToKeyOrPassword(ctx)
                }
                break;
            case EXPORT:
                def plugin = getLoadedExportPluginFor project
                if( plugin ){
                    return plugin.userHasAccessToKeyOrPassword(ctx)
                }
                break;
        }

        return true
    }

    /**
     * Return a map of status for jobs by id
     * @param project project name
     * @param auth auth context
     * @param jobIds list of job ids
     * @param runClusterFix if true, run the cluster fix
     * @param jobsPluginMeta map of job id to plugin metadata
     * @return
     */
    Map<String, JobState> exportStatusForJobIds(
        String project,
        UserAndRolesAuthContext auth,
        Collection<String> jobIds,
        boolean runClusterFix,
        Map<String, Map> jobsPluginMeta
    ) {
        List<ScheduledExecution> jobs = jobIds.collect {
            ScheduledExecution.findByProjectAndUuid(project, it)
        }.grep { it }

        return exportStatusForJobs(
            project,
            auth,
            jobs,
            runClusterFix,
            jobsPluginMeta
        )
    }

    /**
     * Return a map of status for jobs
     * todo: provide interface that does not not require ScheduledExecution objects
     * @param jobs
     * @return
     */
    Map<String, JobState> exportStatusForJobs(String project, UserAndRolesAuthContext auth, List<ScheduledExecution> jobs, boolean runClusterFix = true, Map<String, Map> jobsPluginMeta = null) {
        def clusterMode = frameworkService.isClusterModeEnabled()

        if(jobs && jobs.size()>0 && clusterMode && runClusterFix){
            if(auth){
                fixExportStatus(auth, project, jobs, jobsPluginMeta)
            }
        }

        def status = [:]
        def plugin = getLoadedExportPluginFor project
        if (plugin) {
            jobs.each { job ->
                def jobPluginMeta = null
                if (!jobsPluginMeta) {
                    jobPluginMeta = getJobPluginMeta(job, STORAGE_NAME_EXPORT)
                } else {
                    jobPluginMeta = jobsPluginMeta.get(job.uuid)
                }

                def jobReference = exportJobRef(job, jobPluginMeta)

                def originalPath = getRenamedPathForJobId(jobReference.project, jobReference.id)
                JobState jobState = plugin.getJobStatus(jobReference, originalPath)
                status[jobReference.id] = jobState

                log.debug("Status for job ${jobReference}: ${status[jobReference.id]}, origpath: ${originalPath}")
            }
        }

        status
    }
    /**
     * Return a map of status for jobs
     * @param jobs
     * @return
     */
    Map<String, JobState> exportStatusForJob(ScheduledExecution job) {
        def status = [:]
        def metadata = getJobPluginMeta(job, STORAGE_NAME_EXPORT)
        def jobReference = exportJobRef(job, metadata)
        def plugin = getLoadedExportPluginFor jobReference.project
        if (plugin) {
            def originalPath = getRenamedPathForJobId(jobReference.project, jobReference.id)
            status[jobReference.id] = plugin.getJobStatus(jobReference, originalPath, false)
            log.debug("Status for job ${jobReference}: ${status[jobReference.id]}, origpath: ${originalPath}")
        }

        status
    }
    /**
     * Return a map of status for jobs
     * @param jobs
     * @return
     */
    Map<String, JobImportState> importStatusForJobIds(String project, UserAndRolesAuthContext auth, Collection<String> jobIds,  boolean runClusterFix , Map<String, Map> jobsPluginMeta ) {
        return importStatusForJobs(
            project,
            auth,
            jobIds.collect {
                ScheduledExecution.findByProjectAndUuid(project, it)
            }.grep { it },
            runClusterFix,
            jobsPluginMeta
        )
    }
    /**
     * Return a map of status for jobs
     * todo: provide interface that does not not require ScheduledExecution objects
     * @param jobs
     * @return
     */
    Map<String, JobImportState> importStatusForJobs(String project, UserAndRolesAuthContext auth, List<ScheduledExecution> jobs,  boolean runClusterFix = true, Map<String, Map> jobsPluginMeta = null) {
        def status = [:]
        def clusterMode = frameworkService.isClusterModeEnabled()
        if(jobs && jobs.size()>0 && clusterMode && runClusterFix ){
            fixImportStatus(auth,project,jobs)
        }
        def plugin = getLoadedImportPluginFor project
        if (plugin) {
            jobs.collect { ScheduledExecution job ->
                def jobReference
                if(jobsPluginMeta){
                    def jobPluginMeta = jobsPluginMeta.get(job.uuid)
                    jobReference = scmJobRef(job, null, jobPluginMeta)
                }else{
                    jobReference = scmJobRef(job, false)
                }

                //TODO: deleted job paths?
//                def originalPath = getRenamedPathForJobId(jobReference.project, jobReference.id)
                status[jobReference.id] = plugin.getJobStatus(jobReference)
                log.debug("Status for job ${jobReference}: ${status[jobReference.id]},")
            }
        }
        status
    }
    /**
     * Return a map of status for jobs
     * @param jobs
     * @return
     */
    Map<String, JobImportState> importStatusForJob(ScheduledExecution job) {
        def status = [:]
        def plugin = getLoadedImportPluginFor job.project
        if (plugin) {
            JobScmReference jobReference = scmJobRef(job, false)
            status[jobReference.id] = plugin.getJobStatus(jobReference)
            log.debug("Status for job ${jobReference}: ${status[jobReference.id]},")
        }
        status
    }
    /**
     * Return a map of [path: Map[id: jobid, jobNameAndGroup: string]]
     * @param jobs
     * @return
     */
    Map<String, Map> deletedExportFilesForProject(String project) {
        def deleted = []
        def plugin = getLoadedExportPluginFor project
        if (plugin) {
            deleted = plugin.deletedFiles
        }
        //create map of path -> job info
        def map = deleted?.collectEntries {
            [it, deletedJobForPath(project, it) ?: [:]]
        }
        log.debug "Deleted job map for ${project}: ${map}"
        return map?:[:]
    }

    def performExportAction(
            String actionId,
            UserAndRolesAuthContext auth,
            String project,
            Map config,
            List<ScheduledExecution> jobs,
            List<String> deletePaths
    )
    {
        log.debug("exportCommit project: ${project}, jobs: ${jobs}, deletePaths: ${deletePaths}")
        //store config
        def plugin = getLoadedExportPluginFor project
        def jobrefs = exportjobRefsForJobs(jobs)
        def context = scmOperationContext(auth, project)
        def view = plugin.getInputViewForAction(context, actionId)
        def report = validatePluginConfigProperties(project, view.properties, config)
        if (!report.valid) {
            return [valid: false, report: report]
        }
        ScmExportResult result = null
        try {
            result = plugin.export(context, actionId, jobrefs as Set, (deletePaths?:[]) as Set, config)

            if (result && result.success && result.commit) {
                //synch import commit info to exported commit data
                jobs.each { job ->
                    def orig = getJobPluginMeta(job, STORAGE_NAME_EXPORT) ?: [:]

                    def newmeta = [version: job.version, pluginMeta: result.commit.asMap(), name: job.jobName, groupPath: job.groupPath]

                    jobMetadataService.setJobPluginMeta(
                            job,
                            STORAGE_NAME_EXPORT,
                            orig + newmeta
                    )
                }
            }
        } catch (ScmPluginInvalidInput e) {
            return [valid: false, report: e.report]
        } catch (ScmPluginException e) {
            log.error(e.message)
            log.debug("export failed ${jobrefs}, ${deletePaths}, ${auth.username}, ${config}", e)
            if (ScmUserInfoMissing.isFieldMissing(e)) {
                def fieldReport = new Validator.Report()
                fieldReport.errors[ScmUserInfoMissing.missingFieldName(e)] = ClientErrorMessages.publicMessage(e)
                return [
                        error               : true,
                        message             : ClientErrorMessages.publicMessage(e),
                        report              : fieldReport,
                        missingUserInfoField: ScmUserInfoMissing.missingFieldName(e)
                ]
            }
            return [error: true, message: ClientErrorMessages.publicMessage(e)]
        }
        if (result.error) {
            return [error: true, message: result.message, extendedMessage: result.extendedMessage]
        }
        forgetDeletedPaths(project, deletePaths)
        forgetRenamedJobs(project, jobrefs*.id)
        log.debug("result: ${result}")
        [valid: true, commitId: result.id, message: result.message, extendedMessage: result.extendedMessage]
    }

    ScmUserInfo lookupUserInfo(final String username) {
        def user = userDataProvider.findByLogin(username)
        return new ScmUser(
                userName: username,
                email: user?.email,
                firstName: user?.firstName,
                lastName: user?.lastName,
                fullName: user ? (user.firstName ?: '') + (user.lastName ? ' ' + user.lastName : '') : null,
                )
    }

    ScmDiffResult exportDiff(String project, ScheduledExecution job) {
        def metadata = getJobPluginMeta(job, STORAGE_NAME_EXPORT)
        def jobref = exportJobRef(job, metadata)
        def plugin = getLoadedExportPluginFor project
        plugin.getFileDiff(jobref, getRenamedPathForJobId(project, job.extid))
    }

    ScmImportDiffResult importDiff(String project, ScheduledExecution job) {
        def jobref = scmJobRef(job, false)
        def plugin = getLoadedImportPluginFor project
        plugin.getFileDiff(jobref, getRenamedPathForJobId(project, job.extid))
    }

    ScmOperationContext scmOperationContext(@DelegatesTo(ScmOperationContextBuilder) Closure clos) {
        def builder = ScmOperationContextBuilder.builder()
        clos.delegate = builder
        clos.resolveStrategy = Closure.DELEGATE_FIRST
        clos.call()
        return builder.build()
    }

    def performImportAction(
            String actionId,
            UserAndRolesAuthContext auth,
            String project,
            Map config,
            List<String> chosenTrackedItems,
            List<String> jobIdsToDelete = null
    )
    {
        log.debug("performImportAction project: ${project}, items: ${chosenTrackedItems}")
        if(jobIdsToDelete){
            log.debug("Job IDs to delete: ${jobIdsToDelete}")
        }
        //store config
        def plugin = getLoadedImportPluginFor project
        def context = scmOperationContext(auth, project)
        def view = plugin.getInputViewForAction(context, actionId)
        def report = validatePluginConfigProperties(project, view.properties, config)
        if (!report.valid) {
            return [valid: false, report: report]
        }
        def isSetupAction = plugin.getSetupAction(context)?.id == actionId

        def result = null
        def jobImporter = new ResolvedJobImporter(context, scmJobImporter)

        try {
            if(!jobIdsToDelete){
                result = plugin.scmImport(context, actionId, jobImporter, chosenTrackedItems, config)
            }else{
                result = plugin.scmImport(context, actionId, jobImporter, chosenTrackedItems, jobIdsToDelete, config)
            }
        } catch (ScmPluginInvalidInput e) {
            return [valid: false, report: e.report]
        } catch (ScmPluginException e) {
            log.error(e.message)
            log.debug("import failed ${chosenTrackedItems}, ${config}", e)
            if (ScmUserInfoMissing.isFieldMissing(e)) {
                def fieldReport = new Validator.Report()
                fieldReport.errors[ScmUserInfoMissing.missingFieldName(e)] = ClientErrorMessages.publicMessage(e)
                return [
                        error               : true,
                        message             : ClientErrorMessages.publicMessage(e),
                        report              : fieldReport,
                        missingUserInfoField: ScmUserInfoMissing.missingFieldName(e)
                ]
            }
            return [error: true, message: ClientErrorMessages.publicMessage(e)]
        }
        if (result.error) {
            return [error: true, message: result.message, extendedMessage: result.extendedMessage]
        }

        if (isSetupAction) {
            // Only persist setup-action inputs declared by the action view; request-only keys must not rewrite SCM config.
            saveInputTrackingSetupConfig(project, filterDeclaredActionConfig(config, view.properties), chosenTrackedItems)
        }


        log.debug("performInputAction: ${result}")
        [valid: true, commitId: result.id, message: result.message, extendedMessage: result.extendedMessage]
    }

    private Map filterDeclaredActionConfig(Map config, List<Property> properties) {
        Set<String> declaredNames = (properties ?: [])*.name.findAll { it } as Set<String>
        (config ?: [:]).findAll { String key, Object ignored -> declaredNames.contains(key) }
    }

    private void saveInputTrackingSetupConfig(String project, Map config, List<String> chosenTrackedItems) {
        def pluginConfig = pluginConfigService.loadScmConfig(project, pathForConfigFile(IMPORT), IMPORT_PREF)
        pluginConfig.setConfig((pluginConfig.config ?: [:]) + config)
        pluginConfig.setSetting('trackedItems', chosenTrackedItems)
        storeConfig(pluginConfig, project, IMPORT)
    }

    private List<String> loadInputTrackingItems(String project) {
        def pluginConfig = pluginConfigService.loadScmConfig(project, pathForConfigFile(IMPORT), IMPORT_PREF)

        return pluginConfig?.getSettingList('trackedItems') ?: []
    }

    public fixExportStatus(UserAndRolesAuthContext auth, String project, List<ScheduledExecution> jobs, Map<String, Map> jobsPluginMeta = null){
        if(jobs && jobs.size()>0){
            def plugin = getLoadedExportPluginFor project
            if(plugin) {
                def context = scmOperationContext(auth, project)
                def joblist = exportjobRefsForJobs(jobs, jobsPluginMeta)
                def originalPaths = joblist.collectEntries{[it.id,getRenamedPathForJobId(it.project, it.id)]}
                plugin?.clusterFixJobs(context, joblist, originalPaths)
            }
        }
    }

    /**
     * Reconcile node-local import state without performing remote SCM operations.
     *
     * @param project project name
     * @param jobs authoritative current project jobs
     */
    void reconcileImportJobState(String project, List<ScheduledExecution> jobs) {
        def plugin = getLoadedImportPluginFor project
        if (plugin) {
            plugin.reconcileJobState((jobs ?: [])*.extid.findAll { it } as Set<String>)
        }
    }

    /**
     * Perform the remote cluster fix for the given jobs.
     *
     * <p>This must not reconcile node-local import state. Callers such as the job show page,
     * the diff page and job browse pass a subset of the project jobs, and reconciling against
     * a subset would evict the import state of every other job in the project. Reconciliation
     * belongs to the call sites that hold the complete, uncached job list: {@code ScmLoaderService}
     * and {@code ScmController.apiProjectStatus}, both via {@link #reconcileImportJobState}.
     *
     * @param auth authorization context
     * @param project project name
     * @param jobs jobs to fix, may be a subset of the project jobs
     */
    void fixImportStatus(UserAndRolesAuthContext auth, String project, List<ScheduledExecution> jobs){
        if (jobs) {
            def plugin = getLoadedImportPluginFor project
            if (plugin) {
                def context = scmOperationContext(auth, project)
                def joblist = scmJobRefsForJobs(jobs)
                def originalPaths = joblist.collectEntries{[it.id,getRenamedPathForJobId(it.project, it.id)]}
                plugin.clusterFixJobs(context, joblist, originalPaths)
            }
        }
    }

    Map<String, Map> getJobsPluginMeta(String project, boolean isExport){
        String type = isExport ? STORAGE_NAME_EXPORT:STORAGE_NAME_IMPORT
        Map<String, Map> pluginMeta = getJobsPluginMeta(project, type)
        if(isExport){
            // check if import plugin has sourceId set
            Map<String, Map> importPluginMeta = getJobsPluginMeta(project, STORAGE_NAME_IMPORT)
            importPluginMeta?.each {id, meta->
                if(pluginMeta.get(id)){
                    def exportMeta = pluginMeta.get(id)
                    if(meta["srcId"] && !exportMeta["srcId"]){
                        exportMeta["srcId"] = meta["srcId"]
                        pluginMeta.put(id, exportMeta)
                    }
                }else{
                    if(meta["srcId"]){
                        pluginMeta.put(id, ["srcId": meta["srcId"]])
                    }
                }

            }
        }
        pluginMeta


    }

    Map<String, Map> getJobsPluginMeta(String project, String type){
        try{
            List jobsPluginMeta = jobMetadataService.getJobsPluginMeta(project, type)
            (jobsPluginMeta ?: []).collectEntries{[it.key.replace("/" + type,""),it.pluginData]}
        }catch(ObjectNotFoundException ignored){
            log.debug("No jobs plugin metadata found")
            [:]
        }
    }

    // check if jobs has the SCM metadata stored in the DB
    def checkExportJobStatus(ScmExportPlugin plugin,ScheduledExecution job, JobScmReference jobReference, def jobPluginMeta, JobState jobStatus){

        //need to save status in DB
        if(jobReference.scmImportMetadata == null){
            if(jobStatus.commit){
                def newmeta = [name: job.getJobName(),groupPath: job.getGroupPath(),version: job.version, pluginMeta: jobStatus.commit.asMap()]
                if(jobReference.sourceId){
                    newmeta.put("srcId", jobReference.sourceId)
                }
                jobMetadataService.setJobPluginMeta(
                        job,
                        STORAGE_NAME_EXPORT,
                        newmeta
                )
            }
        }else{
            //check if the name is set
            if(jobPluginMeta.name==null){
                def newmeta = [name: job.getJobName(), groupPath: job.getGroupPath()]
                jobMetadataService.setJobPluginMeta(
                        job,
                        STORAGE_NAME_EXPORT,
                        jobPluginMeta + newmeta
                )
            }
        }
    }

    //check if the job was renamed
    def checkExportJobRenamed(ScmExportPlugin plugin, String project, ScheduledExecution job, JobScmReference jobReference, def jobPluginMeta){
        def jobFullName = job.generateFullName()
        def origFullName = [jobPluginMeta.groupPath?:'',jobPluginMeta.name].join("/")

        if(jobPluginMeta && jobPluginMeta.name && jobFullName != origFullName){

            log.debug("job ${job.groupPath}/${job.jobName} was renamed, previuos name: ${jobPluginMeta.groupPath}/${jobPluginMeta.name}" )

            boolean renameProcess = true
            if (renamedJobsCache && renamedJobsCache[project] && renamedJobsCache[project][jobReference.id] ){
                renameProcess = false
            }

            if(renameProcess){
                def origScmRef = (JobScmReference)exportJobRef(job,jobPluginMeta)
                origScmRef.jobName = jobPluginMeta.name
                origScmRef.groupPath = jobPluginMeta.groupPath


                //record original path for renamed job, if it is different
                def origpath = plugin.getRelativePathForJob(origScmRef)
                recordRenamedJob(project, origScmRef.id, origpath)

                plugin.jobChanged(
                        new StoredJobChangeEvent(
                                eventType: JobChangeEvent.JobChangeEventType.MODIFY_RENAME,
                                originalJobReference: origScmRef,
                                jobReference: jobReference
                        ),
                        jobReference
                )
            }
        }

    }

    def getExportPushActionId(project){
        def plugin = getLoadedExportPluginFor project
        return plugin?.getExportPushActionId()
    }

    def refreshExportPluginMetadata(String project, ScmExportPlugin plugin, List<ScheduledExecution> jobs, Map<String, Map> jobsPluginMeta ){
        jobs.each { job ->
            Map jobPluginMeta =  jobsPluginMeta.get(job.uuid)
            JobExportReference jobReference = exportJobRef(job, jobPluginMeta)

            if(jobPluginMeta){
                //check if job was renamed
                checkExportJobRenamed(plugin, project, job, (JobScmReference)jobReference, jobPluginMeta)
            }

            String originalPath = getRenamedPathForJobId(jobReference.project, jobReference.id)
            JobState jobState = plugin.getJobStatus(jobReference, originalPath)

            // synch commit info to exported commit data
            checkExportJobStatus(plugin, job, (JobScmReference)jobReference, jobPluginMeta, jobState)
        }
    }

    enum ScmOptionsForJobActionDropdown{
        SCM_EXPORT_ENABLED("scmExportEnabled"),
        SCM_EXPORT_STATUS("scmExportStatus"),
        SCM_EXPORT_RENAMED_PATH("scmExportRenamedPath"),
        SCM_IMPORT_ENABLED("scmImportEnabled"),
        SCM_IMPORT_STATUS("scmImportStatus")

        String optionKey

        ScmOptionsForJobActionDropdown(String optionKey){
            this.optionKey = optionKey
        }

        String getOptionKey(){
            return optionKey
        }
    }

}




