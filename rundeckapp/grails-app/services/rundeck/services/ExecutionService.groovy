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

import grails.async.Promises
import com.dtolabs.rundeck.core.jobs.ExecutionLifecycleStatus
import com.dtolabs.rundeck.core.jobs.JobReferenceItem
import com.dtolabs.rundeck.core.jobs.SubWorkflowExecutionItem
import com.dtolabs.rundeck.core.logging.internal.LogFlusher
import com.dtolabs.rundeck.app.internal.workflow.MultiWorkflowExecutionListener
import groovy.transform.EqualsAndHashCode
import org.hibernate.sql.JoinType
import org.rundeck.app.data.model.v1.job.workflow.WorkflowData
import org.rundeck.app.data.workflow.WorkflowDataImpl
import rundeck.data.util.ExecReportUtil
import rundeck.data.util.WorkflowStepUtil
import rundeck.services.workflow.WorkflowMetricsWriterImpl
import rundeck.support.filters.BaseNodeFilters
import com.dtolabs.rundeck.app.support.ExecutionContext
import com.dtolabs.rundeck.app.support.ExecutionQuery
import com.dtolabs.rundeck.app.support.QueueQuery
import com.dtolabs.rundeck.core.audit.ActionTypes
import com.dtolabs.rundeck.core.audit.ResourceTypes
import com.dtolabs.rundeck.core.authorization.AuthContext
import com.dtolabs.rundeck.core.authorization.UserAndRolesAuthContext
import com.dtolabs.rundeck.core.common.*
import com.dtolabs.rundeck.core.config.Features
import com.dtolabs.rundeck.core.data.DataContext
import com.dtolabs.rundeck.core.data.SharedDataContextUtils
import com.dtolabs.rundeck.core.dispatcher.ContextView
import com.dtolabs.rundeck.core.dispatcher.DataContextUtils
import com.dtolabs.rundeck.core.execution.ExecutionContextImpl
import com.dtolabs.rundeck.core.execution.ExecutionTypes
import com.dtolabs.rundeck.core.execution.component.SshExportQuotingConfig
import com.dtolabs.rundeck.core.execution.ExecutionListener
import com.dtolabs.rundeck.core.execution.ExecutionReference
import com.dtolabs.rundeck.core.execution.ExecutionValidator
import com.dtolabs.rundeck.core.execution.JobValidationReference
import com.dtolabs.rundeck.core.execution.StepExecutionItem
import com.dtolabs.rundeck.core.execution.WorkflowExecutionServiceThread
import com.dtolabs.rundeck.core.execution.service.NodeExecutorResultImpl
import com.dtolabs.rundeck.core.execution.workflow.*
import com.dtolabs.rundeck.core.execution.workflow.steps.*
import com.dtolabs.rundeck.core.execution.workflow.steps.node.NodeStepException
import com.dtolabs.rundeck.core.execution.workflow.steps.node.NodeStepExecutionItem
import com.dtolabs.rundeck.core.execution.workflow.steps.node.NodeStepExecutor
import com.dtolabs.rundeck.core.execution.workflow.steps.node.NodeStepResult
import com.dtolabs.rundeck.core.jobs.JobLifecycleComponentException
import com.dtolabs.rundeck.core.jobs.JobLifecycleStatus
import com.dtolabs.rundeck.core.jobs.JobPreExecutionEvent
import com.dtolabs.rundeck.core.logging.*
import com.dtolabs.rundeck.core.plugins.PluginConfiguration
import com.dtolabs.rundeck.core.storage.keys.KeyStorageTree
import com.dtolabs.rundeck.core.utils.NodeSet
import com.dtolabs.rundeck.core.utils.OptsUtil
import com.dtolabs.rundeck.core.utils.ThreadBoundOutputStream
import com.dtolabs.rundeck.core.jobs.JobExecutionItem
import com.dtolabs.rundeck.core.jobs.JobRefCommand
import com.dtolabs.rundeck.execution.JobReferenceFailureReason
import com.dtolabs.rundeck.plugins.ServiceNameConstants
import com.dtolabs.rundeck.plugins.jobs.JobPreExecutionEventImpl
import com.dtolabs.rundeck.plugins.logging.LogFilterPlugin
import grails.events.EventPublisher
import grails.events.annotation.Publisher
import grails.events.annotation.Subscriber
import grails.gorm.transactions.NotTransactional
import grails.gorm.transactions.Transactional
import grails.web.mapping.LinkGenerator
import groovy.transform.CompileStatic
import groovy.transform.ToString
import org.apache.commons.io.FileUtils
import org.hibernate.JDBCException
import org.hibernate.StaleObjectStateException
import org.hibernate.criterion.CriteriaSpecification
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import java.util.concurrent.TimeUnit
import org.hibernate.type.StandardBasicTypes
import org.rundeck.app.AppConstants
import org.rundeck.app.authorization.AppAuthContextProcessor
import org.rundeck.app.auth.types.AuthorizingProject
import org.rundeck.app.data.model.v1.job.JobData
import org.rundeck.app.data.model.v1.job.option.OptionData
import rundeck.data.constants.ExecutionConstants
import rundeck.data.execution.ExecutionAbortEventData
import rundeck.data.report.SaveReportRequestImpl
import org.rundeck.app.data.providers.v1.report.ExecReportDataProvider
import org.rundeck.app.data.providers.v1.user.UserDataProvider
import org.rundeck.app.data.providers.v1.execution.ReferencedExecutionDataProvider
import org.rundeck.app.data.providers.v1.execution.JobStatsDataProvider
import org.rundeck.core.auth.access.NotFound
import org.rundeck.core.auth.access.UnauthorizedAccess
import org.rundeck.app.authorization.domain.execution.AuthorizingExecution
import org.rundeck.app.components.jobs.JobQuery
import org.rundeck.core.auth.AuthConstants
import org.rundeck.core.auth.app.RundeckAccess
import org.rundeck.storage.api.StorageException
import org.rundeck.util.Sizes
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.context.ApplicationContext
import org.springframework.context.ApplicationContextAware
import org.springframework.context.MessageSource
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.validation.ObjectError
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.servlet.support.RequestContextUtils as RCU
import rundeck.*
import rundeck.data.util.OptionsParserUtil
import rundeck.quartzjobs.ExecutionJob
import rundeck.services.audit.AuditEventsService
import rundeck.services.events.ExecutionCompleteEvent
import rundeck.services.events.ExecutionPrepareEvent
import rundeck.services.execution.ThresholdValue
import rundeck.services.feature.FeatureService
import rundeck.services.logging.ExecutionLogWriter
import rundeck.services.logging.LoggingThreshold
import org.rundeck.app.config.SysConfigProp
import org.rundeck.app.config.SystemConfig
import org.rundeck.app.config.SystemConfigurable

import jakarta.annotation.PreDestroy
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.HttpSession
import java.nio.charset.Charset
import java.sql.Time
import java.sql.Timestamp
import javax.sql.DataSource
import java.text.DateFormat
import java.text.MessageFormat
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.function.Consumer
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException
import java.time.DateTimeException
import java.time.ZoneId
import java.util.stream.Collectors

/**
 * Coordinates Command executions via Ant Project objects
 */
@Transactional
class ExecutionService implements ApplicationContextAware, StepExecutor, NodeStepExecutor, EventPublisher, SystemConfigurable {
    static Logger executionStatusLogger = LoggerFactory.getLogger("org.rundeck.execution.status")

    def FrameworkService frameworkService
    AppAuthContextProcessor rundeckAuthContextProcessor
    def notificationService
    def ScheduledExecutionService scheduledExecutionService
    def ReportService reportService
    def LoggingService loggingService
    def WorkflowService workflowService
    def StorageService storageService
    MicrometerExecutionMetricsService micrometerExecutionMetricsService

    def ThreadBoundOutputStream sysThreadBoundOut
    def ThreadBoundOutputStream sysThreadBoundErr
    def String defaultLogLevel

    def ApplicationContext applicationContext
    def metricService
    def apiService
    def grailsLinkGenerator
    def logFileStorageService
    MessageSource messageSource
    def jobStateService
    def rundeckNodeService
    def grailsApplication
    def configurationService
    FeatureService featureService
    def executionUtilService
    ExecutionValidator executionValidatorService
    def fileUploadService
    def pluginService
    def executorService
    JobLifecycleComponentService jobLifecycleComponentService
    def executionLifecycleComponentService

    AuditEventsService auditEventsService
    UserDataProvider userDataProvider
    ExecReportDataProvider execReportDataProvider
    ReferencedExecutionDataProvider referencedExecutionDataProvider
    JobStatsDataProvider jobStatsDataProvider

    // Configuration keys for execution count cache and optimizations
    static final String EXECUTION_COUNT_CACHE_ENABLED = 'api.executionQueryConfig.countCache.enabled'
    static final String EXECUTION_COUNT_CACHE_TTL_SECONDS = 'api.executionQueryConfig.countCache.ttl'
    static final String SIMPLE_COUNT_ENABLED = 'api.executionQueryConfig.countPerformance.enabled'
    static final int DEFAULT_CACHE_TTL_SECONDS = 30
    static final int DEFAULT_CACHE_MAX_SIZE = 1000

    /**
     * Cache key for execution count queries.
     * All fields are immutable Strings/Boolean for reliable equals/hashCode.
     * Only supports single job filter - queries with multiple jobs are not cached.
     */
    @ToString(includeNames = true)
    @EqualsAndHashCode
    static class ExecutionCountCacheKey {
        final String project
        final String status
        final String user
        final String execType
        /** Normalized to a String to keep the all-Strings/Boolean invariant above. */
        final String execTypeExclude
        final Boolean adhoc
        final String recentFilter
        final String olderFilter
        final String jobId  // Single job ID only
        
        ExecutionCountCacheKey(Map args) {
            this.project = args.project
            this.status = args.status
            this.user = args.user
            this.execType = args.execType
            this.execTypeExclude = args.execTypeExclude
            this.adhoc = args.adhoc
            this.recentFilter = args.recentFilter
            this.olderFilter = args.olderFilter
            this.jobId = args.jobId
        }

        /**
         * Factory method to create a cache key from an ExecutionQuery.
         * Only single job ID is supported in cache key. Multiple job IDs should be
         * handled by isCacheableQuery() returning false.
         */
        static ExecutionCountCacheKey fromQuery(ExecutionQuery query) {
            // Extract single job ID (isCacheableQuery ensures size <= 1)
            String jobId = null
            if (query.jobIdListFilter && query.jobIdListFilter.size() == 1) {
                jobId = query.jobIdListFilter[0]?.toString()
            }
            
            new ExecutionCountCacheKey(
                project: query.projFilter,
                status: query.statusFilter,
                user: query.userFilter,
                execType: query.executionTypeFilter,
                execTypeExclude: query.excludeExecutionTypeFilter?.sort()?.join(','),
                adhoc: query.adhoc,
                recentFilter: query.recentFilter,
                olderFilter: query.olderFilter,
                jobId: jobId
            )
        }

        /**
         * Invalidate a specific cache entry.
         */
        static void invalidate(Cache<ExecutionCountCacheKey, Long> cache, ExecutionCountCacheKey key) {
            if (cache != null && key != null) {
                cache.invalidate(key)
            }
        }

        /**
         * Invalidate all cache entries for a specific project.
         */
        static void invalidateForProject(Cache<ExecutionCountCacheKey, Long> cache, String project) {
            if (cache != null && project != null) {
                cache.asMap().keySet().removeIf { it.project == project }
            }
        }

        /**
         * Invalidate all cache entries for a specific job.
         */
        static void invalidateForJob(Cache<ExecutionCountCacheKey, Long> cache, String jobId) {
            if (cache != null && jobId != null) {
                cache.asMap().keySet().removeIf { it.jobId == jobId }
            }
        }

        /**
         * Invalidate all cache entries.
         */
        static void invalidateAll(Cache<ExecutionCountCacheKey, Long> cache) {
            if (cache != null) {
                cache.invalidateAll()
            }
        }
    }

    // Lazy-initialized cache for execution counts (volatile for thread-safe lazy init)
    private volatile Cache<ExecutionCountCacheKey, Long> executionCountCache

    /**
     * Get or create the execution count cache
     * Cache is created lazily to allow configurationService to be injected
     * Uses double-checked locking for thread-safety
     */
    private Cache<ExecutionCountCacheKey, Long> getExecutionCountCache() {
        if (executionCountCache == null) {
            synchronized(this) {
                if (executionCountCache == null) {
                    int ttlSeconds = configurationService?.getInteger(EXECUTION_COUNT_CACHE_TTL_SECONDS, DEFAULT_CACHE_TTL_SECONDS) ?: DEFAULT_CACHE_TTL_SECONDS
                    executionCountCache = CacheBuilder.newBuilder()
                        .expireAfterWrite(ttlSeconds, TimeUnit.SECONDS)
                        .maximumSize(DEFAULT_CACHE_MAX_SIZE)
                        .build()
                }
            }
        }
        return executionCountCache
    }

    /**
     * Check if execution count caching is enabled
     */
    boolean isExecutionCountCacheEnabled() {
        return configurationService?.getBoolean(EXECUTION_COUNT_CACHE_ENABLED, false) ?: false
    }

    /**
     * Check if simple count optimization is enabled.
     * When enabled, uses HQL count without JOINs for eligible queries.
     * When disabled, always uses criteria-based count.
     * Default: true (enabled)
     */
    boolean isSimpleCountEnabled() {
        return configurationService?.getBoolean(SIMPLE_COUNT_ENABLED, false) ?: false
    }

    static final ThreadLocal<DateFormat> ISO_8601_DATE_FORMAT_WITH_MS_XXX =
        new ThreadLocal<DateFormat>() {
            @Override
            protected DateFormat initialValue() {
                return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX")
            }
        }
    static final ThreadLocal<DateFormat> ISO_8601_DATE_FORMAT_XXX =
        new ThreadLocal<DateFormat>() {
            @Override
            protected DateFormat initialValue() {
                return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX")
            }
        }
    static final ThreadLocal<DateFormat> ISO_8601_DATE_FORMAT_WITH_MS =
        new ThreadLocal<DateFormat>() {
            @Override
            protected DateFormat initialValue() {
                return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSX")
            }
        }
    static final ThreadLocal<DateFormat> ISO_8601_DATE_FORMAT =
        new ThreadLocal<DateFormat>() {
            @Override
            protected DateFormat initialValue() {
                return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssX")
            }
        }

    boolean getExecutionsAreActive(){
        configurationService.executionModeActive
    }

    /**
     * Returns the configured default activity time filter value when the feature is enabled,
     * or null if no filter should be applied. Used to avoid duplicating this logic across controllers.
     * @param params request params — if any param ends with 'Filter', returns null (user already has a filter)
     */
    String getActivityDefaultTimeFilter(def params) {
        if (params.find { it.key.endsWith('Filter') }) {
            return null
        }
        if (featureService?.featurePresent(Features.ACTIVITY_DEFAULT_TIME_FILTER)) {
            def configured = configurationService?.getString('gui.activity.defaultTimeFilter', '1m') ?: '1m'
            return (configured in ['1h', '1d', '1w', '1m']) ? configured : '1m'
        }
        return null
    }

    void setExecutionsAreActive(boolean active){
        configurationService.executionModeActive=active

        if(!active){
            log.info("Rundeck changed to PASSIVE mode: No executions can be run.")
        }else{
            log.info("Rundeck changed to ACTIVE: executions can be run.")
        }
        if(active){
            scheduledExecutionService.rescheduleJobs(frameworkService.isClusterModeEnabled()?frameworkService.getServerUUID():null)
        }else{
            scheduledExecutionService.unscheduleJobs(frameworkService.isClusterModeEnabled()?frameworkService.getServerUUID():null)
        }
    }

    private boolean applicationIsShutdown

    public boolean isApplicationShutdown() {
        return applicationIsShutdown
    }

    @PreDestroy
    void cleanUp() {
        applicationIsShutdown = true;
    }

    @Subscriber("rdpro.shutdown")
    void forceInactive(){
        log.debug("Enterprise Shutdown Received")
        configurationService.setExecutionModeActive(false)
    }

    /**
     * Render execution document for api response
     */

    public def respondExecutionsXml(HttpServletRequest request,HttpServletResponse response, List<Execution> executions, paging = [:]) {

        return apiService.respondExecutionsXml(request,response,executions.collect { Execution e ->
            def data=[
                    execution: e,
                    href: apiService.apiHrefForExecution(e),
                    status: getExecutionState(e),
                    summary: ExecReportUtil.summarizeJob(e),
                    permalink: apiService.guiHrefForExecution(e)
            ]

            if(e.customStatusString){
                data.customStatus=e.customStatusString
            }
            if(e.retryExecution) {
                data.retryExecution = [
                        id    : e.retryExecution.id,
                        href  : apiService.apiHrefForExecution(e.retryExecution),
                        status: getExecutionState(e.retryExecution),
                        permalink: apiService.guiHrefForExecution(e.retryExecution)
                ]
            }
            data
        }, paging)
    }
    /**
     * Render the executions list response. The summary is included when no query is given, when the query
     * requests it, and always for adhoc executions, whose summary is their only description.
     * @param request request
     * @param response response
     * @param executions executions to render
     * @param paging paging data
     * @param query the executions query, or null
     */
    public def respondExecutionsJson(HttpServletRequest request,HttpServletResponse response, List<Execution> executions, paging = [:], ExecutionQuery query  = null) {
        return apiService.respondExecutionsJson(request,response,executions.collect { Execution e ->
                def data=[
                        execution: e,
                        permalink: apiService.guiHrefForExecution(e),
                        href: apiService.apiHrefForExecution(e),
                        status: getExecutionState(e)
                ]

                //check if query is set and executionSummary is defined, always summarize adhoc executions
                //(never a job: executions of a deleted job have no scheduledExecution but keep their jobUuid)
                if (!query || query?.executionSummary || (e.scheduledExecution == null && e.jobUuid == null)) {
                    data.summary = ExecReportUtil.summarizeJob(e)
                }

                if(e.customStatusString){
                    data.customStatus=e.customStatusString
                }
                if(e.retryExecution){
                    data.retryExecution=[
                            id:e.retryExecution.id,
                            permalink: apiService.guiHrefForExecution(e.retryExecution),
                            href: apiService.apiHrefForExecution(e.retryExecution),
                            status: getExecutionState(e.retryExecution),
                    ]
                }
                data
            }, paging)
    }

    /**
     * Render xml or json response data for the result of a call to {@link #deleteBulkExecutionIds(java.util.Collection, com.dtolabs.rundeck.core.authorization.AuthContext, java.lang.String)}
     *
     * @param request
     * @param response
     * @param result
     * @return
     */
    def renderBulkExecutionDeleteResult(request, response, result) {
        def respFormat = 'json'

        if(featureService.featurePresent(Features.LEGACY_XML)) {
             respFormat = apiService.extractResponseFormat(request, response, ['xml', 'json'], 'json')
        }
        def total = result.successTotal + result.failures.size()
        switch (respFormat) {
            case 'xml':
                return apiService.renderSuccessXml(request, response) {
                    deleteExecutions(requestCount: total, allsuccessful: result.successTotal == total) {
                        successful(count: result.successTotal)
                        if (!result.success) {
                            failed(count: result.failures.size()) {
                                result.failures.each { failure ->
                                    delegate.'execution'(id: failure.id, message: failure.message)
                                }
                            }
                        }
                    }
                }
                break;
            case 'json':
            default:
                return apiService.renderSuccessJson(response) {
                    requestCount(total)
                    allsuccessful(result.successTotal == total)
                    successCount(result.successTotal)
                    failedCount(result.failures ? result.failures.size() : 0)
                    if (result.failures) {
                        failures(result.failures.collect { [message: it.message, id: it.id] })
                    }
                }
                break
        }
    }


    def listLastExecutionsPerProject(AuthContext authContext, int max=5){
        def projects = frameworkService.projectNames(authContext)

        def c = Execution.createCriteria()
        def lastexecs=[:]
        projects.each { proj ->
            def results = c.list {
                eq("project",proj)
                maxResults(max)
                order("dateCompleted","desc")
            }
            lastexecs[proj]=results
        }
        return lastexecs
    }
    /**
     * Return the last execution id in the project
     * @param query
     * @return
     */
    def lastExecutionId(String project) {
        def execs = Execution.createCriteria().get {
            eq('project', project)
            order('dateCompleted', 'desc')
            maxResults(1)
            projections {
                property('id')
            }
        }
        return execs ?: null
    }

    /**
     * query queue, returns map [:]:
     *
     * query: query object
     * _filters: map of used filter names-&gt; properties
     * jobs: map of ID to ScheduledExecution for matching jobs
     * nowrunning: list of Executions
     * total: total executions
     */
    def queryQueue(QueueQuery query){
        def eqfilters = [
                proj: 'project',
        ]
        def txtfilters = [
            obj:'name',
            type:'type',
            cmd:'command',
            user:'user',
        ]
        def schedTxtFilters= [
            job:'jobName',
        ]
        def schedPathFilters=[
            groupPath: 'groupPath'
        ]
        def schedExactFilters= [
            groupPathExact:'groupPath',
            jobId:'uuid'
        ]
        def schedFilterKeys= (schedExactFilters.keySet() + schedTxtFilters.keySet() + schedPathFilters.keySet())

        def filters = [ :]
        filters.putAll(txtfilters)
        filters.putAll(eqfilters)

        def Date endAfterDate = new Date(System.currentTimeMillis()-1000*60*60)
        if(query && query.doendafterFilter){
            endAfterDate = query.endafterFilter
        }
        def Date nowDate = new Date()

        def allProjectsQuery=query.projFilter=='*';
        def multiProjectsQuery = query.projFilter?.indexOf(',') > 0

        def crit = Execution.createCriteria()
        def runlist = crit.list{
            if(query?.max){
                maxResults(query.max.toInteger())
            }else{
                maxResults(configurationService.getInteger("pagination.default.max",20))
            }
            if(query?.offset){
                firstResult(query.offset.toInteger())
            }

             if(query ){
                txtfilters.each{ key,val ->
                    if(query["${key}Filter"]){
                        ilike(val,'%'+query["${key}Filter"]+'%')
                    }
                }
                if(!allProjectsQuery){

                    eqfilters.each { filtPrefix, fieldName ->
                        if (query["${filtPrefix}Filter"]) {
                            if (!multiProjectsQuery) {
                                eq(fieldName, query["${filtPrefix}Filter"])
                            } else {
                                or {
                                    query["${filtPrefix}Filter"].split(/,/).each { xval ->
                                        eq(fieldName, xval.trim())
                                    }
                                }
                            }
                        }
                    }
                }

                //Execution types to leave out, NULL-safe for rows predating the column
                if (query.excludeExecutionTypeFilter) {
                    or {
                        isNull('executionType')
                        not { inList('executionType', query.excludeExecutionTypeFilter) }
                    }
                }

                //running status filter.
                if (query.runningFilter) {
                    Date now = new Date()
                    if (EXECUTION_SCHEDULED == query.runningFilter ) {
                        eq('status', EXECUTION_SCHEDULED)
                    }
                    else if (EXECUTION_QUEUED == query.runningFilter ){
                        eq('status', EXECUTION_QUEUED)
                    }
                    else if ('running' == query.runningFilter) {
                        and{
                            isNotNull('dateStarted')
                            isNull('dateCompleted')
                            if(!query.considerPostponedRunsAsRunningFilter){
                                or {
                                    isNull('status')
                                        and{
                                            ne('status', ExecutionService.EXECUTION_SCHEDULED)
                                            ne('status', ExecutionService.EXECUTION_QUEUED)
                                        }
                                }
                            }
                        }
                    } else {
                        and {
                            eq('status', 'completed' == query.runningFilter ? 'true' : 'false')
                            eq('cancelled', 'killed' == query.runningFilter ? 'true' : 'false')
                            isNotNull('dateCompleted')
                        }
                    }
                 }
                 def schedfilts=[:]
                 schedFilterKeys.each {
                     if( query["${it}Filter"]){
                         schedfilts[it]= query["${it}Filter"]
                     }
                 }
                 if(schedfilts.groupPath=='*'){
                     schedfilts.remove('groupPath')
                 }
                 if(schedfilts){
                     if(schedfilts['jobId'] == 'null'){
                         isNull('scheduledExecution')
                     }else{
                         scheduledExecution {
                             schedExactFilters.each{key,v->
                                 if (query["${key}Filter"] == 'null') {
                                     isNull(v)
                                 } else if (query["${key}Filter"] == '!null') {
                                     isNotNull(v)
                                 } else if (query["${key}Filter"]) {
                                     eq(v, query["${key}Filter"] )
                                 }
                             }
                             schedTxtFilters.each{key,v->
                                 if (query["${key}Filter"]) {
                                     ilike(v, '%'+query["${key}Filter"] + '%')
                                 }
                             }
                             schedPathFilters.each{key,v->
                                 if (query["${key}Filter"]) {
                                     ilike(v, query["${key}Filter"] + '%')
                                 }
                             }
                         }
                     }
                 }

                    isNull("dateCompleted")
            } else{
                        isNull("dateCompleted")
            }

            if(query && query.sortBy && filters[query.sortBy]){
                order(filters[query.sortBy],query.sortOrder=='ascending'?'asc':'desc')
            }else{
                order("dateStarted","desc")
            }

        };
        def currunning=[]
        runlist.each{
            currunning<<it
        }

        def total = Execution.createCriteria().count{

             if(query ){
                txtfilters.each{ key,val ->
                    if(query["${key}Filter"]){
                        ilike(val,'%'+query["${key}Filter"]+'%')
                    }
                }

                 if(!allProjectsQuery){
                     eqfilters.each { filtPrefix, fieldName ->
                         if (query["${filtPrefix}Filter"]) {
                             if (!multiProjectsQuery) {
                                 eq(fieldName, query["${filtPrefix}Filter"])
                             } else {
                                 or {
                                     query["${filtPrefix}Filter"].split(/,/).each { xval ->
                                         eq(fieldName, xval.trim())
                                     }
                                 }
                             }
                         }
                     }
                 }

                 //Execution types to leave out, NULL-safe for rows predating the column
                 if (query.excludeExecutionTypeFilter) {
                     or {
                         isNull('executionType')
                         not { inList('executionType', query.excludeExecutionTypeFilter) }
                     }
                 }

                 //running status filter.
                 if (query.runningFilter) {
                     Date now = new Date()
                     if (EXECUTION_SCHEDULED == query.runningFilter ) {
                         eq('status', EXECUTION_SCHEDULED)
                     }
                     else if (EXECUTION_QUEUED == query.runningFilter ){
                         eq('status', EXECUTION_QUEUED)
                     }
                     else if ('running' == query.runningFilter) {
                         and{
                             isNotNull('dateStarted')
                             isNull('dateCompleted')
                             if(!query.considerPostponedRunsAsRunningFilter){
                                 or {
                                     isNull('status')
                                     and{
                                         ne('status', ExecutionService.EXECUTION_SCHEDULED)
                                         ne('status', ExecutionService.EXECUTION_QUEUED)
                                     }
                                 }
                             }
                         }
                     } else {
                         and {
                             eq('status', 'completed' == query.runningFilter ? 'true' : 'false')
                             eq('cancelled', 'killed' == query.runningFilter ? 'true' : 'false')
                             isNotNull('dateCompleted')
                         }
                     }
                 }

                 def schedfilts = [:]
                 schedFilterKeys.each {
                     if (query["${it}Filter"]) {
                         schedfilts[it] = query["${it}Filter"]
                     }
                 }
                 if (schedfilts.groupPath == '*') {
                     schedfilts.remove('groupPath')
                 }
                 if (schedfilts) {
                     if (schedfilts['jobId'] == 'null') {
                         isNull('scheduledExecution')
                     } else {
                         scheduledExecution {
                             schedExactFilters.each { key, v ->
                                 if (query["${key}Filter"] == 'null') {
                                     isNull(v)
                                 } else if (query["${key}Filter"] == '!null') {
                                     isNotNull(v)
                                 } else if (query["${key}Filter"]) {
                                     eq(v, query["${key}Filter"])
                                 }
                             }
                             schedTxtFilters.each { key, v ->
                                 if (query["${key}Filter"]) {
                                     ilike(v, '%' + query["${key}Filter"] + '%')
                                 }
                             }
                             schedPathFilters.each { key, v ->
                                 if (query["${key}Filter"]) {
                                     ilike(v, query["${key}Filter"] + '%')
                                 }
                             }
                         }
                     }
                 }

                isNull("dateCompleted")
            }else{
                isNull("dateCompleted")
            }
        }

        return [
            query     : query,
            _filters  : filters,
            nowrunning: currunning,
            total     : total
        ]
    }

    def public finishQueueQuery(query,params,model){
       if(!query.max){
           query.max = configurationService.getInteger('pagination.default.max', 20)
       }
       if(!query.offset){
           query.offset=0
       }

       def paginateParams=[:]
       if(query){
           model._filters.each{ key,val ->
               if(params["${key}Filter"]){
                   paginateParams["${key}Filter"]=params["${key}Filter"]
               }
           }
       }
       def displayParams = [:]
       displayParams.putAll(paginateParams)

       params.each{key,val ->
           if(key ==~ /^(start|end)(do|set|before|after)Filter.*/){
               paginateParams[key]=val
           }
       }
       if(query){
           if(query.recentFilter && query.recentFilter!='-'){
               displayParams.put("recentFilter",query.recentFilter)
               paginateParams.put("recentFilter",query.recentFilter)
               query.dostartafterFilter=false
               query.dostartbeforeFilter=false
               query.doendafterFilter=false
               query.doendbeforeFilter=false
           }else{
               if(query.dostartafterFilter && query.startafterFilter){
                   displayParams.put("startafterFilter",query.startafterFilter)
                   paginateParams.put("dostartafterFilter","true")
               }
               if(query.dostartbeforeFilter && query.startbeforeFilter){
                   displayParams.put("startbeforeFilter",query.startbeforeFilter)
                   paginateParams.put("dostartbeforeFilter","true")
               }
               if(query.doendafterFilter && query.endafterFilter){
                   displayParams.put("endafterFilter",query.endafterFilter)
                   paginateParams.put("doendafterFilter","true")
               }
               if(query.doendbeforeFilter && query.endbeforeFilter){
                   displayParams.put("endbeforeFilter",query.endbeforeFilter)
                   paginateParams.put("doendbeforeFilter","true")
               }
           }
       }
       def remkeys=[]
       if(!query || !query.dostartafterFilter){
           paginateParams.each{key,val ->
               if(key ==~ /^startafterFilter.*/){
                   remkeys.add(key)
               }
           }
       }
       if(!query || !query.dostartbeforeFilter){
           paginateParams.each{key,val ->
               if(key ==~ /^startbeforeFilter.*/){
                   remkeys.add(key)
               }
           }
       }
       if(!query || !query.doendafterFilter){
           paginateParams.each{key,val ->
               if(key ==~ /^endafterFilter.*/){
                   remkeys.add(key)
               }
           }
       }
       if(!query || !query.doendbeforeFilter){
           paginateParams.each{key,val ->
               if(key ==~ /^endbeforeFilter.*/){
                   remkeys.add(key)
               }
           }
       }
       remkeys.each{
           paginateParams.remove(it)
       }

       def tmod=[max: query?.max?query.max:20,
           offset:query?.offset?query.offset:0,
           paginateParams:paginateParams,
           displayParams:displayParams]
       model.putAll(tmod)
       return model
   }



    /**
     * Set the result status to FAIL for any Executions that are not complete,
     * excludes executions which are still scheduled and haven't started.
     *
     * @param serverUUID if not null, only match executions assigned to the given serverUUID
     */
    def cleanupRunningJobsAsync(String serverUUID = null, String status = null, Date before = new Date()) {

        def executionIds = Execution.runningExecutionsCriteria.list {
            if (serverUUID == null) {
                isNull('serverNodeUUID')
            } else {
                eq('serverNodeUUID', serverUUID)
            }
            lt('dateStarted', before)

            projections {
                property('id')
            }
        }

        executorService.submit {
            def found = executionIds.collect { Execution.get(it) }
            cleanupRunningJobs(found, status)
        }
    }

    /**
     * Find currently running executions. Excludes executions which are scheduled
     * to run but have not started yet.
     *
     * @param   serverUUID  if not null, only match executions assigned to the given server UUID
     */
    private static def List<Execution> findRunningExecutions(String serverUUID = null, Date before=new Date()) {
        List result = Execution.runningExecutionsCriteria.list {
            lt('dateStarted', before)
            if (serverUUID != null) {
                eq('serverNodeUUID', serverUUID)
            } else {
                isNull('serverNodeUUID')
            }
        }
        return result
    }

    /**
     * Set the result status to FAIL for any Executions that are not complete (Creates a new transaction)
     * @param serverUUID if not null, only match executions assigned to the given serverUUID
     */
    def cleanupRunningJobs(String serverUUID = null, String status = null, Date before = new Date()) {
        cleanupRunningJobs(findRunningExecutions(serverUUID, before), status)
    }

    /**
     * Set the result status to FAIL for any Executions that are not complete (creates a new transaction)
     * @param serverUUID if not null, only match executions assigned to the given serverUUID
     */
    def cleanupRunningJobs(List<Execution> found, String status = null) {
        found.each { Execution e ->
            cleanupExecution(e, status)
            log.error("Stale Execution cleaned up: [${e.id}] in ${e.project}")
            metricService.markMeter(this.class.name, 'executionCleanupMeter')
        }
    }

    private void cleanupExecution(Execution e, String status = null) {
        def dateCompleted = new Date()
        saveExecutionState(
                e.scheduledExecution?.uuid,
                e.id,
                [
                        status       : status ?: String.valueOf(false),
                        dateCompleted: dateCompleted,
                        cancelled    : !status
                ],
                null,
                null
        )

        // Update job statistics for cleaned-up executions
        if (e.scheduledExecution?.uuid && e.dateStarted) {
            def time = dateCompleted.time - e.dateStarted.time
            def execStatus = status ?: 'failed'
            updateScheduledExecStatistics(e.scheduledExecution.uuid, e.id, time, execStatus, dateCompleted)
        }
    }

    /**
     * Log details about execution start and finish to a log4j listener named org.rundeck.execution.status
     * @param e
     * @param event @return @param user
     */
    def logExecutionLog4j(Execution e, String event, String user) {
        def (Map mdcprops, String message) = createExecutionLogMDCdata(e)
        mdcprops.event= event
        mdcprops.eventUser= user
        logExecutionLog4jState(mdcprops, event+" ("+ user+"): "+ message)
    }

    protected void logExecutionLog4jState(Map mdcprops, String message) {
        mdcprops.each { k, v -> MDC.put(k,v?.toString())}
        executionStatusLogger.info(message)
        mdcprops.keySet().each(MDC.&remove)
    }

    /**
     * Create the MDC properties and log message describing an execution for the execution status log
     * @param e execution
     * @return list of the MDC properties map and the log message
     */
    protected List createExecutionLogMDCdata(Execution e) {
        def state = getExecutionState(e)
        def execprops = ['user', 'id', 'abortedby', 'dateStarted', 'dateCompleted', 'project', 'argString']
        def jobProps = ['uuid', 'jobName', 'groupPath']
        Map mdcprops=[:]
        execprops.each { k ->
            def v = e[k]
            if (v instanceof Date) {
                //TODO: reformat date
                mdcprops.put(k, v.toString())
                mdcprops.put("${k}Time", v.time.toString())
            } else if (v instanceof String) {
                mdcprops.put(k, v ? v : "-")
            } else {
                mdcprops.put(k, v ? v.toString() : "-")
            }
        }
        mdcprops.put('state', state)
        String jobstring = ''
        if (e.scheduledExecution) {
            jobProps.each { k ->
                final var = e.scheduledExecution[k]
                mdcprops.put(k, var ? var : '-')
            }
            jobstring = " job: " + e.scheduledExecution.extid + " " + (e.scheduledExecution.groupPath ?: '') + "/" +
                    e.scheduledExecution.jobName
        } else {
            def workflowData = e.getWorkflowData()
            def adhocCommand = workflowData?.commands?.size()==1 ? WorkflowStepUtil.getCommandString(workflowData.commands[0]) : null
            if (adhocCommand) {
                mdcprops.put("command", adhocCommand)
                jobstring += " command: " + adhocCommand
            }
            jobProps.each{k->
                mdcprops[k]='-'
            }
        }
        [mdcprops, "id: " + e.id +" state: " + state +  " project: " + e.project + " user: " + e.user + jobstring]
    }

    public logExecution(uri,project,user,issuccess,statusString,execId,Date startDate=null, jobExecId=null, jobName=null,
                        jobSummary=null,iscancelled=false,istimedout=false,willretry=false, nodesummary=null,
                        abortedby=null, succeededNodeList=null, failedNodeList=null, filter=null, executionUuid=null, jobUuid=null){

        SaveReportRequestImpl saveReportRequest = new SaveReportRequestImpl()
        def internalLog = LoggerFactory.getLogger("ExecutionService")
        if(null==project || null==user  ){
            //invalid
            internalLog.error("could not send execution report: some required values were null: (project:${project},user:${user})")
            return
        }

        if(execId){
            saveReportRequest.executionId=execId
        }
        if(executionUuid){
            saveReportRequest.executionUuid=executionUuid
        }
        if(startDate){
            saveReportRequest.dateStarted=startDate
        }
        if(jobExecId){
            saveReportRequest.jobId=jobExecId
        }
        if(jobName){
            saveReportRequest.reportId=jobName
            saveReportRequest.adhocExecution = false
        }else{
            saveReportRequest.reportId='adhoc'
            saveReportRequest.adhocExecution = true
        }

        if(succeededNodeList){
            saveReportRequest.succeededNodeList = succeededNodeList
        }
        if(failedNodeList){
            saveReportRequest.failedNodeList = failedNodeList
        }
        if(filter){
            saveReportRequest.filterApplied = filter
        }
        saveReportRequest.project=project

        if(iscancelled && abortedby){
            saveReportRequest.abortedByUser=abortedby
        }else if(iscancelled){
            saveReportRequest.abortedByUser=user
        }
        if(jobUuid){
            saveReportRequest.jobUuid = jobUuid
        }
        saveReportRequest.author=user
        saveReportRequest.title= jobSummary?jobSummary:"Rundeck Job Execution"

        def statusMap =[
                true:'succeed',
                (EXECUTION_SUCCEEDED):'succeed',
                (EXECUTION_ABORTED):'cancel',
                (EXECUTION_FAILED_WITH_RETRY):'retry',
                (EXECUTION_TIMEDOUT):'timeout',
                (EXECUTION_FAILED):'fail',
                false:'fail',
        ]
        saveReportRequest.status= statusMap[statusString]?:'other'
        saveReportRequest.node= null!=nodesummary?nodesummary: frameworkService.getFrameworkNodeName()

        saveReportRequest.message=(statusString? "Job status ${statusString}" : issuccess?'Job completed successfully':iscancelled?('Job killed by: '+(abortedby?:user)):
            willretry?'Job Failed (will retry)':istimedout?'Job timed out':'Job failed')
        saveReportRequest.dateCompleted=new Date()
        def result=reportService.reportExecutionResult(saveReportRequest)
        if(result.error){
            log.error("Failed to create report: "+result.errors)
        }
    }

    def static HashMap<String, String> exportContextForExecution(Execution execution, LinkGenerator grailsLinkGenerator) {
        def jobcontext = new HashMap<String, String>()
        if (execution.scheduledExecution) {
            jobcontext.name = execution.scheduledExecution.jobName
            jobcontext.group = execution.scheduledExecution.groupPath
            jobcontext.id = execution.scheduledExecution.extid
            jobcontext.successOnEmptyNodeFilter=execution.scheduledExecution.successOnEmptyNodeFilter?"true":"false"
        }
        if (execution.filter) {
            jobcontext.filter = execution.filter
        }
        jobcontext.execid = execution.id.toString()
        jobcontext.outputfilepath = execution.outputfilepath
        jobcontext.execIdForLogStore = execution.getExecIdForLogStore().toString()
        jobcontext.isRemoteFilePath = execution.isRemoteOutputfilepath().toString()
        jobcontext.executionUuid = execution.uuid
        jobcontext.execDateCompleted = execution.dateCompleted?.toString()
        jobcontext.executionType = execution.executionType
        jobcontext.serverUrl = generateServerURL(grailsLinkGenerator)
        jobcontext.url = generateExecutionURL(execution,grailsLinkGenerator)
        jobcontext.serverUUID = execution.serverNodeUUID
        jobcontext.username = execution.user
        jobcontext['user.name'] = execution.user
        jobcontext.project = execution.project
        jobcontext.loglevel = textLogLevels[execution.loglevel] ?: execution.loglevel
        jobcontext.retryAttempt=Integer.toString(execution.retryAttempt?:0)
        if(execution.retryAttempt>0 && execution.retryOriginalId!=null){
            jobcontext.retryInitialExecId=Long.toString(execution.retryOriginalId)
        }else{
            jobcontext.retryInitialExecId="0"
        }
        if(execution.retryAttempt>0 && execution.retryPrevId!=null){
            jobcontext.retryPrevExecId=Long.toString(execution.retryPrevId)
        }else{
            jobcontext.retryPrevExecId="0"
        }
        jobcontext.wasRetry=Boolean.toString(execution.retryAttempt?true:false)
        jobcontext.threadcount=Integer.toString(execution.nodeThreadcount?:1)
        jobcontext
    }

    static String generateExecutionURL(Execution execution,LinkGenerator grailsLinkGenerator) {
        grailsLinkGenerator.link(controller: 'execution', action: 'show', id: execution.id, absolute: true,
                params: [project: execution.project])
    }
    /**
     * Absolute server base URL exposed as the {@code job.serverUrl} context variable.
     * The link generator resolves the root URL mapping, so the value ends with a trailing slash
     * (e.g. {@code http://host:4440/}). Concatenating it with an absolute path produces a double slash,
     * which the server tolerates (see {@code EmptySegmentCompactingCustomizer}).
     *
     * @param grailsLinkGenerator link generator used to build the absolute URL
     * @return server base URL, or null if no link could be generated
     */
    @CompileStatic
    static String generateServerURL(LinkGenerator grailsLinkGenerator) {
        grailsLinkGenerator.link(controller: 'menu', action: 'index', absolute: true)
    }

    @CompileStatic
    static class AsyncStarted{
        WorkflowExecutionServiceThread thread
        ExecutionLogWriter loghandler
        NodeRecorder noderecorder
        Execution execution
        ScheduledExecution scheduledExecution
        ThresholdValue threshold
        Consumer<Long> periodicCheck
    }
    /**
     * starts an execution in a separate thread, returning a map of [thread:Thread, loghandler:LogHandler, threshold:Threshold]
     */
    AsyncStarted executeAsyncBegin(
            IFramework framework,
            UserAndRolesAuthContext authContext,
            Execution execution,
            ScheduledExecution scheduledExecution = null,
            Map extraParams = null,
            Map extraParamsExposed = null
    ) {
        //TODO: method can be transactional readonly
        execution.refresh()

        // update start date
//        if(!execution.dateStarted) {
//            execution.dateStarted = new Date()
//            def newstr = expandDateStrings(execution.argString, execution.dateStarted)
//            if(newstr!=execution.argString){
//                execution.argString=newstr
//            }
//        }
//        else {
//            println "already have dateStarted"
//        }
//
        // Threshold
        LoggingThreshold globalThreshold = LoggingThreshold.fromMap(getGlobalThresholdLimit(), getGlobalLimitAction())
        LoggingThreshold jobThreshold    = LoggingThreshold.fromMap(getJobThresholdLimit(scheduledExecution), getJobLimitAction(scheduledExecution))
        LoggingThreshold threshold       = LoggingThreshold.createMinimum(jobThreshold, globalThreshold)

        def ExecutionLogWriter loghandler = loggingService.openLogWriter(
                execution,
                logLevelForString(execution.loglevel),
                [user:execution.user, node: framework.getFrameworkNodeName()],
                threshold
        )
        execution.outputfilepath = loghandler.filepath?.getAbsolutePath()
        execution.save(flush:true)
        boolean logsInstalled=false
        try{
            def jobcontext=exportContextForExecution(execution, grailsLinkGenerator)
            loghandler.openStream()

            // RUN-4693: reject options that are not declared on the job. Undeclared option values
            // bypass all server-side validation (validateOptionValues only iterates the job's declared
            // options) yet are still parsed into the option DataContext and exported as RD_OPTION_*
            // env vars. Fail the (already created) execution here — before any workflow step runs —
            // with a clear message in the log output. Opt-in, gated by
            // rundeck.execution.rejectUndeclaredOptions (default false: undeclared options pass through,
            // preserving the legacy behavior; set true to reject them).
            if (scheduledExecution != null
                    && configurationService.getBoolean(AppConstants.SYSTEM_REJECT_UNDECLARED_OPTIONS, false)) {
                Set<String> declaredOptionNames = (scheduledExecution.options?.collect { it.name } ?: []) as Set
                Set<String> providedOptionNames = OptionsParserUtil.parseOptsFromString(execution.argString)?.keySet() ?: ([] as Set)
                List<String> undeclaredOptionNames = providedOptionNames.findAll { !declaredOptionNames.contains(it) }.sort()
                if (undeclaredOptionNames) {
                    loghandler.logError(
                            "Execution rejected: option(s) not defined on this job were provided: " +
                            "${undeclaredOptionNames}. Update the job definition or remove these options, " +
                            "or set rundeck.execution.rejectUndeclaredOptions=false to allow them."
                    )
                    throw new ExecutionServiceException(
                            "Options not defined on this job were provided: ${undeclaredOptionNames}",
                            "options-not-declared"
                    )
                }
            }

            // Before execute the job, check if there is any pre execution check error. If there is some error throw a JobLifecycleComponentException
            // This will let the loghandler save the error message into the execution log file.
            String preExecutionCheckError = execution.getExtraMetadataMap().get(JobPreExecutionEvent.getName())
            if(preExecutionCheckError) {
                throw new JobLifecycleComponentException("Pre Job Execution Check Failure: ${preExecutionCheckError}")
            }

            //manages workflow step+node context data
            ContextManager contextmanager = new ContextManager()
            ContextLogWriter directLogWriter = new ContextLogWriter(loghandler)
            LoggerWithContext directLogger = new LoggerWithContext(directLogWriter, contextmanager)


            //can create contexts for using log filter plugins
            def logFilterPluginLoader = pluginService.createSimplePluginLoader(
                    execution.project,
                    framework,
                    pluginService.getRundeckPluginRegistry().createPluggableService(LogFilterPlugin)
            )

            //Root level override allows plugins to filter all output, even outside a workflow step (e.g.
            // debug output)
            def rootoverride = new OverridableStreamingLogWriter(loghandler)

            def globalConfig = getGlobalPluginConfigurations(execution.project)

            def rootLogManager = new LoggingManagerImpl(
                    rootoverride,
                    directLogger,
                    logFilterPluginLoader,
                    globalConfig
            )



            //workflow level override selectively overrides logging with per-step plugin configurations
            def workflowoverride = new OverridableStreamingLogWriter(rootoverride)

            LoggerWithContext workflowlogger = new LoggerWithContext(
                    new ContextLogWriter(workflowoverride),
                    contextmanager
            )
            def workflowLogManager = new LoggingManagerImpl(
                    workflowoverride,
                    directLogger,
                    logFilterPluginLoader,
                    scheduledExecution ?
                            ExecutionUtilService.createLogFilterConfigs(
                                    (execution.getWorkflowData())?.getPluginConfigDataList(ServiceNameConstants.LogFilter)
                            ) + globalConfig :
                            globalConfig
            )

            def secureOptionNodeDeferred = [:]
            if(scheduledExecution) {
                if(!extraParamsExposed){
                    extraParamsExposed=[:]
                }
                if(!extraParams){
                    extraParams=[:]
                }
                Map<String, String> args = OptionsParserUtil.parseOptsFromString(execution.argString)
                ignoreDefaultValuesForSecureOptions(scheduledExecution, extraParams, extraParamsExposed)
                loadSecureOptionStorageDefaults(scheduledExecution, extraParamsExposed, extraParams, authContext, true,
                        args, jobcontext, secureOptionNodeDeferred, { String msg -> loghandler.logWarn(msg) })
            }
            String inputCharset=frameworkService.getDefaultInputCharsetForProject(execution.project)


            NodeRecorder recorder = new NodeRecorder()

            //create listener to handle log messages
            WorkflowExecutionListenerImpl executionListener = new WorkflowExecutionListenerImpl(
                    recorder,
                    workflowlogger
            )

            def executionLifecyclePluginConfigs = scheduledExecution ?
                    executionLifecycleComponentService.getExecutionLifecyclePluginConfigSetForJob(scheduledExecution) :
                    null
            def executionLifecyclePluginExecHandler = executionLifecycleComponentService.getExecutionHandler(executionLifecyclePluginConfigs, execution.asReference())

            WorkflowData eWorkflowData = execution.getWorkflowData()

            if (eWorkflowData.hasConditionalSteps()) {
                boolean featureEnabled = featureService.featurePresent(Features.EARLY_ACCESS_JOB_CONDITIONAL)
                if(!featureEnabled) {
                    def msg = "Job [${scheduledExecution.jobName}] has conditional steps and the conditional logic feature is not enabled"
                    throw new ExecutionServiceException(msg, "Conditional Steps not supported")
                }
            }

            WorkflowExecutionItem item = executionUtilService.createExecutionItemForWorkflow(eWorkflowData, execution.project)

            StepExecutionContext createInitContext = createContext(
                    execution,
                    null,
                    framework,
                    authContext,
                    execution.user,
                    jobcontext,
                    null,
                    null,
                    null,
                    extraParams,
                    extraParamsExposed,
                    inputCharset,
                    workflowLogManager,
                    secureOptionNodeDeferred
            )

            if (executionLifecyclePluginExecHandler != null) {
                ExecutionLifecycleStatus executionLifecycleStatus = executionLifecyclePluginExecHandler.beforeWorkflowIsSet(createInitContext, item).orElse(null)
                if(executionLifecycleStatus?.useNewValues){
                    createInitContext = executionLifecycleStatus.getExecutionContext()?:createInitContext

                    if(executionLifecycleStatus?.isUpdateWorkflowDataValues()){
                        item = executionLifecycleStatus.workflow
                    }
                }
            }

            WorkflowExecutionListener execStateListener = workflowService.createWorkflowStateListenerForExecution(
                    execution,
                    item.workflow,
                    framework,
                    authContext,
                    jobcontext,
                    extraParamsExposed
            )
            Consumer<Long> checkpoint = logFileStorageService.createPeriodicCheckpoint(execution)
            def wfEventListener = new WorkflowEventLoggerListener(executionListener)
            def logOutFlusher = new LogFlusher()
            def logErrFlusher = new LogFlusher()
            def wfStepMetricsListener = new WorkflowExecutionListenerStepMetrics(new WorkflowMetricsWriterImpl(metricService))
            def stepNodeUsageListener = new StepNodeUsageWorkflowListener(execution.id)
            def listenersList = [
                    contextmanager,
                    executionListener, //manages context for logging
                    wfEventListener, //emits state change events to log
                    execStateListener, //updates WF execution state model
                    logOutFlusher, //flushes stdout output after node steps
                    logErrFlusher, //flush stderr output after node steps
                    wfStepMetricsListener, //collects step metrics
                    stepNodeUsageListener, //accumulates per-step-node elapsed time and dispatch count
                    /*new EchoExecListener() */
            ]
            def multiListener = MultiWorkflowExecutionListener.create(
                    executionListener, //delegate for ExecutionListener
                    loadAdditionalListeners(listenersList)
            )

            StepExecutionContext executioncontext = ExecutionContextImpl.builder(createInitContext)
                    .executionListener(multiListener)
                    .workflowExecutionListener(multiListener)
                    .addComponent(
                            SshExportQuotingConfig.COMPONENT_NAME,
                            new SshExportQuotingConfig(resolveSshExportQuoting()),
                            SshExportQuotingConfig
                    )
                    .build()

            fileUploadService.executionBeforeStart(
                    new ExecutionPrepareEvent(
                            execution: execution,
                            job: scheduledExecution,
                            context: executioncontext
                    )
            )


            logExecutionLog4j(execution, "start", execution.user)
            if (scheduledExecution) {
                //send onstart notification
                // Resolved here rather than inside the notification path. ExecutionJob computes the
                // same value, but only after the execution thread has started -- too late for this
                // trigger. Querying here still keeps it out of the notification transaction, which
                // spans SMTP and HTTP sends during which the connection can be closed by the server.
                notificationService.asyncTriggerJobNotification('start', scheduledExecution.uuid,
                        [execution: execution, context:executioncontext,
                         averageDuration: getAverageDuration(scheduledExecution.uuid)])

            }
            //install custom outputstreams for System.out and System.err for this thread and any child threads
            //output will be sent to loghandler instead.
            sysThreadBoundOut.installThreadStream(
                    loggingService.createLogOutputStream(
                            workflowoverride,
                            LogLevel.NORMAL,
                            contextmanager,
                            logOutFlusher,
                            inputCharset ? Charset.forName(inputCharset) : null
                    )
            )
            sysThreadBoundErr.installThreadStream(
                    loggingService.createLogOutputStream(
                            workflowoverride,
                            LogLevel.ERROR,
                            contextmanager,
                            logErrFlusher,
                            inputCharset ? Charset.forName(inputCharset) : null
                    )
            )
            logsInstalled=true

            //create service object for the framework and listener
            Thread thread = new WorkflowExecutionServiceThread(
                    framework.getWorkflowExecutionService(),
                    item,
                    executioncontext,
                    workflowLogManager,
                    executionLifecyclePluginExecHandler
            )

            thread.start()
            log.debug("started thread")
            micrometerExecutionMetricsService?.recordExecutionStart(execution)
            return new AsyncStarted(
                    thread            : thread,
                    loghandler        : loghandler,
                    noderecorder      : recorder,
                    execution         : execution,
                    scheduledExecution: scheduledExecution,
                    threshold         : threshold,
                    periodicCheck     : checkpoint
            )
        } catch(Throwable e) {
            log.error("Failed while starting execution: ${execution.id}", e)
            loghandler.logError('Failed to start execution: ' + e.getClass().getName() + ": " + e.message)
            if(logsInstalled) {
                sysThreadBoundOut.removeThreadStream()?.close()
                sysThreadBoundErr.removeThreadStream()?.close()
            }
            loghandler.close()
            return null
        }
    }

    /**
     * Nullify the secure options with default values in order to prevent
     * its usage at execution time.
     *
     * @param scheduledExecution
     * @param extraParams
     * @param extraParamsExposed
     */
    static void ignoreDefaultValuesForSecureOptions(
            ScheduledExecution scheduledExecution,
            Map extraParams,
            Map extraParamsExposed
    ){
        def secureOptionsWithDefaultValues = scheduledExecution.options?.findAll{
            it.secureInput && it.defaultValue
        }?.findAll{
            extraParamsExposed.containsKey(it.name) || extraParams.containsKey(it.name)
        }
        if( secureOptionsWithDefaultValues ){
            secureOptionsWithDefaultValues.each {option ->
                if( extraParamsExposed.containsKey(option.name)){
                    extraParamsExposed.remove(option.name)
                }
                if( extraParams.containsKey(option.name)){
                    extraParams.remove(option.name)
                }
            }
        }
    }

    private Map getGlobalThresholdLimit() {
        String globalLimit = configurationService.getString(LoggingThreshold.EXECUTION_LOGS_OUTPUT_LIMIT)
        return ScheduledExecution.parseLogOutputThreshold(globalLimit)
    }

    private Map getJobThresholdLimit(ScheduledExecution scheduledExecution) {
        String jobLimit = scheduledExecution?.logOutputThreshold
        return ScheduledExecution.parseLogOutputThreshold(jobLimit)
    }

    private String getGlobalLimitAction() {
        return configurationService.getString(LoggingThreshold.EXECUTION_LOGS_LIMIT_ACTION)
    }

    private String getJobLimitAction(ScheduledExecution scheduledExecution) {
        return scheduledExecution?.logOutputThresholdAction
    }

    private List<WorkflowExecutionListener> loadAdditionalListeners(List<WorkflowExecutionListener> listeners){
        ServiceLoader<WorkflowExecutionListener> additionalListeners = ServiceLoader.load(
                WorkflowExecutionListener
        )
        additionalListeners.each {
            listeners.add(it)
        }
        return listeners
    }
    /**
     * Return true if password can be read
     * @param authContext
     * @param storagePath
     * @param failIfMissing
     * @return
     */
    boolean canReadStoragePassword(AuthContext authContext, String storagePath, boolean failIfMissing){
        if(storagePath?.contains('${')){
            return true;//bypass validation if uses an execution variable
        }
        def keystore = storageService.storageTreeWithContext(authContext)
        try {
            return keystore.hasPassword(storagePath)
        } catch (StorageException e) {
            if (failIfMissing) {
                throw new ExecutionServiceException(
                        "Could not read password, storage path ${storagePath}: ${e.message}",
                        e
                )
            }
            return false;
        } catch (Exception e) {
            // Storage plugins (e.g. CyberArk) may throw unchecked errors such as NPE
            log.error("Error checking key storage path ${storagePath}", e)
            if (failIfMissing) {
                throw new ExecutionServiceException(
                        "Could not read password, storage path ${storagePath}: Key Storage plugin error " +
                        "(${e.class.simpleName}): ${e.message ?: 'no message'}",
                        e
                )
            }
            return false
        }
    }

    String readStoragePassword(AuthContext authContext, String storagePath){
        KeyStorageTree keystore = storageService.storageTreeWithContext(authContext)
        String password = null

        if(keystore.hasPassword(storagePath)){
            password = new String(keystore.readPassword(storagePath))
        }

        return password
    }

    /**
     * Load stored password default values for secure options with defaultStoragePath, and no value set.
     *
     * @param scheduledExecution job
     * @param secureOptsExposed exposed secure option values
     * @param secureOpts private secure option values
     * @param authContext auth context
     * @param jobLogWarning optional callback that receives a message for each option whose default value could not
     *                      be loaded from key storage and was not required to fail the execution, so that it can
     *                      be written to the job log
     */
    void loadSecureOptionStorageDefaults(
            ScheduledExecution scheduledExecution,
            Map secureOptsExposed,
            Map secureOpts,
            AuthContext authContext,
            boolean failIfMissingRequired=false,
            Map<String, String> args = null,
            Map<String, String> job = null,
            Map secureOptionNodeDeferred = null,
            Closure jobLogWarning = null
    )
    {
        def found = scheduledExecution.options?.findAll {
            it.secureInput && it.defaultStoragePath
        }?.findAll {
            it.secureExposed ?
                    !(secureOptsExposed?.containsKey(it.name)) :
                    !(secureOpts?.containsKey(it.name))
        }
        if (found) {
            //load secure option defaults from key storage
            def keystore = storageService.storageTreeWithContext(authContext)
            found?.each {
                def defStoragePath = it.defaultStoragePath
                def failMessage
                def exists=false
                try {
                    //search and replace ${option.
                    if (args && defStoragePath?.contains('${option.')) {
                        defStoragePath = DataContextUtils.replaceDataReferencesInString(defStoragePath, DataContextUtils.addContext("option", args, null)).trim()
                    }
                    if (job && defStoragePath?.contains('${job.')) {
                        defStoragePath = DataContextUtils.replaceDataReferencesInString(defStoragePath, DataContextUtils.addContext("job", job, null)).trim()
                    }
                    def password
                    def nodeDeferred = false
                    if (defStoragePath?.contains('${node.')) {
                        nodeDeferred = secureOptionNodeDeferred != null ? true : false
                        password = defStoragePath //to be resolved later
                        exists=true
                    }else {
                        try {
                            if(keystore.hasPassword(defStoragePath)){
                                password = keystore.readPassword(defStoragePath)
                                exists=true
                            }else{
                                failMessage = "path not found"
                            }
                        } catch (StorageException e) {
                            throw e
                        } catch (Exception e) {
                            // Storage plugins (e.g. CyberArk) may throw unchecked errors such as NPE
                            failMessage = "Key Storage plugin error (${e.class.simpleName}): ${e.message ?: 'no message'}"
                            log.error("Error reading key storage path ${defStoragePath} for option '${it.name}'", e)
                        }
                    }
                    if(exists){
                        if (it.secureExposed) {
                            secureOptsExposed[it.name] = new String(password)
                            if(nodeDeferred) {
                                secureOptionNodeDeferred[it.name] = password
                            }
                        } else {
                            secureOpts[it.name] = new String(password)
                            if(nodeDeferred) {
                                secureOptionNodeDeferred[it.name] = password
                            }
                        }
                    }
                } catch (StorageException e) {
                    failMessage = e.message
                }

                if(!exists){
                    if (it.required && failIfMissingRequired) {
                        throw new ExecutionServiceException(
                                "Required option '${it.name}' default value could not be loaded from key storage " +
                                        "path: ${defStoragePath}: ${failMessage}"
                        )
                    } else {
                        String warning = "Option '${it.name}' default value could not be loaded from key storage " +
                                "path: ${defStoragePath}: ${failMessage}"
                        log.warn(warning)
                        jobLogWarning?.call(warning)
                    }
                }
            }
        }
    }

    private LogLevel logLevelForString(String level){
        def deflevel = applicationContext?.getServletContext()?.getAttribute("LOGLEVEL_DEFAULT")
        return LogLevel.looseValueOf(level?:deflevel,LogLevel.NORMAL)
    }

    def static textLogLevels = ['ERR': 'ERROR']
    def static mappedLogLevels = ['ERROR', 'WARN', 'INFO', 'VERBOSE', 'DEBUG']
    /**
     * Map the log level to an integer used internally
     * @param level
     * @return
     */
    private int logLevelIntValue(String level){
        LogLevel loglevel = logLevelForString(level)
        List levels= LogLevel.values() as List
        return levels.indexOf(loglevel)
    }



    public static String EXECUTION_RUNNING = "running"
    public static String EXECUTION_SUCCEEDED = "succeeded"
    public static String EXECUTION_FAILED = "failed"
    public static String EXECUTION_ABORTED = "aborted"
    public static String EXECUTION_TIMEDOUT = "timedout"
    public static String EXECUTION_FAILED_WITH_RETRY = "failed-with-retry"
    public static String EXECUTION_STATE_OTHER = "other"
    public static String EXECUTION_SCHEDULED = "scheduled"
    public static String EXECUTION_MISSED = "missed"
    public static String EXECUTION_QUEUED = "queued"

    public static String ABORT_PENDING = "pending"
    public static String ABORT_ABORTED = "aborted"
    public static String ABORT_FAILED = "failed"

    public String getExecutionState(Execution e) {
        e.executionState
    }

    /**
     * Return an StepExecutionItem instance for the given workflow Execution, suitable for the ExecutionService layer
     */
    public StepExecutionContext createContext(ExecutionContext execMap, StepExecutionContext origContext,
                                              Map<String, String> jobcontext, String[] inputargs = null,
                                              Map extraParams = null, Map extraParamsExposed = null,
                                              String charsetEncoding = null,
                                              LoggingManager manager = null,
                                              Map secureOptionNodeDeferred = null,
            Boolean childNodes = null
    )
    {
        createContext(execMap,
                      origContext,
                      origContext.framework,
                      origContext.authContext,
                      origContext.user,
                      jobcontext,
                      origContext.executionListener,
                      origContext.workflowExecutionListener,
                      inputargs,
                      extraParams,
                      extraParamsExposed,
                      charsetEncoding,
                      manager,
                      secureOptionNodeDeferred,
                      childNodes
        )
    }
    /**
     * Return an StepExecutionItem instance for the given workflow Execution, suitable for the ExecutionService layer
     */
    public StepExecutionContext createContext(
            String executionUuid,
            UserAndRolesAuthContext authContext = null
    )
    {
        def execution = Execution.findByUuid(executionUuid)
        if(!authContext) {
            authContext = rundeckAuthContextProcessor.getAuthContextForUserAndRoles(execution.user,execution.userRoles)
        }
        def job = execution.jobUuid ? ScheduledExecution.findByUuid(execution.jobUuid) : null
        def jobcontext=exportContextForExecution(execution, grailsLinkGenerator)
        def secureOptionNodeDeferred = [:]
        def extraParamsExposed = [:]
        def extraParams = [:]
        if(job) {
            Map<String, String> args = OptionsParserUtil.parseOptsFromString(execution.argString)
            loadSecureOptionStorageDefaults(job, extraParamsExposed, extraParams, authContext, true,
                    args, jobcontext, secureOptionNodeDeferred)
        }
        String charsetEncoding=frameworkService.getDefaultInputCharsetForProject(execution.project)

        return createContext(execution,
                null,
                frameworkService.rundeckFramework,
                authContext,
                null,
                jobcontext,
                null,
                null,
                null,
                extraParams,
                extraParamsExposed,
                charsetEncoding,
                null,
                secureOptionNodeDeferred
        )
    }
    /**
     * Return an StepExecutionItem instance for the given workflow Execution, suitable for the ExecutionService layer
     */
    public StepExecutionContext createContext(
            ExecutionContext execMap,
            StepExecutionContext origContext,
            IFramework framework,
            UserAndRolesAuthContext authContext,
            String userName = null,
            Map<String, String> jobcontext,
            ExecutionListener listener,
            WorkflowExecutionListener wlistener,
            String[] inputargs = null,
            Map extraParams = null,
            Map extraParamsExposed = null,
            String charsetEncoding = null,
            LoggingManager manager = null,
            Map secureOptionNodeDeferred = null,
            Boolean useChildNodes = null
    )
    {
        if (!userName) {
            userName=execMap.user
        }

        def userProps = userDataProvider.getInfoFromUser(userName)
        if(userProps && userProps.email){
            jobcontext['user.email'] = userProps.email
        }
        //convert argString into Map<String,String>
        def String[] args = execMap.argString? OptsUtil.burst(execMap.argString):inputargs
        def Map<String, String> optsmap = execMap.argString ? FrameworkService.parseOptsFromString(execMap.argString)
                : null != args ? frameworkService.parseOptsFromArray(args) : [:]
        if(extraParamsExposed){
            optsmap.putAll(extraParamsExposed)
        }

        def Map<String,Map<String,String>> datacontext = new HashMap<String,Map<String,String>>()

        // Put globals in context.
        Map<String, String> globals = frameworkService.getProjectGlobals(origContext?.frameworkProject?:execMap.project);
        datacontext.put("globals", globals ? globals : new HashMap<>());

        //add delimiter to option variables
        if(null !=optsmap){

            //replaces options values by global ones.
            optsmap.putAll(DataContextUtils.replaceDataReferences(optsmap, datacontext))

            def se=null
            if(execMap  instanceof Execution && null!=execMap.scheduledExecution){
                se=execMap.scheduledExecution
            }else if(execMap instanceof ScheduledExecution){
                se=execMap
            }

            if( null!=se){
                se.options?.sort().each{option->
                    if(option.multivalued){
                        optsmap["${option.name}.delimiter"]=option.delimiter
                    }
                }
            }
        }

        datacontext.put("option",optsmap)
        if(extraParamsExposed){
            datacontext.put("secureOption",extraParamsExposed.clone())
        }
        if(secureOptionNodeDeferred) {
            datacontext.put("nodeDeferred", secureOptionNodeDeferred.clone())
        }
        datacontext.put("job",jobcontext?jobcontext:new HashMap<String,String>())


        NodesSelector nodeselector
        int threadCount=1
        boolean keepgoing=false

        if (execMap.doNodedispatch) {
            //set nodeset for the context if doNodedispatch parameter is true
            def filter = DataContextUtils.replaceDataReferencesInString(execMap.asFilter(), datacontext)
            def filterExclude = DataContextUtils.replaceDataReferencesInString(execMap.asExcludeFilter(),datacontext)
            NodeSet nodeset = filtersAsNodeSet([filter:filter,
                    filterExclude: filterExclude,
                    nodeExcludePrecedence:execMap.nodeExcludePrecedence,
                    nodeThreadcount: execMap.nodeThreadcount,
                    nodeKeepgoing: execMap.nodeKeepgoing
            ])
            nodeselector=nodeset
            // enhnacement to allow ${option.xyz} in tags and names
            if (nodeset != null) {
                threadCount=nodeset.threadCount
                keepgoing=nodeset.keepgoing
            }
        } else if(framework){
            //blank?
            nodeselector = SelectorUtils.singleNode(framework.frameworkNodeName)
        }else{
            nodeselector = null
        }

        def projNodeSet = origContext?.frameworkProject?:execMap.project
        if(useChildNodes){
            projNodeSet = execMap.project
        }
        def INodeSet nodeSet = rundeckAuthContextProcessor.filterAuthorizedNodes(
                projNodeSet,
                new HashSet<String>(Arrays.asList("read", "run")),
                frameworkService.filterNodeSet(nodeselector, projNodeSet),
                authContext)

        def Map<String, Map<String, String>> privatecontext = new HashMap<String, Map<String, String>>()
        if (null != extraParams) {
            privatecontext.put("option", extraParams)
        }

        def OrchestratorConfig orchestrator
        if(execMap.orchestrator){
            orchestrator = new OrchestratorConfig(execMap.orchestrator.type, execMap.orchestrator.configuration);
        }else{
            orchestrator = null;
        }
        
        def ExecutionReference executionReference = null
        if(execMap instanceof Execution) {
            executionReference = execMap.asReference()
        }

        // Get workflowData from execMap
        def wfData = null
        if(execMap instanceof Execution) {
            wfData = execMap.getWorkflowData()
        }

        //create execution context
        def builder = ExecutionContextImpl.builder((StepExecutionContext)origContext)
        builder.with {
            pluginControlService(PluginControlServiceImpl.forProject(framework, origContext?.frameworkProject?:execMap.project))
            frameworkProject(origContext?.frameworkProject?:execMap.project)
            storageTree(storageService.storageTreeWithContext(authContext))
            jobService(jobStateService.jobServiceWithAuthContext(authContext))
            nodeService(rundeckNodeService)
            user(userName)
            nodeSelector(nodeselector)
            nodes(nodeSet)
            loglevel(logLevelIntValue(execMap.loglevel))
            sharedDataContextClear()
            dataContext(datacontext)
            privateDataContext(privatecontext)
            executionListener(listener)
            workflowExecutionListener(wlistener)
            execution(executionReference)
            workflowData(wfData)
        }
        builder.charsetEncoding(charsetEncoding)
        builder.framework(framework)
        builder.authContext(authContext)
        builder.threadCount(threadCount)
        builder.keepgoing(keepgoing)
        builder.orchestrator(orchestrator)
        builder.with {
            nodeRankAttribute(execMap.nodeRankAttribute)
            nodeRankOrderAscending(null == execMap.nodeRankOrderAscending || execMap.nodeRankOrderAscending)
            loggingManager(manager)
        }
        if(origContext){
            //start a sub context
            builder.pushContextStep(1)
        }
        //Any WorkflowItemErrorHandlerContext marker on origContext is intentionally kept: it describes how
        //THIS job is being invoked by its caller (as an error handler), and execution lifecycle components
        //read it when the job starts. WorkflowExecutionServiceThread removes it after those callbacks, so it
        //does not leak into the job's own internal steps, which are not error handlers of anything.
        return builder.build()
    }

    @ToString(includeNames = true)
    static class AbortResult {
        String abortstate
        String jobstate
        String status
        String reason
    }

    /**
     * Abort execution if authorized
     * @param se job
     * @param e execution
     * @param user username
     * @param authContext auth context
     * @param killAsUser as username
     * @return AbortResult
     */
    // No transaction: it only authorizes, and abortExecutionDirect must not run inside one.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @CompileStatic
    def abortExecution(
            ScheduledExecution se,
            Execution e,
            String user,
            AuthContext authContext,
            String killAsUser = null,
            boolean forceIncomplete = false
    )
    {
        if (!rundeckAuthContextProcessor.authorizeProjectExecutionAll(authContext, e, [AuthConstants.ACTION_KILL])) {
            return new AbortResult(
                    abortstate: ABORT_FAILED,
                    jobstate: getExecutionState(e),
                    status: getExecutionState(e),
                    reason: "unauthorized"
            )
        } else if (killAsUser && !rundeckAuthContextProcessor.authorizeProjectExecutionAll(
                authContext,
                e,
                [AuthConstants.ACTION_KILLAS]
        )) {
            return new AbortResult(
                    abortstate: ABORT_FAILED,
                    jobstate: getExecutionState(e),
                    status: getExecutionState(e),
                    reason: "unauthorized"
            )
        }
        abortExecutionDirect(se, e, user, killAsUser, forceIncomplete)
    }
    /**
     * Abort execution if authorized
     * @param se job
     * @param e execution
     * @param user username
     * @param authContext auth context
     * @param killAsUser as username
     * @return AbortResult
     */
    // No transaction: it only authorizes, and abortExecutionDirect must not run inside one.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @CompileStatic
    def abortExecution(
        AuthorizingExecution execution,
        String killAsUser = null,
        boolean forceIncomplete = false
    ) throws UnauthorizedAccess, NotFound
    {
        Execution e = execution.access(RundeckAccess.Execution.APP_KILL)
        if(killAsUser){
            execution.authorize(RundeckAccess.Execution.APP_KILLAS)
        }
        abortExecutionDirect(e.scheduledExecution, e, execution.authContext.username, killAsUser, forceIncomplete)
    }

    /**
     * Abort execution without testing authorization
     * @param se job
     * @param e execution
     * @param user username
     * @param killAsUser as username
     * @return AbortResult
     * Runs without a transaction even when a caller has one: it can wait up to 30s for a cluster
     * peer to answer, and sleeps between retries, so no connection is held idle meanwhile. Each
     * retry of the abortedby update then gets a transaction of its own, which a retry after a
     * concurrency failure needs.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    def abortExecutionDirect(
            ScheduledExecution se,
            Execution e,
            String user,
            String killAsUser = null,
            boolean forceIncomplete = false
    )
    {
        publish(ExecutionConstants.ABORT_EVENT, new ExecutionAbortEventData(executionUuid: e.uuid))
        metricService.markMeter(this.class.name, 'executionAbortMeter')
        def eid = e.id
        def dateCompleted = e.dateCompleted
        e.discard()
        def ident = scheduledExecutionService.getJobIdent(se, e)
        def isadhocschedule = se && e.status == "scheduled"
        def userIdent = killAsUser?:user
        if (frameworkService.isClusterModeEnabled() && !forceIncomplete) {
            def serverUUID = frameworkService.serverUUID
            if (e.serverNodeUUID != serverUUID) {
                CompletableFuture<AbortResult> fresult = new CompletableFuture<>()
                sendAndReceive(
                        'cluster.abortExecution',
                        [
                                jobId      : se?.extid,
                                executionId: e.id,
                                project    : e.project,
                                user       : user,
                                killAsUser : killAsUser,
                                uuidSource : serverUUID,
                                uuidTarget : e.serverNodeUUID
                        ]
                ) { resp ->
                    //recieve reply from event
                    Map abortresult = [
                            abortstate: ABORT_FAILED,
                            jobstate  : getExecutionState(e),
                            status    : getExecutionState(e),
                            reason    : "Execution is running on a different cluster server: " + e.serverNodeUUID
                    ]
                    if (resp && resp instanceof Map) {
                        fresult.complete(new AbortResult(abortresult + resp))
                    } else {
                        fresult.complete(new AbortResult(abortresult))
                    }
                }
                AbortResult result = fresult.get(30, TimeUnit.SECONDS)
                if(result) return result
            }
        }
        def result = new AbortResult()
        def cleanupStatus = configurationService.getString(
                'executionService.startup.cleanupStatus',
                'incomplete'
        )
        def quartzJobInstanceId = scheduledExecutionService.findExecutingQuartzJob(se, e)
        if (quartzJobInstanceId) {
            boolean success = false
            int repeat = 3;
            //set abortedBy on the execution
            while (!success && repeat > 0) {
                try {
                    Execution.withTransaction {
                        Execution e2 = Execution.get(eid)
                        if (!e2.abortedby) {
                            e2.abortedby = userIdent
                            e2.save(flush: true)
                        }
                    }
                    success = true
                } catch (org.springframework.dao.ConcurrencyFailureException ex) {
                    log.error("Could not abort ${eid}, the execution was modified")
                } catch (StaleObjectStateException ex) {
                    log.error("Could not abort ${eid}, the execution was modified")
                }
                if (!success){
                    Thread.sleep(200)
                    repeat--
                }
            }
            result.abortstate = success ? ABORT_PENDING : ABORT_FAILED
            result.reason = success ? null : 'Unable to modify the execution'
            if (success) {
                def didCancel = scheduledExecutionService.interruptJob(
                        quartzJobInstanceId,
                        ident.jobname,
                        ident.groupname,
                        isadhocschedule
                )
                result.abortstate = didCancel ? ABORT_PENDING : ABORT_FAILED
                result.reason = didCancel ? null : 'Unable to interrupt the running job'
            }
            result.jobstate = EXECUTION_RUNNING
        } else if (null == dateCompleted) {
            scheduledExecutionService.interruptJob(null, ident.jobname, ident.groupname, isadhocschedule)
            saveExecutionState(
                se ? se.uuid : null,
                eid,
                    [
                        status       : forceIncomplete ? cleanupStatus : String.valueOf(false),
                        dateCompleted: new Date(),
                        cancelled    : !forceIncomplete,
                        abortedby    : userIdent
                    ],
                    null,
                    null
                )
            result.abortstate = ABORT_ABORTED
            result.jobstate = EXECUTION_ABORTED
            if(forceIncomplete){
                result.reason = 'Marked as ' + cleanupStatus
            }
        } else {
            result.jobstate = getExecutionState(e)
            result.status = 'previously ' + result.jobstate
            result.abortstate = ABORT_FAILED
            result.reason = 'Job is not running'
        }
        if (result.abortstate == ABORT_FAILED && forceIncomplete) {
            Execution.withTransaction {
                cleanupExecution(e, cleanupStatus)
            }
            result.abortstate = ABORT_ABORTED
            result.jobstate = EXECUTION_ABORTED
            result.reason = 'Marked as ' + cleanupStatus
        }
        result
    }

    /**
     * Delete an execution and associated log files, return a map of results
     * @param e execution
     * @param user
     * @param authContext
     * @return [success:true/false, failures:[ [success:false, message: String, id: id],... ], successTotal:Integer]
     */
    Map deleteBulkExecutionIds(
            Collection ids,
            AuthContext authContext,
            String username,
            boolean skipAuthorization = false
    ) {
        def failures=[]
        def failed=false
        def count=0;
        for (Object id : ids) {
            def exec = Execution.get(id)
            def result
            if (!exec) {
                result = [success: false, message: 'Execution Not found: ' + id, id: id]
            } else {
                result = skipAuthorization ?
                    deleteExecutionAuthorized(exec, username) :
                    deleteExecution(exec, authContext, username)
                result.id = id
            }
            if(!result.success){
                failed=true
                failures<<result
            }else{
                count++;
            }
        }
        return [success:!failed, failures:failures, successTotal:count]
    }

    /**
     * Delete an execution and associated log files
     * @param e execution
     * @param user
     * @param authContext
     * @return
     */
    Map deleteExecution(Execution e, AuthContext authContext, String username) {
        if (!rundeckAuthContextProcessor.authorizeApplicationResourceAny(
            authContext,
            rundeckAuthContextProcessor.authResourceForProject(e.project),
            [AuthConstants.ACTION_DELETE_EXECUTION, AuthConstants.ACTION_ADMIN, AuthConstants.ACTION_APP_ADMIN]
        )) {
            return [success: false, error: 'unauthorized', message: "Unauthorized: Delete execution in project ${e.project}"]
        }
        return deleteExecutionAuthorized(e, username)
    }

    /**
     * Delete an execution and associated log files
     * @param e execution
     * @param user
     * @param authContext
     * @return
     */
    @CompileStatic
    Map deleteExecution(AuthorizingProject authorizingProject, AuthorizingExecution authorizingExecution) throws UnauthorizedAccess, NotFound{
        authorizingProject.authorize(RundeckAccess.Project.APP_DELETE_EXECUTION)
        Execution e = authorizingExecution.resource
        return deleteExecutionAuthorized(e, authorizingProject.authContext.username)
    }

    /**
     * Delete an execution and associated log files
     * @param e execution
     * @param user
     * @param authContext
     * @return
     */
    private Map deleteExecutionAuthorized(Execution e, String username) {
        Map result
        try {
            if (e.dateCompleted == null && e.dateStarted != null) {
                return [error: 'running', message: "Failed to delete execution {{Execution ${e.id}}}: The execution is currently running", success: false]
            }
            referencedExecutionDataProvider.deleteByExecutionId(e.id)
            //delete all reports
            reportService.deleteByExecution(e)

            List<File> files = []
            List<Closure<Map>> remoteFileRemovals = []
            def execs = []

            def executionFiles = logFileStorageService.getExecutionFiles(e, [], false)

            //aggregate all files to delete
            execs << e
            executionFiles.each { ftype, executionFile ->
                remoteFileRemovals << logFileStorageService.prepareRemoteLogFileRemoval(e, ftype)
                def localFile = logFileStorageService.getFileForExecutionFiletype(e, ftype, false, false)
                if (null != localFile && localFile.exists()) {
                    files << localFile
                }

                def partialFile = logFileStorageService.getFileForExecutionFiletype(e, ftype, false, true)
                if (null != partialFile && partialFile.exists()) {
                    files << partialFile
                }

            }
            //delete all job file records
            fileUploadService.deleteRecordsForExecution(e)

            log.debug("${files.size()} files from execution will be deleted")
            logExecutionLog4j(e, "delete", username)
            //delete execution
            //find an execution that this is a retry for
            Execution.findAllByRetryExecution(e).each{e2->
                e2.retryExecution=null
            }
            LogFileStorageRequest.findByExecution(e)?.delete(flush: true)
            e.delete()
            deleteExecutionFilesAfterCommit(e, remoteFileRemovals, files)
            result = [success: true]
        } catch (Exception ex) {
            log.error("Failed to delete execution ${e.id}", ex)
            result = [error:'failure',message: "Failed to delete execution {{Execution ${e.id}}}: ${ex.message}", success: false]
        }
        return result
    }

    private void deleteExecutionFilesAfterCommit(
            Execution execution,
            Collection<Closure<Map>> remoteFileRemovals,
            Collection<File> files
    ) {
        def cleanup = {
            remoteFileRemovals.each { Closure<Map> removeRemoteFile ->
                try {
                    def resultDeleteRemote = removeRemoteFile.call()
                    if (!resultDeleteRemote.started) {
                        log.debug(resultDeleteRemote.error)
                    }
                } catch (Throwable t) {
                    log.warn("Failed to delete a remote log file for execution ${execution.id}: ${t.message}", t)
                }
            }
            int deletedFiles = 0
            files.each { File file ->
                if (!FileUtils.deleteQuietly(file)) {
                    log.warn("Failed to delete file while deleting execution ${execution.id}: ${file.absolutePath}")
                } else {
                    deletedFiles++
                }
            }
            log.debug("${deletedFiles} files removed")
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                void afterCommit() {
                    cleanup.call()
                }
            })
        } else {
            cleanup.call()
        }
    }

    /**
     * Return a NodeSet using the filters in the execution context
     */
    public static NodeSet filtersAsNodeSet(BaseNodeFilters econtext) {
        final NodeSet nodeset = new NodeSet();
        nodeset.createExclude(BaseNodeFilters.asExcludeMap(econtext)).setDominant(econtext.nodeExcludePrecedence ? true : false);
        nodeset.createInclude(BaseNodeFilters.asIncludeMap(econtext)).setDominant(!econtext.nodeExcludePrecedence ? true : false);
        nodeset.setExcludeFilter(BaseNodeFilters.asExcludeFilterNodeSet(econtext))
        return nodeset
    }

    /**
     * Return a NodeSet using the filters in the execution context
     */
    public static NodeSet filtersExcludeAsNodeSet(BaseNodeFilters econtext) {
        final NodeSet nodeset = new NodeSet();
        nodeset.createExclude(BaseNodeFilters.asExcludeUnselectedMap(econtext)).setDominant(econtext.nodeExcludePrecedence ? true : false);
        nodeset.createInclude(BaseNodeFilters.asIncludeUnselectedMap(econtext)).setDominant(!econtext.nodeExcludePrecedence ? true : false);
        return nodeset
    }
    /**
     * Return a NodeSet using the filters in the execution context and expanding variables by using the supplied
     * datacontext
     * @param econtext execution context
     * @param datacontext data values
     * @return nodeset
     */
    public static NodeSet filtersAsNodeSet(ExecutionContext econtext, Map<String,Map<String,String>> datacontext) {
        final NodeSet nodeset = new NodeSet();
        nodeset.createExclude(
                DataContextUtils.replaceDataReferences(BaseNodeFilters.asExcludeMap(econtext),datacontext)
        ).setDominant(econtext.nodeExcludePrecedence ? true : false);
        nodeset.createInclude(
                DataContextUtils.replaceDataReferences(BaseNodeFilters.asIncludeMap(econtext),datacontext)
        ).setDominant(!econtext.nodeExcludePrecedence ? true : false);
        nodeset.setExcludeFilter(BaseNodeFilters.asExcludeFilterNodeSet([
                filterExclude       : DataContextUtils.replaceDataReferencesInString(econtext.filterExclude, datacontext),
                excludeFilterUncheck: econtext.excludeFilterUncheck
        ]))
        nodeset.setKeepgoing(econtext.nodeKeepgoing ? true : false)
        nodeset.setThreadCount(econtext.nodeThreadcount ? econtext.nodeThreadcount : 1)
        return nodeset
    }
    /**
     * Return a NodeSet using the filters in the execution context
     */
    public static NodeSet filtersAsNodeSet(ExecutionContext econtext) {
        final NodeSet nodeset = new NodeSet();
        nodeset.createExclude(BaseNodeFilters.asExcludeMap(econtext)).setDominant(econtext.nodeExcludePrecedence ? true : false);
        nodeset.createInclude(BaseNodeFilters.asIncludeMap(econtext)).setDominant(!econtext.nodeExcludePrecedence ? true : false);
        nodeset.setExcludeFilter(BaseNodeFilters.asExcludeFilterNodeSet(econtext))
        nodeset.setKeepgoing(econtext.nodeKeepgoing?true:false)
        nodeset.setThreadCount(econtext.nodeThreadcount?econtext.nodeThreadcount:1)
        return nodeset
    }

    /**
     * Return a NodeSet using the filters in the execution context
     */
    public static NodeSet filtersAsNodeSet(Map econtext) {
        final NodeSet nodeset = new NodeSet();
        nodeset.createExclude(BaseNodeFilters.asExcludeMap(econtext)).setDominant(econtext.nodeExcludePrecedence?true:false);
        nodeset.createInclude(BaseNodeFilters.asIncludeMap(econtext)).setDominant(!econtext.nodeExcludePrecedence?true:false);
        nodeset.setExcludeFilter(BaseNodeFilters.asExcludeFilterNodeSet(econtext))
        nodeset.setKeepgoing(econtext.nodeKeepgoing?true:false)
        nodeset.setThreadCount(econtext.nodeThreadcount?econtext.nodeThreadcount:1)
        return nodeset
    }


   def Execution createExecution(Map params) {
        def Execution execution
        if (params.project && params.workflow) {
            execution = new Execution(project:params.project,
                                      user:params.user, loglevel:params.loglevel,
                                      doNodedispatch:params.doNodedispatch?"true" == params.doNodedispatch.toString():false,
                                      filter: params.filter,
                                      filterExclude: params.filterExclude,
                                      nodeExcludePrecedence:params.nodeExcludePrecedence,
                                      nodeThreadcount:params.nodeThreadcount,
                                      nodeKeepgoing:params.nodeKeepgoing,
                                      orchestrator:params.orchestrator,
                                      nodeRankOrderAscending:params.nodeRankOrderAscending,
                                      nodeRankAttribute:params.nodeRankAttribute,
                                      workflowData:params.workflow,
                                      argString:params.argString,
                                      executionType: params.executionType ?: ExecutionTypes.SCHEDULED,
                                      timeout:params.timeout?:null,
                                      retryAttempt:params.retryAttempt?:0,
                                      retryOriginalId:params.retryOriginalId?:null,
                                      retryPrevId:params.retryPrevId?:null,
                                      retry:params.retry?:null,
                                      retryDelay: params.retryDelay?:null,
                                      serverNodeUUID: frameworkService.getServerUUID(),
                                      excludeFilterUncheck: params.excludeFilterUncheck?"true" == params.excludeFilterUncheck.toString():false,
                                      extraMetadataMap: params.extraMetadataMap?:null,
                                      note: params.note?:null
            )

            execution.userRoles = params.userRoles


            //parse options
            if(!execution.loglevel){
                execution.loglevel=defaultLogLevel
            }

        } else {
            throw new IllegalArgumentException("insufficient params to create a new Execution instance: " + params)
        }
        return execution
    }
    /**
     * Expand date format strings in the string, in the form
     * ${DATE:FORMAT} or ${DATE[+-]#:FORMAT}
     * @param input
     * @return string with dates expanded, or original
     */
    def expandDateStrings(String input, Date dateStarted){
        if(input =~ /\$\{DATE((?:[-+]\d+)?:.*?)\}/) {
            def newstr = input

            try {
                newstr = input.replaceAll(/\$\{DATE((?:[-+]\d+)?:.*?)\}/) { all, tstamp ->
                    final firstColon = tstamp.indexOf(":")
                    if (firstColon == -1) {
                        return all
                    }
                    final operator = tstamp.substring(0, firstColon)
                    final rest = tstamp.substring(firstColon + 1)

                    // Try to extract optional TIMEZONE from the last colon-segment
                    String fdate = rest
                    TimeZone tz = null
                    final lastColon = rest.lastIndexOf(":")
                    if (lastColon >= 0) {
                        try {
                            tz = TimeZone.getTimeZone(ZoneId.of(rest.substring(lastColon + 1)))
                            fdate = rest.substring(0, lastColon)
                        } catch (DateTimeException ignored) {
                            // last segment is part of FORMAT, not a timezone — use whole rest
                        }
                    }

                    def formatter = new SimpleDateFormat(fdate)
                    if (tz != null) {
                        formatter.setTimeZone(tz)
                    }
                    if (operator == '') {
                        formatter.format(dateStarted)
                    } else {
                        final number = operator as int
                        final newDate = dateStarted + number
                        formatter.format(newDate)
                    }
                }

            } catch (IllegalArgumentException e) {
                log.warn("expandDateStrings: ${e.getMessage()}", e)
            } catch (NumberFormatException e) {
                log.warn("expandDateStrings: ${e.getMessage()}", e)
            } catch (DateTimeException e) {
                log.warn("expandDateStrings: ${e.getMessage()}", e)
            }


            return newstr
        }
        return input
    }
    /**
     * creates an execution with the parameters, and evaluates dynamic buildstamp
     */
    def Execution createExecutionAndPrep(ScheduledExecution scheduledExecution, AuthContext authContext, Map params) throws ExecutionServiceException{
        def props =[:]
        props.putAll(params)

        //Callers that build this map themselves (e.g. the Ad Hoc Step plugin) can type the
        //execution. Callers passing a bound request params map must set it explicitly rather
        //than rely on this default, so a request parameter can't choose the type.
        props.executionType = params.executionType ?: ExecutionTypes.SCHEDULED

        Execution execution = createExecution(scheduledExecution, authContext, props.user, props)
        execution.dateStarted = new Date()

        def newstr = expandDateStrings(execution.argString, execution.dateStarted)
        if(newstr!=execution.argString){
            execution.argString=newstr
        }

        // Abandon the transient ScheduledExecution entity instance.
        execution.scheduledExecution = null
        execution.jobUuid = null

        if(!execution.save(flush:true)){
            execution.errors.allErrors.each { log.warn(it.defaultMessage) }
            log.error("unable to save execution")
            throw new ExecutionServiceException("unable to save execution")
        }
        return execution
    }

    /**
     * Run a job,
     * @param scheduledExecution
     * @param framework
     * @param authContext
     * @param subject
     * @param user
     * @param input, map of input overrides, allowed keys: nodeIncludeName: Collection/String, loglevel: String, argString: String, optparams: Map,   option.*: String, option: Map, _replaceNodeFilters:true/false, filter: String
     * @return
     */
    public Map executeJob(ScheduledExecution scheduledExecution, UserAndRolesAuthContext authContext, String user, Map input) {
        def secureOpts = selectSecureOptionInput(scheduledExecution, input)
        def secureOptsExposed = selectSecureOptionInput(scheduledExecution, input, true)
        return retryExecuteJob(scheduledExecution, authContext, user, input, secureOpts, secureOptsExposed, 0,-1, -1)
    }
    /**
     * retry a job execution
     * @param scheduledExecution
     * @param authContext
     * @param subject
     * @param user
     * @param input , map of input overrides, allowed keys: loglevel: String, argString: String,  option: Map, node
     * (Include|Exclude).*: String, _replaceNodeFilters:true/false, filter: String
     * @param secureOpts
     * @param secureOptsExposed
     * @param attempt
     * @return
     */
    public Map retryExecuteJob(ScheduledExecution scheduledExecution, UserAndRolesAuthContext authContext,
                               String user, Map input, Map secureOpts=[:], Map secureOptsExposed = [:], int attempt,
                               long prevId, long originalId) {
        if (!rundeckAuthContextProcessor.authorizeProjectJobAll(authContext, scheduledExecution, [AuthConstants.ACTION_RUN],
                scheduledExecution.project)) {
            return [success: false, error: 'unauthorized', message: "Unauthorized: Execute Job ${scheduledExecution.extid}"]
        }

        if(!scheduledExecutionService.isProjectExecutionEnabled(scheduledExecution.project)){
            return [success:false,failed:true,error:'disabled',message:lookupMessage('project.execution.disabled',null)]
        }

        if (!scheduledExecution.hasExecutionEnabled()) {
            return [success:false,failed:true,error:'disabled',message:lookupMessage('scheduleExecution.execution.disabled',null)]
        }

        input.retryAttempt = attempt
        if(originalId>0){
            input.retryOriginalId = originalId
        }
        if(prevId>0){
            input.retryPrevId = prevId
        }
        def Execution e = null
        boolean success = false
        try {

            Map allowedOptions = input.subMap(
                    ['loglevel', 'argString', 'option', '_replaceNodeFilters', 'filter', 'executionType',
                     'retryAttempt', 'nodeoverride', 'nodefilter','retryOriginalId','retryPrevId','meta']
            ).findAll { it.value != null }
            allowedOptions.putAll(input.findAll { it.key.startsWith('option.') || it.key.startsWith('nodeInclude') || it.key.startsWith('nodeExclude') }.findAll { it.value != null })
            e = createExecution(scheduledExecution, authContext, user, allowedOptions, attempt > 0, prevId, secureOpts, secureOptsExposed)

            if(e?.extraMetadataMap?.get(JobPreExecutionEvent.getName()) != null) {
                throw new ExecutionServiceException(e.extraMetadataMap.get(JobPreExecutionEvent.getName()))
            }

            def timeout = 0
            def eid = scheduledExecutionService.scheduleTempJob(
                    scheduledExecution,
                    user,
                    authContext,
                    e,
                    secureOpts,
                    secureOptsExposed,
                    e.retryAttempt
            )
            success = true
            return [success: true, executionId: eid, name: scheduledExecution.jobName, execution: e]
        } catch (ExecutionServiceValidationException exc) {
            return [success: false, error: 'invalid', message: exc.getMessage(), options: exc.getOptions(), errors: exc.getErrors()]
        } catch (ExecutionServiceException exc) {
            def msg = exc.getMessage()
            log.error("Unable to create execution",exc)
            return [success: false, error: exc.code ?: 'failed', message: msg, options: input.option]
        } finally {
            if (!success && e) {
                e.delete()
            }
        }
    }

    /**
     * @return true when a scheduled trigger must re-check ACTION_RUN before it creates an
     * execution. Exposed separately from {@link #validateExecution} so the Quartz path can
     * decline a job with no saved user before it tries to build an auth context for one,
     * which would throw rather than skip.
     */
    @CompileStatic
    boolean isScheduledRunAuthorizationEnforced() {
        return featureService.featurePresent(Features.SCHEDULED_RUN_AUTHORIZATION)
    }

    /**
     * Check whether the given authContext is authorized to run (ACTION_RUN) the given job.
     * Used by the Quartz scheduled-trigger path (ExecutionJob), which builds its authContext
     * from the job's stored user/roles rather than an interactively-authenticated caller.
     * Gated by {@link Features#SCHEDULED_RUN_AUTHORIZATION} ({@code feature.scheduledRunAuthorization.enabled}).
     */
    @CompileStatic
    public boolean validateExecution(ScheduledExecution se, UserAndRolesAuthContext authContext) {
        if (!isScheduledRunAuthorizationEnforced()) {
            return true
        }
        return rundeckAuthContextProcessor.authorizeProjectJobAll(authContext, se, [AuthConstants.ACTION_RUN], se.project)
    }

    /**
     * Run a job at a later time.
     *
     * The runAtTime parameter must be specified as an ISO 8601 compliant timestamp.
     *
     * @param scheduledExecution
     * @param framework
     * @param authContext
     * @param subject
     * @param user
     * @param input, map of input overrides, allowed keys: nodeIncludeName: Collection/String, loglevel: String, argString: String, optparams: Map,   option.*: String, option: Map, _replaceNodeFilters:true/false, filter: String, runAtTime: String
     * @return
     */
    public Map scheduleAdHocJob(ScheduledExecution scheduledExecution, UserAndRolesAuthContext authContext, String user, Map input) {
        def secureOpts = selectSecureOptionInput(scheduledExecution, input)
        def secureOptsExposed = selectSecureOptionInput(scheduledExecution, input, true)

        if (!rundeckAuthContextProcessor.authorizeProjectJobAll(authContext, scheduledExecution, [AuthConstants.ACTION_RUN],
                scheduledExecution.project)) {
            return [success: false, error: 'unauthorized', message: "Unauthorized: Execute Job ${scheduledExecution.extid}"]
        }

        if (!getExecutionsAreActive()) {
            return [success: false, failed: true, error: 'disabled',
                    message: lookupMessage('disabled.execution.run', null)]
        }

        if (!scheduledExecution.hasExecutionEnabled()) {
            return [success: false, failed: true, error: 'disabled',
                    message: lookupMessage('scheduleExecution.execution.disabled', null)]
        }

        try {

            Map allowedOptions = input.subMap(['loglevel', 'argString', 'option', '_replaceNodeFilters', 'filter',
                                               'nodeoverride', 'nodefilter',
                                               'executionType',
                                               'meta',
                                               'retryAttempt']).findAll { it.value != null }
            allowedOptions.putAll(input.findAll {
                        it.key.startsWith('option.') || it.key.startsWith('nodeInclude') ||
                        it.key.startsWith('nodeExclude')
                }.findAll { it.value != null })

            if (!input.runAtTime) {
                return [success: false, failed: true, error: 'failed',
                        message: 'A date and time is required to schedule a job',
                        options: input.option]
            }

            // Try and parse schedule time

            Date startTime = parseRunAtTime(input.runAtTime)
            if (null == startTime) {
                return [success: false, failed: true, error: 'failed',
                        message: 'Invalid date/time format, only ISO 8601 is supported',
                        options: input.option]
            }


            if (startTime.before(new Date())) {
                return [success: false, failed: true, error: 'failed',
                        message: 'A job cannot be scheduled for a time in the past',
                        options: input.option]
            }
            if(!allowedOptions['executionType']){
                allowedOptions['executionType'] = 'user-scheduled'
            }

            Execution e = createExecution(scheduledExecution, authContext, user, allowedOptions, false, -1, secureOpts, secureOptsExposed)

            if(e?.extraMetadataMap?.get(JobPreExecutionEvent.getName()) != null) {
                throw new ExecutionServiceException(e.extraMetadataMap.get(JobPreExecutionEvent.getName()))
            }

            // Update execution
            e.dateStarted       = startTime
            e.status            = "scheduled"
            e.save()

            def nextRun = scheduledExecutionService.scheduleAdHocJob(
                    scheduledExecution,
                    user,
                    authContext,
                    e,
                    secureOpts,
                    secureOptsExposed,
                    startTime,
                    true
            )
            if (nextRun != null) {
                return [success: true, id: e.id, executionId: e.id,
                        name: scheduledExecution.jobName, execution: e,
                        nextRun: nextRun, message: 'scheduled successfully']
            } else {
                return [success: false, error: 'failed', message: 'unable to schedule job', options: input.option]
            }
        } catch (IllegalArgumentException iae) {
            return [success: false, error: 'invalid', message: 'cannot schedule job in the past', options: input.option]
        } catch (ExecutionServiceValidationException exc) {
            return [success: false, error: 'invalid', message: exc.getMessage(), options: exc.getOptions(), errors: exc.getErrors()]
        } catch (ExecutionServiceException exc) {
            def msg = exc.getMessage()
            log.error("Unable to create execution",exc)
            return [success: false, error: exc.code ?: 'failed', message: msg, options: input.option]
        }
    }

    /**
     * Parse the Date from the time input
     * @param runAtTime
     * @return valid Date, or null if it cannot be parsed
     */
    def Date parseRunAtTime(String runAtTime) {
        try {
            return ISO_8601_DATE_FORMAT_XXX.get().parse(runAtTime)
        } catch (ParseException e1) {

        }
        try {
            return ISO_8601_DATE_FORMAT_WITH_MS_XXX.get().parse(runAtTime)
        } catch (ParseException e1) {

        }
        try {
            return ISO_8601_DATE_FORMAT.get().parse(runAtTime)
        } catch (ParseException e1) {

        }
        try {
            return ISO_8601_DATE_FORMAT_WITH_MS.get().parse(runAtTime)
        } catch (ParseException e1) {

        }
        null
    }
    /**
     * Create execution
     * @param se job
     * @param authContext auth context
     * @param runAsUser owner of execution
     * @param input , map of input overrides, allowed keys: loglevel: String, option.*:String, argString: String, node(Include|Exclude).*: String, _replaceNodeFilters:true/false, filter: String, retryAttempt: Integer
     * @param securedOpts
     * @param secureExposedOpts
     * @return execution
     */
    Execution int_createExecution(
            ScheduledExecution se,
            UserAndRolesAuthContext authContext,
            String runAsUser,
            Map input,
            Map securedOpts,
            Map secureExposedOpts
    ) {
        Map props = [:]

        // For adhoc command the ScheduledExecution instance is created as transient that has no a corresponding entity in database.
        se = ScheduledExecution.get(se.id) ?: se
        def propset=[
                'project',
                'user',
                'loglevel',
                'doNodedispatch',
                'filter',
                'filterExclude',
                'nodeExcludePrecedence',
                'nodeThreadcount',
                'nodeThreadcountDynamic',
                'nodeKeepgoing',
                'nodeRankOrderAscending',
                'nodeRankAttribute',
                'workflow',
                'argString',
                'timeout',
                'retry',
                'retryDelay',
                'excludeFilterUncheck'
        ]
        propset.each{k->
            props.put(k,se[k])
        }
        if(se.orchestrator) {
            props["orchestrator"] = new Orchestrator(se.orchestrator.toMap())
        }
        props.user = authContext.username
        def roles = authContext.roles
        if (roles) {
            props.userRoles = (roles as List)
        }
        if (runAsUser) {
            props.user = runAsUser
        }
        if (input && 'true' == input['_replaceNodeFilters']) {
            if('filter' == input.nodeoverride){
                input.filter = input.nodefilter
                input.doNodedispatch = true
            }else{
                //remove all existing node filters to replace with input filters
                props = props.findAll {!(it.key =~ /^(filter|node(Include|Exclude).*)$/)}

                def filterprops = input.findAll { it.key =~ /^(filter|node(Include|Exclude).*)$/ }
                def nset = filtersAsNodeSet(filterprops)
                input.filter = NodeSet.generateFilter(nset)
                input.filterExclude=""
                input.doNodedispatch=true
            }
        }
        if (input) {
            props.putAll(input.subMap(['argString','filter','filterExclude','loglevel','retryAttempt','doNodedispatch','retryPrevId','retryOriginalId','note']).findAll{it.value!=null})
            props.putAll(input.findAll{it.key.startsWith('option.') && it.value!=null})
        }

        if (input && input['executionType']) {
            props.executionType = input['executionType']
        } else {
            throw new ExecutionServiceException("executionType is required")
        }
        if(input['meta'] instanceof Map){
            props.extraMetadataMap = input['meta']
        }
 
        // Parse base received options for processing and validation.
        HashMap baseOptParams = parseJobOptionInput(props, se, authContext)

        /* 
        Process job lifecycle before execution event 
        */

        def beforeExecutionResult = checkBeforeJobExecution(se, baseOptParams, props, authContext)

        // Process metadata updates
        if (beforeExecutionResult?.isUseNewMetadata()) {
            props.extraMetadataMap = beforeExecutionResult.newExecutionMetadata
        }

        // Process option values updates
        Map optparams = baseOptParams
        if (beforeExecutionResult?.isUseNewValues()) {
            optparams = beforeExecutionResult.optionsValues
            checkSecuredOptions(beforeExecutionResult.optionsValues, securedOpts, secureExposedOpts)
        }

        /* End job lifecycle processing */

        // Final option values validation
        validateOptionValues(se, optparams, authContext)

        optparams = removeSecureOptionEntries(se, optparams)

        props.argString = generateJobArgline(se, optparams)
        if (props.retry?.contains('${')) {
            //replace data references
            if (optparams) {
                props.retry = DataContextUtils.replaceDataReferencesInString(props.retry, DataContextUtils.addContext("option", optparams, null)).trim()
            }
        }
        if(props.retry){
            //validate retry is a valid integer
            try{
                Integer.parseInt(props.retry)
            }catch(NumberFormatException e){
                throw new ExecutionServiceException("Unable to create execution: the value for 'retry' was not a valid integer: "+e.message,e)
            }
        }
        if (props.timeout?.contains('${')) {
            //replace data references
            if (optparams) {
                props.timeout = DataContextUtils.replaceDataReferencesInString(props.timeout, DataContextUtils.addContext("option", optparams, null))
            }
        }
        if (props.retryDelay?.contains('${')) {
            //replace data references
            if (optparams) {
                props.retryDelay = DataContextUtils.replaceDataReferences(props.retryDelay, DataContextUtils.addContext("option", optparams, null))
            }
        }
        if (props.nodeThreadcountDynamic?.contains('${')) {
            //replace data references
            if (optparams) {
                props.nodeThreadcount = DataContextUtils.replaceDataReferencesInString(props.nodeThreadcountDynamic, DataContextUtils.addContext("option", optparams, null))

                if(!props.nodeThreadcount.isInteger()){
                    props.nodeThreadcount = 1
                }
            }
        }

        // Clone workflow from job definition using new JSON storage approach
        def workflowData = se.getWorkflowData()
        if(workflowData){
            props.workflow = workflowData
        }

        Execution execution = createExecution(props)
        execution.setWorkflowData(workflowData)
        execution.dateStarted = new Date()

        def newstr = expandDateStrings(execution.argString, execution.dateStarted)

        if(newstr!=execution.argString){
            execution.argString=newstr
        }

        execution.scheduledExecution=se
        execution.jobUuid=se.uuid

        // If there is a preExecutionCheckError, put that error into the execution's extraMetadataMap.
        if(!beforeExecutionResult?.isSuccessful() && beforeExecutionResult?.isTriggeredByJobEvent(JobPreExecutionEvent)) {
            Map<String, String> extraMeta = execution.getExtraMetadataMap()
            if(!extraMeta) extraMeta = new HashMap<>()
            extraMeta.put(JobPreExecutionEvent.getName(), beforeExecutionResult.getErrorMessage())
            execution.setExtraMetadataMap(extraMeta)
        }

        Workflow workflow = execution.workflow

        if (workflow && !workflow.save(flush:true)) {
            execution.workflow.errors.allErrors.each { log.error(it.toString()) }
            log.error("unable to save execution workflow")
            throw new ExecutionServiceException("unable to create execution workflow")
        }

        if (!execution.save(flush:true)) {
            execution.errors.allErrors.each { log.warn(it.toString()) }
            def msg=execution.errors.allErrors.collect { ObjectError err-> lookupMessage(err.codes,err.arguments?.toList(),err.defaultMessage) }.join(", ")
            log.error("unable to create execution: " + msg)
            throw new ExecutionServiceException("unable to create execution: "+msg)
        }

        return execution
    }

    void ensureExecutionOutputFilePath(String executionUuid) {
        def execution = Execution.findByUuid(executionUuid)
        execution.outputfilepath = logFileStorageService.getFileForExecutionFiletype(execution, "rdlog", false, false)
        execution.save()
    }

    Execution createExecution(
            String jobUuid,
            UserAndRolesAuthContext authContext,
            String runAsUser,
            Map input = [:],
            boolean retry=false,
            long prevId=-1,
            Map securedOpts = [:],
            Map secureExposedOpts = [:]
    )
            throws ExecutionServiceException
    {
        return createExecution(ScheduledExecution.findByUuid(jobUuid), authContext, runAsUser, input, retry, prevId, securedOpts, secureExposedOpts)
    }


    /**
     * Create an execution
     * @param se
     * @param user
     * @param input, map of input overrides, allowed keys: loglevel: String, argString: String, node(Include|Exclude)
     * .*: String, _replaceNodeFilters:true/false, filter: String, retryAttempt: Integer
     * @param securedOpts
     * @param secureExposedOpts
     * @return
     * @throws ExecutionServiceException
     */
    @Publisher
    Execution createExecution(
            ScheduledExecution se,
            UserAndRolesAuthContext authContext,
            String runAsUser,
            Map input = [:],
            boolean retry=false,
            long prevId=-1,
            Map securedOpts = [:],
            Map secureExposedOpts = [:]
    )
            throws ExecutionServiceException
    {

        JobValidationReference jobReference = ExecutionValidatorService.buildJobReference(se)

        // Prevent any execution if project is disabled
        if(frameworkService.isFrameworkProjectDisabled(se.project)) {
            throw new ExecutionServiceException(lookupMessage("project.disabled",[se.project]))
        }
        
        // Validate max executions.
        if(!executionValidatorService.canRunMoreExecutions(jobReference, retry, prevId)) {
            throw new ExecutionServiceException('Job "' + se.jobName + '" {{Job ' + se.extid + '}}: Limit of running executions has been reached.', 'conflict')
        }

        Execution newExec = int_createExecution(se, authContext, runAsUser, input, securedOpts, secureExposedOpts)

        // Publish audit event for new job run.
        // Explicitly set the username from the execution record so that the audit log
        // always reflects the real user, even when there is no web session in the
        // security context (e.g. Quartz-scheduled jobs, API/webhook calls).
        if(auditEventsService) {
            auditEventsService.eventBuilder()
                .setResourceType(ResourceTypes.JOB)
                .setResourceName("${se.project}:${se.uuid}:${se.generateFullName()}:${newExec.id}")
                .setActionType(ActionTypes.RUN)
                .setUsername(newExec.user)
                .publish()
        }

        return newExec
    }


    /**
     * It replaces values coming from optionsValues into secured options and secured exposed options
     * it doesn't add values to secured/exposed options
     * @param optionsValues
     * @param securedOpts
     * @param securedExposedOpts
     */
    def checkSecuredOptions(optionsValues, Map securedOpts = [:], Map securedExposedOpts = [:]){

        optionsValues.each { k, v ->
            if(securedOpts[k]){
                securedOpts.put(k, v)
            }else if(securedExposedOpts[k]){
                securedExposedOpts.put(k, v)
            }
        }
    }

    /**
     * Parse input "option.NAME" values, or a single "argString" value. Add default missing defaults for required
     * options. return a key value map for option name and value.
     * @param props
     * @param scheduledExec
     * @return a Map of String to String, does not produce multiple values for multivalued options
     */
    protected HashMap parseJobOptionInput(Map props, ScheduledExecution scheduledExec, UserAndRolesAuthContext authContext = null) {
        def optparams = filterOptParams(props)
        if (!optparams && props.argString) {
            optparams = OptionsParserUtil.parseOptsFromString(props.argString)
        }
        optparams = addOptionDefaults(scheduledExec, optparams)
        optparams = addRemoteOptionSelected(scheduledExec, optparams, authContext)
        optparams
    }

    /**
     * evaluate the options and return a map of the values of any secure options, using defaults for required options if
     * they are not present, and selecting between exposed/hidden secure values
     */
    def Map selectSecureOptionInput(JobData jobData, Map params, Boolean exposed=false) throws ExecutionServiceException {
        def results=[:]
        def optparams
        if (params?.argString) {
            optparams = OptionsParserUtil.parseOptsFromString(params.argString)
        }else if(params?.optparams){
            optparams=params.optparams
        }else{
            optparams = filterOptParams(params)
        }
        final options = jobData.optionSet
        if (options) {
            options.each { OptionData opt ->
                if (opt.secureInput && optparams[opt.name] && (exposed && opt.secureExposed || !exposed && !opt.secureExposed)) {
                    results[opt.name]= optparams[opt.name]
                }else if (opt.secureInput && opt.defaultValue && opt.required && (exposed && opt.secureExposed || !exposed && !opt.secureExposed)) {
                    results[opt.name] = opt.defaultValue
                }
            }
        }
        return results
    }
    /**
     * Return a map containing all params that are not secure option parameters
     */
    def Map removeSecureOptionEntries(JobData jobData, Map params) throws ExecutionServiceException {
        def results=new HashMap(params)
        final options = jobData.optionSet
        if (options) {
            options.each {OptionData opt ->
                if (opt.secureInput) {
                    results.remove(opt.name)
                }
            }
        }
        return results
    }

    /**
     * evaluate the options in the input argString, and if any Options defined for the Job have enforced=true, the values
     * is taken from remote URL, have a selected value as default, and have null value in the input properties,
     * then append the selected by default option value to the argString
     */
    def Map addRemoteOptionSelected(ScheduledExecution scheduledExecution, Map optparams, UserAndRolesAuthContext authContext = null) throws ExecutionServiceException {
        def newmap = new HashMap(optparams)

        final options = scheduledExecution.options
        if (options) {
            def defaultoptions=[:]
            options.each {Option opt ->
                if(null==optparams[opt.name] && opt.enforced && !opt.optionValues){
                    Map remoteOptions = scheduledExecutionService.loadOptionsRemoteValues(scheduledExecution, [option: opt.name, extra: [option: optparams]], authContext?.username, authContext)
                    if(!remoteOptions.err && remoteOptions.values){
                        Map selectedOption = remoteOptions.values.find {it instanceof Map && [true, 'true'].contains(it.selected)}
                        if(selectedOption){
                            defaultoptions[opt.name]=selectedOption.value
                        }
                    }
                }
            }
            if(defaultoptions){
                newmap.putAll(defaultoptions)
            }
        }
        return newmap
    }

    /**
     * evaluate the options in the input argString, and if any Options defined for the Job have required=true, have a
     * defaultValue, and have null value in the input properties, then append the default option value to the argString
     */
    def Map addOptionDefaults(JobData jobData, Map optparams) throws ExecutionServiceException {
        def newmap = new HashMap(optparams)

        final options = jobData.optionSet
        if (options) {
            def defaultoptions=[:]
            options.each {OptionData opt ->
                if (null==optparams[opt.name]) {
                    if(opt.defaultValue) {
                        defaultoptions[opt.name] = opt.defaultValue
                    } else if(opt.multivalued && opt.multivalueAllSelected){
                        defaultoptions[opt.name] = opt.valuesList
                    }
                }
            }
            if(defaultoptions){
                newmap.putAll(defaultoptions)
            }
        }
        return newmap
    }

    /**
     * Add only the options that exists on the child job
     */
    def Map<String,String> addImportedOptions(ScheduledExecution scheduledExecution, Map optparams, StepExecutionContext executionContext) throws ExecutionServiceException {
        def newMap = new HashMap()
        executionContext.dataContext.option.each {it ->
            if(scheduledExecution.findOption(it.key)){
                newMap<<it
            }
        }
        return newMap+optparams
    }


    /**
     * evaluate the options in the input properties, and if any Options defined for the Job have regex constraints,
     * require the values in the properties to match the regular expressions.  Throw ExecutionServiceException if
     * any options don't match.
     * @deprecated unused? cull
     */
    def boolean validateInputOptionValues(ScheduledExecution scheduledExecution, Map props) throws ExecutionServiceException{
        def optparams = filterOptParams(props)
        if(!optparams && props.argString){
            optparams = parseJobOptsFromString(scheduledExecution,props.argString)
        }
        return validateOptionValues(scheduledExecution,optparams)
    }
    /**
     * evaluate the options value map, and if any Options defined for the Job have regex constraints,
     * require the values in the properties to match the regular expressions.  Throw ExecutionServiceException if
     * any options don't match.
     * @param scheduledExecution the job
     * @param optparams Map of String to String
     * @param authContext auth for reading storage defaults
     */
    def boolean validateOptionValues(
            ScheduledExecution scheduledExecution,
            Map optparams,
            AuthContext authContext = null,
            isJobRef = false
    ) throws ExecutionServiceValidationException
    {

        def fail = false
        def sb = []

        def failedkeys = [:]
        def invalidOpt={Option opt, String msg->
            fail = true
            if (!failedkeys[opt.name]) {
                failedkeys[opt.name] = ''
            }
            sb << msg
            failedkeys[opt.name] += msg
        }
        // RUN-4693: project/system-wide default allowlist applied to option values that are not
        // already constrained by the option's own definition. Only resolved when at least one
        // option could need it, to avoid a config lookup on executions that cannot use it. Enforced
        // options are included here because their remote/plugin value list may fail to resolve at
        // execution time (checked per-option via hasOwnValueConstraint after the remote load).
        // Null when unset/empty/invalid.
        boolean anyDefaultValidatable = scheduledExecution.options?.any { Option o ->
            !o.regex && !o.typeFile && optparams[o.name]
        }
        Pattern defaultInputPattern = anyDefaultValidatable ?
                resolveDefaultOptionInputPattern(scheduledExecution.project) : null
        if (scheduledExecution.options) {
            scheduledExecution.options.each { Option opt ->
                if (!opt.multivalued && optparams[opt.name] && !(optparams[opt.name] instanceof String)) {
                    invalidOpt opt,lookupMessage("domain.Option.validation.multivalue.notallowed",[opt.name,opt.secureInput ? '***' : optparams[opt.name]])
                    return
                }

                if (opt.typeFile && optparams[opt.name]) {
                    def validate = fileUploadService.validateFileRefForJobOption(
                            optparams[opt.name],
                            scheduledExecution.extid,
                            opt.name,
                            isJobRef
                    )
                    if (!validate.valid) {
                        invalidOpt opt, lookupMessage('domain.Option.validation.file.' + validate.error, validate.args)
                    }
                }
                if (opt.required && !optparams[opt.name]) {

                    if (!opt.defaultStoragePath) {
                        invalidOpt opt,lookupMessage("domain.Option.validation.required",[opt.name])
                        return
                    }
                    try {
                        def canread = canReadStoragePassword(
                                authContext,
                                opt.defaultStoragePath,
                                true
                        )

                        if (!canread) {
                            invalidOpt opt, lookupMessage(
                                    "domain.Option.validation.required.storageDefault",
                                    [opt.name, opt.defaultStoragePath]
                            )
                            return
                        }
                    } catch (ExecutionServiceException e1) {

                        invalidOpt opt, lookupMessage(
                                "domain.Option.validation.required.storageDefault.reason",
                                [opt.name, opt.defaultStoragePath, e1.message]

                        )
                        return
                    }
                }
                if(opt.enforced && !(opt.optionValues || opt.optionValuesPluginType)){
                    Map remoteOptions = scheduledExecutionService.loadOptionsRemoteValues(scheduledExecution,
                            [option: opt.name, extra: [option: optparams]], authContext?.username, authContext)
                    if(!remoteOptions.err && remoteOptions.values){
                        opt.optionValues = remoteOptions.values.collect { optValue ->
                            if (optValue instanceof Map) {
                                return optValue.value
                            } else {
                                return optValue
                            }
                        }
                    }
                }
                if (opt.multivalued) {
                    boolean multivaluedOptionEvalFailed = false
                    if (opt.regex && optparams[opt.name]) {
                        def val
                        if (optparams[opt.name] instanceof Collection) {
                            val = [optparams[opt.name]].flatten();
                        } else {
                            val = optparams[opt.name].toString().split(Pattern.quote(opt.delimiter))
                        }
                        List failedValues = []
                        val.grep { it }.each { value ->
                            if (!(value ==~ opt.regex)) {
                                failedValues += value
                                multivaluedOptionEvalFailed = true
                            }
                        }
                        if (multivaluedOptionEvalFailed) {
                            invalidOpt opt,lookupMessage("domain.Option.validation.regex.values",[opt.name, failedValues,opt.regex])
                            return
                        }
                    }
                    if (!hasOwnValueConstraint(opt) && !opt.typeFile && defaultInputPattern && optparams[opt.name]) {
                        def val
                        if (optparams[opt.name] instanceof Collection) {
                            val = [optparams[opt.name]].flatten();
                        } else if (opt.delimiter) {
                            val = optparams[opt.name].toString().split(Pattern.quote(opt.delimiter))
                        } else {
                            val = [optparams[opt.name].toString()]
                        }
                        List failedValues = []
                        val.grep { it }.each { value ->
                            if (!defaultInputPattern.matcher(value.toString()).matches()) {
                                failedValues += value
                            }
                        }
                        if (failedValues) {
                            invalidOpt opt, opt.secureInput ?
                                    lookupMessage("domain.Option.validation.secure.invalid",[opt.name])
                                    : lookupMessage("domain.Option.validation.default.pattern.values",[opt.name, failedValues])
                            return
                        }
                    }
                    if (opt.enforced && opt.optionValues && optparams[opt.name]) {
                        def val
                        if (optparams[opt.name] instanceof Collection) {
                            val = [optparams[opt.name]].flatten();
                        } else {
                            val = optparams[opt.name].toString().split(Pattern.quote(opt.delimiter))
                        }
                        if (!opt.optionValues.containsAll(val.grep { it })) {
                            invalidOpt opt,lookupMessage("domain.Option.validation.allowed.values",[opt.name,optparams[opt.name],opt.optionValues])
                            return
                        }
                    }
                } else {
                    if (opt.regex && optparams[opt.name]) {
                        if (!(optparams[opt.name] ==~ opt.regex)) {
                            invalidOpt opt, opt.secureInput ?
                                    lookupMessage("domain.Option.validation.secure.invalid",[opt.name])
                                    : lookupMessage("domain.Option.validation.regex.invalid",[opt.name,optparams[opt.name],opt.regex])

                            return
                        }
                    }
                    if (!hasOwnValueConstraint(opt) && !opt.typeFile && defaultInputPattern && optparams[opt.name]) {
                        if (!defaultInputPattern.matcher(optparams[opt.name].toString()).matches()) {
                            invalidOpt opt, opt.secureInput ?
                                    lookupMessage("domain.Option.validation.secure.invalid",[opt.name])
                                    : lookupMessage("domain.Option.validation.default.pattern.invalid",[opt.name])

                            return
                        }
                    }
                    if (opt.enforced && opt.optionValues &&
                            optparams[opt.name] &&
                            optparams[opt.name] instanceof String &&
                            !opt.optionValues.contains(optparams[opt.name])) {
                        invalidOpt opt,  opt.secureInput ?
                                lookupMessage("domain.Option.validation.secure.invalid",[opt.name])
                                : lookupMessage("domain.Option.validation.allowed.invalid",[opt.name,optparams[opt.name],opt.optionValues])
                        return
                    }
                }
            }
        }
        if (fail) {
            def msg = sb.join('\n')
            throw new ExecutionServiceValidationException(msg, optparams, failedkeys)
        }
        return !fail
    }

    /**
     * Resolve the default option-input allowlist regex for a project, if configured. The project
     * property {@link AppConstants#PROJECT_OPTION_INPUT_DEFAULT_PATTERN} takes precedence over the
     * system-wide {@link AppConstants#SYSTEM_OPTION_INPUT_DEFAULT_PATTERN}. The system value is read
     * through ConfigurationService so it is editable via the System Configuration UI. Returns null
     * when no pattern is configured or the configured value is blank (validation is simply not
     * applied). If a pattern IS configured but is not a valid regular expression, this fails closed:
     * it logs an error and throws {@link ExecutionServiceValidationException} so executions are
     * blocked, rather than silently disabling the control (RUN-4693).
     * @param project project name
     * @return compiled {@link Pattern}, or null when no pattern is configured
     * @throws ExecutionServiceValidationException when a configured pattern is not a valid regex
     */
    /**
     * RUN-4693: whether an option value is already constrained by the option's own definition — it
     * has a per-option regex, or it is enforced AND its allowed values actually resolved (static
     * list, or remote/plugin values that loaded successfully). An enforced option whose remote
     * value list errors or returns empty leaves {@code optionValues} null and is therefore NOT
     * constrained; such values must fall through to the default input allowlist instead of skipping
     * server-side validation entirely.
     * @param opt option
     * @return true when the option constrains its own value
     */
    private static boolean hasOwnValueConstraint(Option opt) {
        opt.regex || (opt.enforced && opt.optionValues)
    }

    /**
     * RUN-4579: resolve whether values exported to remote nodes via {@code ssh-variable-export-pattern}
     * should be POSIX shell-quoted. System-level, opt-in: read from
     * {@link AppConstants#SYSTEM_SSH_EXPORT_QUOTING} through ConfigurationService (editable via the
     * System Configuration UI). Defaults to {@code false} (legacy unquoted behavior) when unset.
     * @return true when exported variable values should be shell-quoted
     */
    private boolean resolveSshExportQuoting() {
        try {
            return configurationService.getBoolean(AppConstants.SYSTEM_SSH_EXPORT_QUOTING, false)
        } catch (Exception e) {
            log.warn("Could not resolve ssh export quoting setting; defaulting to legacy (unquoted)", e)
            return false
        }
    }

    private Pattern resolveDefaultOptionInputPattern(String project) {
        String pattern = null
        try {
            Map<String, String> projectProps = frameworkService.getProjectProperties(project)
            pattern = projectProps?.get(AppConstants.PROJECT_OPTION_INPUT_DEFAULT_PATTERN)
            if (!pattern?.trim()) {
                pattern = configurationService.getString(AppConstants.SYSTEM_OPTION_INPUT_DEFAULT_PATTERN, null)
            }
        } catch (Exception e) {
            log.warn("Could not resolve default option input validation pattern for project ${project}", e)
            return null
        }
        if (!pattern?.trim()) {
            return null
        }
        try {
            return Pattern.compile(pattern)
        } catch (PatternSyntaxException e) {
            // RUN-4693: fail closed. A configured-but-invalid pattern must NOT silently disable the
            // control — an operator typo would otherwise leave option values unvalidated while the
            // setting still appears to be "on". Refuse to run instead, and point at the
            // misconfiguration in the log. The user-facing message deliberately omits the pattern
            // string to avoid leaking configuration to job runners.
            log.error("Invalid default option input validation pattern '${pattern}'; refusing to run (fail closed). Fix or unset the pattern.", e)
            throw new ExecutionServiceValidationException(
                    "Option input validation is misconfigured: the configured validation pattern is not a valid " +
                    "regular expression. Executions are blocked until an administrator fixes or removes it.",
                    [:], [:]
            )
        }
    }

    /**
     *  Parse an argString for a Job, treating multi-valued options as delimiter-separated and converting to a List of values
     * @param scheduledExecution
     * @param argString
     * @return map of option name to value, where value is a String or a List of Strings
     */
    def Map parseJobOptsFromString(JobData jobData, String argString){
        def optparams = OptionsParserUtil.parseOptsFromString(argString)
        if(optparams){
            //look for multi-valued options and try to split on delimiters
            jobData.optionSet.each{OptionData opt->
                if(opt.multivalued && optparams[opt.name]){
                    def arr = optparams[opt.name].split(Pattern.quote(opt.delimiter))
                    optparams[opt.name]=arr as List
                }
            }
        }
        return optparams
    }


    /**
     * Save execution status within a new transaction
     * @param schedId
     * @param exId
     * @param props
     * @param execmap
     * @param retryContext
     * @return
     */
    @CompileStatic
    def saveExecutionState(schedId, exId, Map props, AsyncStarted execmap, Map retryContext) {
        def event = saveExecutionState_newTransaction(schedId, exId, props, execmap, retryContext)

        // To avoid the possibility of "stuck" executions, it is important that notifications are not processed
        // until the transaction that updates the execution to "completed" status has committed.
        triggerJobCompleteNotifications(execmap, event)

        return event
    }

    /**
     * Save execution status within a new transaction
     * @param schedId
     * @param exId
     * @param props
     * @param execmap
     * @param retryContext
     * @return
     */
    @CompileStatic
    ExecutionCompleteEvent saveExecutionState_newTransaction(schedId, exId, Map props, AsyncStarted execmap, Map retryContext) {
        def event = Execution.withNewTransaction {
            saveCompletedExecution_currentTransaction(schedId, exId, props, execmap, retryContext)
        }

        return event
    }

    /**
     * Save execution status, does not create a new transaction
     * @param schedId
     * @param exId
     * @param props
     * @param execmap
     * @param retryContext
     * @return
     */
    private ExecutionCompleteEvent saveCompletedExecution_currentTransaction(
            schedId, exId, Map props, AsyncStarted execmap, Map retryContext)
    {
        def ScheduledExecution scheduledExecution
        def boolean execSaved = false
        def Execution execution = Execution.get(exId)
        execution.properties = props
        if(!execution.uuid) {
            execution.uuid = UUID.randomUUID().toString()
        }
        if (props.failedNodes) {
            execution.failedNodeList = props.failedNodes.join(",")
        }
        if (props.succeededNodes) {
            execution.succeededNodeList = props.succeededNodes.join(",")
        }

        if (schedId) {
            scheduledExecution = ScheduledExecution.findByUuid(schedId)
            if(!execution.jobUuid) execution.jobUuid = scheduledExecution.uuid
        }

        //check the final status of succeeded nodes
        List effectiveSuccessNodeList = getEffectiveSuccessNodeList(execution)
        if(effectiveSuccessNodeList){
            execution.succeededNodeList = effectiveSuccessNodeList.join(",")
        }else{
            execution.succeededNodeList = null
        }

        if (!execution.cancelled && !(execution.statusSucceeded()) && scheduledExecution && retryContext) {
            //determine retry necessity
            int count = retryContext?.retryAttempt ?: 0
            def retryStr = execution.retry
            int maxRetries = 0
            if (retryStr) {
                try {
                    maxRetries = Integer.parseInt(retryStr)
                } catch (NumberFormatException e) {
                    log.error("Retry string for job was not resolvable: ${retryStr}")
                }
            }
            if (maxRetries > count) {

                //geting the original exec id
                long originalId=-1
                if(execution.retryAttempt==0){
                    originalId = execution.id
                }else{
                    originalId = execution.retryOriginalId
                }

                execution.willRetry = true
                def input = [
                    argString    : execution.argString,
                    executionType: execution.executionType,
                    loglevel     : execution.loglevel,
                    filter       : execution.filter //TODO: failed nodes?
                ]
                def result = retryExecuteJob(scheduledExecution, retryContext.authContext,
                                             retryContext.user, input, retryContext.secureOpts,
                                             retryContext.secureOptsExposed, count + 1,execution.id,originalId)

                log.trace("saveExecutionState_currentTransaction: retry execute job (${scheduledExecution.getJobName()} - id: ${execution.id}) result status: ${result}")
                if (result.success) {
                    execution.retryExecution = result.execution
                }
            }
        }

        if (execution.save(flush: true)) {
            log.debug("saved execution status. id: ${execution.id}")
            execSaved = true
        } else {

            execution.errors.allErrors.each { log.warn(it.defaultMessage) }
            log.error("failed to save execution status")
        }
        def jobname="adhoc"
        def jobid=null
        def jobUuid=null
        def summary= ExecReportUtil.summarizeJob(execution)
        if (scheduledExecution) {
            jobname = scheduledExecution.groupPath ? scheduledExecution.generateFullName() : scheduledExecution.jobName
            jobid = scheduledExecution.id
            jobUuid = scheduledExecution.uuid
        }
        if(execSaved) {
            // execution now carries its final persisted state (status, dateCompleted, cancelled,
            // timedOut, ...) via `execution.properties = props` above -- unlike execmap.execution,
            // which is the pre-completion in-memory reference and never gets these fields set.
            // This is the single convergence point for every completion path (normal finish via
            // ExecutionJob.saveState, abort via abortExecutionDirect, stale cleanup via
            // cleanupExecution), so recording here (rather than in
            // ExecutionUtilService.finishExecutionMetrics) captures all of them exactly once.
            micrometerExecutionMetricsService?.recordExecution(execution)
            // Read once: StepNodeUsageStore.takeFinishedBreakdown is read-and-remove, so a
            // second call below (e.g. when building the completion event) would see null.
            Map<String, StepNodeUsageWorkflowListener.StepNodeUsageEntry> stepNodeUsageBreakdown = StepNodeUsageStore.getInstance().takeFinishedBreakdown(execution.id)
            // Sum nanoseconds across every step, then round once here -- rounding each step's
            // own duration individually first would undercount many small steps that each
            // round to zero but sum to a real total.
            Long totalNanos = stepNodeUsageBreakdown == null ? null : (stepNodeUsageBreakdown.values()*.nanos.sum() ?: 0L) as Long
            Long stepNodeSeconds = totalNanos == null ? null : Math.round(totalNanos / 1_000_000_000.0) as Long
            Long stepNodeCount = stepNodeUsageBreakdown == null ? null : (stepNodeUsageBreakdown.values()*.nodeCount.sum() ?: 0L) as Long
            micrometerExecutionMetricsService?.recordStepNodeSeconds(execution, stepNodeSeconds)
            micrometerExecutionMetricsService?.recordStepNodeCount(execution, stepNodeCount)
            // Per-step emission, in addition to the two summed totals above: the breakdown is
            // the only place plugin type and per-step node count survive, and both are flattened
            // away by the sums.
            micrometerExecutionMetricsService?.recordStepUsage(execution, stepNodeUsageBreakdown)

            //summarize node success
            String node=null
            int sucCount=-1;
            int failedCount=-1;
            int totalCount=0;
            if (execmap?.noderecorder) {
                NodeRecorder rec =  execmap.noderecorder
                final HashSet<String> success = rec.getSuccessfulNodes()
                final Map<String,Object> failedMap = rec.getFailedNodes()
                final HashSet<String> failed = new HashSet<String>(failedMap.keySet())
                final HashSet<String> matched = rec.getMatchedNodes()
                node = [success.size(),failed.size(),matched.size()].join("/")
                sucCount=success.size()
                failedCount=failed.size()
                totalCount=matched.size()
            }
            logExecution(
                null,
                execution.project,
                execution.user,
                execution.statusSucceeded(),
                execution.status,
                exId,
                execution.dateStarted,
                jobid,
                jobname,
                summary,
                props.cancelled,
                props.timedOut,
                execution.willRetry,
                node,
                execution.abortedby,
                execution.succeededNodeList,
                execution.failedNodeList,
                execution.filter,
                execution.uuid,
                jobUuid
            )
            logExecutionLog4j(execution, "finish", execution.user)
            def context = execmap?.thread?.context

            def completedEvent = new ExecutionCompleteEvent(
                    state: execution.executionState,
                    execution: execution,
                    job: scheduledExecution,
                    nodeStatus: [succeeded: sucCount, failed: failedCount, total: totalCount],
                    context: context?.dataContext,
                    stepNodeUsageBreakdown: stepNodeUsageBreakdown
            )

            notify('executionComplete', completedEvent)
            return completedEvent
        }
    }

    /**
     * Trigger the completion notifications for a finished execution.
     *
     * Deliberately non-transactional. The execution's completed state has already been committed by
     * {@link #saveExecutionState_newTransaction}, and the notification itself is delivered on a separate
     * thread inside its own transaction (see NotificationService.asyncTriggerJobNotification), so nothing
     * in this method needs to be atomic with the send. A transaction held here would only keep this
     * thread's database connection checked out and idle for as long as the send takes -- up to
     * notification.threadTimeOut, 120s by default -- which exceeds the server's wait_timeout, and the
     * connection is then found dead at COMMIT. The two reads that are needed run in their own short
     * transaction instead.
     *
     * @param execRun the started execution
     * @param event the completion event
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public def triggerJobCompleteNotifications(AsyncStarted execRun, ExecutionCompleteEvent event) {
        def context = execRun?.thread?.context
        def execution = event.execution
        def executionId = event.execution.id

        def averageDuration = Execution.withNewTransaction {
            //load stored execution to get the orchestrator data
            // Grails 7/Hibernate 6: Use HQL for LEFT OUTER JOIN - most reliable for complex queries
            // Fallback to simple get() for DataTest compatibility
            // JOIN FETCH rather than a bare JOIN: the orchestrator is read from the notification thread,
            // so it has to be initialised before this transaction closes.
            Execution executionLoad
            try {
                executionLoad = Execution.withSession { session ->
                    String hql = '''
                        SELECT e
                        FROM Execution e
                        LEFT JOIN FETCH e.orchestrator o
                        WHERE e.id = :executionId
                    '''
                    def query = session.createQuery(hql, Execution)
                    query.setParameter('executionId', executionId)
                    query.uniqueResult()
                } as Execution
            } catch (MissingMethodException e) {
                // DataTest fallback: SimpleMapSession doesn't support HQL, use simple get()
                executionLoad = Execution.get(executionId)
            }

            //just replacing the value for the received from ExecutionJob because the status is not saved yet
            if(executionLoad && executionLoad.orchestrator){
                execution.orchestrator = executionLoad.orchestrator
            }

            // Resolved here, before the send, so the notification path does not have to query for it from
            // inside a transaction that also spans the SMTP and HTTP sends.
            return (event.job ? getAverageDuration(event.job.getUuid()) : 0) ?: 0
        }

        def export = execRun?.thread?.resultObject?.getSharedContext()?.consolidate()?.getData(ContextView.global())

        notificationService.asyncTriggerJobNotification(
                execution.statusSucceeded() ? 'success' : execution.willRetry ? 'retryablefailure' : 'failure',
                event.job?.getUuid(),
                [
                        execution      : execution,
                        nodestatus     : event.nodeStatus,
                        context        : context,
                        export         : export,
                        averageDuration: averageDuration
                ]
        )
    }

    /**
     * Update a scheduledExecution statistics with a successful execution duration
     * @param jobUuid
     * @param eId
     * @param time
     * @param execution
     * @return
     */
    @NotTransactional
    def updateScheduledExecStatistics(String jobUuid, eId, long time, String status, Date dateCompleted) {
        return jobStatsDataProvider.updateJobStats(jobUuid, eId, time, status, dateCompleted)
    }

    /**
     * Update jobref stats
     * @param schedId
     * @param time
     * @return
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    def updateJobRefScheduledExecStatistics(String jobUuid, long time) {
        return jobStatsDataProvider.updateJobRefStats(jobUuid, time)
    }

    Long getAverageDuration(String jobUuid) {
        def statsContent= jobStatsDataProvider.getStatsContent(jobUuid)
        if (statsContent && statsContent.totalTime && statsContent.execCount) {
            return Math.floor(statsContent.totalTime / statsContent.execCount)
        }
        return 0;
    }

    /**
     * Execution counts for a job, including executions referenced from other jobs.
     *
     * The notification mail template used to run these four queries itself, while it was being
     * rendered -- which happens inside mailService.sendMail, so they ran mid-send, inside the
     * transaction that spans the SMTP conversation and therefore on a connection the server may
     * already have closed. Callers now resolve them before the send and pass them in the view model.
     *
     * @param scheduledExecution the job, may be null for an execution that has none
     * @return view model entries; all zero when there is no job
     */
    Map getJobExecutionCounts(ScheduledExecution scheduledExecution) {
        if (!scheduledExecution?.id) {
            return [executionCount: 0, succeededCount: 0, referencedExecutionCount: 0, referencedSucceededCount: 0]
        }
        [
                executionCount          : Execution.countByScheduledExecutionAndDateCompletedIsNotNull(scheduledExecution),
                succeededCount          : Execution.countByScheduledExecutionAndStatus(scheduledExecution, 'succeeded'),
                referencedExecutionCount: referencedExecutionDataProvider.countByJobUuid(scheduledExecution.uuid),
                referencedSucceededCount: referencedExecutionDataProvider.countByJobUuidAndStatus(
                        scheduledExecution.uuid, 'succeeded')
        ]
    }


    /**
    * Generate an argString from a map of options and values
     */
    public static String generateArgline(Map<String,String> opts){
        def argsList = []
        for (Map.Entry<String, String> entry : opts.entrySet()) {
            String val = opts.get(entry.key)
            argsList<<'-'+entry.key
            argsList<<val
        }
        return OptsUtil.join(argsList)
    }

    /**
    * Generate an argString from a map of options and values
     */
    public static String generateJobArgline(ScheduledExecution sched,Map<String,Object> opts){
        def newopts = [:]
        def addOptVal={key,obj,Option opt=null->
            String val
            if (obj instanceof String[] || obj instanceof Collection) {
                //join with delimiter
                if (opt && opt.delimiter) {
                    val = obj.grep { it }.join(opt.delimiter)
                } else {
                    val = obj.grep { it }.join(",")
                }
            } else {
                val = (String) obj
            }
            newopts[key] = val
        }
        for (Option opt : sched.options.findAll {opts.containsKey(it.name)}) {
            addOptVal(opt.name, opts.get(opt.name),opt)
        }
        //add any input options that don't match job options, to preserve information
        opts.keySet().findAll {!newopts[it]}.sort().each {
            addOptVal(it, opts[it])
        }
        return generateArgline(newopts)
    }
    /**
     * Returns a map of option names to values, from input parameters of the form "option.NAME"
     * @param params
     * @return
     */
    public static Map filterOptParams(Map params) {
        def result = [ : ]
        def optpatt = '^option\\.(.+)$'
        params.each { key, val ->
            def matcher = key =~ optpatt
            if (matcher.matches()) {
                def optname = matcher.group(1)
                if(val instanceof Collection){
                    result[optname] = new ArrayList(val).grep{it}
                }else if (val instanceof String[]){
                    result[optname] = new ArrayList(Arrays.asList(val)).grep{it}
                }else if(val instanceof String){
                    result[optname]=val
                }else{
                    System.err.println("unable to determine parameter value type: "+val + " ("+val.getClass().getName()+")")
                }
            }
        }
        return result
    }


    def public static EXEC_FORMAT_SEQUENCE=['time','level','user','module','command','node','context']

    @Override
    public boolean isNodeDispatchStep(StepExecutionItem item) {
        if (!(item instanceof JobExecutionItem)) {
            throw new IllegalArgumentException("Unsupported item type: " + item.getClass().getName());
        }
        JobExecutionItem jitem = (JobExecutionItem) item;
        return jitem.isNodeStep()
    }

    /**
     * Execute the workflow step, the executionItem is expected to be a {@link JobExecutionItem} to execute a Job reference workflow step.
     * @param executionContext
     * @param executionItem
     * @return
     * @throws StepException
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    StepExecutionResult executeWorkflowStep(StepExecutionContext executionContext, StepExecutionItem executionItem) throws StepException{

        def createFailure = { FailureReason reason, String msg ->
            return new StepExecutionResultImpl(null, reason, msg)
        }
        def createSuccess = {
            return new StepExecutionResultImpl()
        }

        if (executionItem instanceof JobExecutionItem) {
            JobExecutionItem jitem = (JobExecutionItem) executionItem
            return runJobRefExecutionItem(executionContext, jitem, createFailure, createSuccess)
        }

        if (executionItem instanceof SubWorkflowExecutionItem) {
            SubWorkflowExecutionItem runnerExecutionItem = (SubWorkflowExecutionItem) executionItem
            return runSubworkflowExecutionItem(executionContext, runnerExecutionItem, createFailure, createSuccess)
        }
        throw new IllegalArgumentException("Unsupported item type: " + executionItem.getClass().getName())
    }

    ///////////////
      //for loading i18n messages
      //////////////

      /**
       * @parameter key
       * @returns corresponding value from messages.properties
       */
      def lookupMessage(String theKey, List<Object> data, String defaultMessage=null) {
          def locale = getLocale()
          def theValue = null
          MessageSource messageSource = messageSource?:applicationContext.getBean("messageSource")
          try {
              theValue =  messageSource.getMessage(theKey,data as Object[],locale )
          } catch (org.springframework.context.NoSuchMessageException e){
          } catch (java.lang.NullPointerException e) {
              log.error "Expression does not exist."
          }
          if(null==theValue && defaultMessage){
              MessageFormat format = new MessageFormat(defaultMessage);
              theValue=format.format(data as Object[])
          }
          return theValue
      }
      /**
       * @parameter key
       * @returns corresponding value from messages.properties
       */
      def lookupMessage(String[] theKeys, List<Object> data, String defaultMessage=null) {
          def locale = getLocale()
          def theValue = null
          theKeys.any{key->
              try {
                  theValue =  messageSource.getMessage(key,data as Object[],locale )
                  return true
              } catch (org.springframework.context.NoSuchMessageException e){
              } catch (java.lang.NullPointerException e) {
              }
              return false
          }
          if(null==theValue && defaultMessage){
              MessageFormat format = new MessageFormat(defaultMessage);
              theValue=format.format(data as Object[])
          }
          return theValue
      }


      /**
       * Get the locale
       * @return locale
       * */
      def getLocale() {
          def Locale locale = null
          try {
              locale = RCU.getLocale(getSession().request)
          }
          catch(java.lang.IllegalStateException e){
              //log.debug "Running in console?"
          }
          //log.debug "locale: ${locale}"
          return locale
      }
      /**
       * Get the HTTP Session
       * @return session
       **/
      private HttpSession getSession() {
          return RequestContextHolder.currentRequestAttributes().getSession()
      }

    /**
     * Override the node set in the context given the new filter
     * @param origContext
     * @param nodeFilter
     * @param nodeThreadcount
     * @param nodeKeepgoing
     * @return
     */
    StepExecutionContext overrideJobReferenceNodeFilter(
            INodeEntry node,
            StepExecutionContext origContext,
            StepExecutionContext newContext,
            String nodeFilter,
            Integer nodeThreadcount,
            Boolean nodeKeepgoing,
            String nodeRankAttribute,
            Boolean nodeRankOrderAscending,
            Boolean nodeIntersect
    )
    {
        def builder = ExecutionContextImpl.builder(newContext);

        if (nodeFilter) {
            //set nodeset for the context if doNodedispatch parameter is true
            def filter = SharedDataContextUtils.replaceDataReferences(
                    nodeFilter,
                    origContext.sharedDataContext,
                    node ? ContextView.node(node.nodename) : ContextView.global(),
                    ContextView.&nodeStep,
                    null,
                    false,
                    false
            )
            def nodeselector = filtersAsNodeSet([
                    filter               : filter,
                    nodeExcludePrecedence: true, //XXX: fix
                    nodeThreadcount      : nodeThreadcount?:1,
                    nodeKeepgoing        : nodeKeepgoing
            ])


            def INodeSet trialNodes
            if (nodeIntersect) {
                // Create intersection of overridden node filter and upstream job nodes
                trialNodes = com.dtolabs.rundeck.core.common.NodeFilter.filterNodes(nodeselector, origContext.nodes)
                nodeselector = SelectorUtils.nodeList(trialNodes.nodeNames)
            } else {
                trialNodes = frameworkService.filterNodeSet(nodeselector, newContext.frameworkProject)
            }

            INodeSet nodeSet = rundeckAuthContextProcessor.filterAuthorizedNodes(
                    newContext.frameworkProject,
                    new HashSet<String>(["read", "run"]),
                    trialNodes,
                    newContext.userAndRolesAuthContext);

            builder.nodeSelector(nodeselector).nodes(nodeSet)

            if (null != nodeThreadcount) {
                builder.threadCount(nodeThreadcount)
            }
            if (null != nodeKeepgoing) {
                builder.keepgoing(nodeKeepgoing)
            }
            if (null != nodeRankAttribute) {
                builder.nodeRankAttribute(nodeRankAttribute)
            }
            if (null != nodeRankOrderAscending) {
                builder.nodeRankOrderAscending(nodeRankOrderAscending)
            }
        } else if (nodeIntersect) {
            // Create intersection of referenced job node filter and upstream job nodes
            INodeSet nodeSet = com.dtolabs.rundeck.core.common.NodeFilter.filterNodes(
                    newContext.nodeSelector,
                    origContext.nodes
            )
            def nodeselector = SelectorUtils.nodeList(nodeSet.nodeNames)
            nodeSet = rundeckAuthContextProcessor.filterAuthorizedNodes(
                    newContext.frameworkProject,
                    new HashSet<String>(["read", "run"]),
                    nodeSet,
                    newContext.userAndRolesAuthContext);

            builder.nodeSelector(nodeselector).nodes(nodeSet)
        }

        return builder.build()
    }

    /**
     * Create a step execution context for a Job Reference step
     * @param se the job
     * @param exec the execution, or null if not known
     * @param executionContext the original step context
     * @param newargs argument strings for the job, which will have data context references expanded
     * @param nodeFilter overriding node filter
     * @param nodeKeepgoing overriding keepgoing
     * @param nodeThreadcount overriding threadcount
     * @param dovalidate if true, validate the input arguments to the job
     * @return
     * @throws ExecutionServiceValidationException if input argument validation fails
     */
    StepExecutionContext createJobReferenceContext(
            ScheduledExecution se,
            Execution exec,
            StepExecutionContext executionContext,
            String[] newargs,
            String nodeFilter,
            Boolean nodeKeepgoing,
            Integer nodeThreadcount,
            String nodeRankAttribute,
            Boolean nodeRankOrderAscending,
            INodeEntry node,
            Boolean nodeIntersect,
            Boolean importOptions,
            dovalidate,
            Boolean useChildNodes
    )
    throws ExecutionServiceValidationException
    {

        //substitute any data context references in the arguments
        if (null != newargs && executionContext.sharedDataContext) {
            def curDate=exec?exec.dateStarted: new Date()
            newargs = newargs.collect { expandDateStrings(it, curDate) }.toArray()

            newargs = SharedDataContextUtils.replaceDataReferences(
                    newargs,
                    executionContext.sharedDataContext,
                    node ? ContextView.node(node.nodename) : ContextView.global(),
                    ContextView.&nodeStep,
                    null,
                    false,
                    false
            )
        }

        def jobOptsMap = frameworkService.parseOptsFromArray(newargs)
        if(importOptions && executionContext.dataContext?.option) {
            jobOptsMap = addImportedOptions(se,jobOptsMap, executionContext)
        }
        jobOptsMap = addOptionDefaults(se, jobOptsMap)

        //select secureAuth and secure options from the args to pass
        Map<String,String> secAuthOpts = selectSecureOptionInput(se, [optparams: jobOptsMap], false)
        Map<String,String> secOpts = selectSecureOptionInput(se, [optparams: jobOptsMap], true)

        //for secAuthOpts, evaluate each in context of original private data context
        def evalSecAuthOpts = [:]
        secAuthOpts.each { k, v ->
            def newv = DataContextUtils.replaceDataReferencesInString(
                    v,
                    executionContext.privateDataContext,
                    DataContextUtils.replaceMissingOptionsWithBlank,
                    false
            )
            if (newv != v || !v.startsWith('${option.')) {
                evalSecAuthOpts[k] = newv
            }
        }

        //for secOpts, evaluate each in context of original secure option data context
        def evalSecOpts = [:]
        secOpts.each { k, v ->
            def newv = DataContextUtils.replaceDataReferencesInString(
                    v,
                    [option: executionContext.dataContext['secureOption']],
                    DataContextUtils.replaceMissingOptionsWithBlank,
                    false
            )
            if (newv != v || !v.startsWith('${option.')) {
                evalSecOpts[k] = newv
            }
        }

        //for plain opts, evaluate in context of non secure data context
        final Map<String,String> plainOpts = removeSecureOptionEntries(se, jobOptsMap)

        //define nonsecure opts entries
        def plainOptsContext = executionContext.dataContext['option']?.findAll { !executionContext.dataContext['secureOption'] || null == executionContext.dataContext['secureOption'][it.key] }
        def evalPlainOpts = [:]
        plainOpts.each { k, v ->
            evalPlainOpts[k] = DataContextUtils.replaceDataReferencesInString(
                    v,
                    [option: plainOptsContext],
                    DataContextUtils.replaceMissingOptionsWithBlank,
                    false
            )
        }

        //construct job data context
        def jobcontext = new HashMap<String, String>(executionContext.dataContext.job?:[:])
        jobcontext.id = se.extid
        jobcontext.loglevel = mappedLogLevels[executionContext.loglevel]
        jobcontext.name = se.jobName
        jobcontext.group = se.groupPath
        jobcontext.project = se.project
        jobcontext.username = executionContext.getUser()
        jobcontext['user.name'] = jobcontext.username

        def secureOptionNodeDeferred = [:]
        loadSecureOptionStorageDefaults(se, evalSecOpts, evalSecAuthOpts, executionContext.authContext,false,plainOpts,jobcontext, secureOptionNodeDeferred,
                { String msg -> executionContext.getExecutionListener()?.log(com.dtolabs.rundeck.core.Constants.WARN_LEVEL, msg) })

        //validate the option values
        if(dovalidate){
            validateOptionValues(se, evalPlainOpts + evalSecOpts + evalSecAuthOpts,executionContext.authContext,true)
        }

        //arg list for new context
        def stringList = evalPlainOpts.collect { ["-" + it.key, it.value] }.flatten()
        newargs = stringList.toArray(new String[stringList.size()]);



        def globalConfig = getGlobalPluginConfigurations(se.project)
        def loggingFilters = se  ?
                ExecutionUtilService.createLogFilterConfigs(
                        se.getWorkflowData()?.getPluginConfigDataList(ServiceNameConstants.LogFilter)
                ) + globalConfig :
                globalConfig
        def workflowLogManager = executionContext.loggingManager?.createManager(
                loggingFilters
        )

        def newContext = createContext(
                se,
                executionContext,
                jobcontext,
                newargs,
                evalSecAuthOpts,
                evalSecOpts,
                null,
                workflowLogManager,
                secureOptionNodeDeferred,
                useChildNodes
        )

        if (nodeFilter || nodeIntersect) {
            newContext = overrideJobReferenceNodeFilter(
                    node,
                    executionContext,
                    newContext,
                    nodeFilter,
                    nodeThreadcount,
                    nodeKeepgoing,
                    nodeRankAttribute,
                    nodeRankOrderAscending,
                    nodeIntersect
            )
        }
        if(dovalidate){
            fileUploadService.executionBeforeStart(
                    new ExecutionPrepareEvent(
                            execution: exec,
                            job: se,
                            context: newContext
                    ),true
            )
        }
        return newContext
    }


    /**
     * Create a step execution context for a Job Reference step
     * @param se the job
     * @param exec the execution, or null if not known
     * @param executionContext the original step context
     * @param newargs argument strings for the job, which will have data context references expanded
     * @param nodeFilter overriding node filter
     * @param nodeKeepgoing overriding keepgoing
     * @param nodeThreadcount overriding threadcount
     * @param dovalidate if true, validate the input arguments to the job
     * @return
     * @throws ExecutionServiceValidationException if input argument validation fails
     */
    StepExecutionContext createJobReferenceContext(
            JobReferenceItem jobReferenceItem,
            StepExecutionContext executionContext
    )
            throws ExecutionServiceValidationException
    {
        def se = scheduledExecutionService.findJobFromJobReference(jobReferenceItem, jobReferenceItem.project ?: event.projectName)
        def jobArgs = jobReferenceItem.args

        return createJobReferenceContext(
                se,
                null,
                executionContext,
                jobArgs,
                jobReferenceItem.nodeFilter,
                jobReferenceItem.nodeKeepgoing,
                jobReferenceItem.nodeThreadcount,
                jobReferenceItem.nodeRankAttribute,
                jobReferenceItem.nodeRankOrderAscending,
                null,
                jobReferenceItem.nodeIntersect,
                jobReferenceItem.importOptions,
                false,
                jobReferenceItem.childNodes
        )

    }
    /**
     * Execute a job reference workflow with a particular context, optionally overriding the target node set,
     * and return the result based on the createFailure/createSuccess closures
     * @param executionContext
     * @param jitem
     * @param nodeselector
     * @param nodeSet
     * @param createFailure closure that takes {@link FailureReason} and String as arguments, and returns a {@link StepExecutionResult} or {@link NodeStepResult}
     * @param createSuccess closure that returns a {@link StepExecutionResult} or {@link NodeStepResult}
     * @param node a node entry if this is a node step
     *
     * @return
     */
    private def runJobRefExecutionItem(
            StepExecutionContext executionContext,
            JobExecutionItem jitem,
            Closure createFailure,
            Closure createSuccess,
            INodeEntry node = null
    ) {
        def timeout = 0
        def averageDuration = 0
        def id
        def String execid
        def refId
        def result
        def project = null
        def failOnDisable = false
        def uuid
        def childNodes = false

        def schedlist

        def StepExecutionContext newContext
        def WorkflowExecutionItem newExecItem
        def ScheduledExecution se
        def Execution exec
        def executionReference

        def props = frameworkService.getFrameworkProperties()
        def disableRefStats = (props?.getProperty('rundeck.disable.ref.stats') == 'true')
        def useName = false
        if (jitem instanceof JobRefCommand) {
            project = jitem.project
            failOnDisable = jitem.failOnDisable
            uuid = jitem.uuid
            useName = jitem.useName
            childNodes = jitem.childNodes
        }

        ScheduledExecution.withTransaction {
            if(!useName && uuid){
                schedlist = ScheduledExecution.findAllScheduledExecutions(uuid)
                if (!schedlist || 1 != schedlist.size()) {
                  def msg = "Job [${uuid}] not found by uuid, project: ${project}"
                  executionContext.getExecutionListener().log(0, msg)
                  throw new StepException(msg, JobReferenceFailureReason.NotFound)
                }
            } else {
                def group = null
                def name = null
                def m = jitem.jobIdentifier =~ '^/?(.+)/([^/]+)$'
                if (m.matches()) {
                    group = m.group(1)
                    name = m.group(2)
                } else {
                    name = jitem.jobIdentifier
                }
                project = project ? project : executionContext.getFrameworkProject()
                schedlist = ScheduledExecution.findAllScheduledExecutions(group, name, project)
                if (!schedlist || 1 != schedlist.size()) {
                  def msg = "Job [${jitem.jobIdentifier}] not found by name, project: ${project}"
                  executionContext.getExecutionListener().log(0, msg)
                  throw new StepException(msg, JobReferenceFailureReason.NotFound)
                }
            }

            if (!schedlist || 1 != schedlist.size()) {
                def msg = "Job [${jitem.jobIdentifier}] not found, project: ${project}"
                executionContext.getExecutionListener().log(0, msg)
                throw new StepException(msg, JobReferenceFailureReason.NotFound)
            }
            id = schedlist[0].id

            execid = executionContext.dataContext.job?.execid
            if (!execid) {
                def msg = "Execution identifier (job.execid) not found in data context"
                executionContext.getExecutionListener().log(0, msg)
                throw new StepException(msg, JobReferenceFailureReason.NotFound)
            }

            def enableSe = true
            se = ScheduledExecution.get(id)
            enableSe = se.executionEnabled
            if (!enableSe) {
                if (failOnDisable) {
                    result = createFailure(JobReferenceFailureReason.ExecutionsDisabled, "Job [${jitem.jobIdentifier}] execution disabled")
                } else {
                    result = createSuccess()
                }
            } else {
                averageDuration = getAverageDuration(se.uuid)
                exec = Execution.get(execid as Long)
                if (!exec) {
                    def msg = "Execution not found: ${execid}"
                    executionContext.getExecutionListener().log(0, msg);
                    result = createFailure(JobReferenceFailureReason.NotFound, msg)
                    return
                }

                def targetJobContext = rundeckAuthContextProcessor.getAuthContextForUserAndRolesAndProject(executionContext.getUserAndRolesAuthContext()?.getUsername(),
                        executionContext.getUserAndRolesAuthContext()?.getRoles()?.toList(),
                        se.project)
                if (!rundeckAuthContextProcessor.authorizeProjectJobAll(targetJobContext, se, [AuthConstants.ACTION_RUN], se.project)) {
                    def msg = "Unauthorized to execute job [${jitem.jobIdentifier}}: ${se.extid}"
                    executionContext.getExecutionListener().log(0, msg);
                    result = createFailure(JobReferenceFailureReason.Unauthorized, msg)
                    return
                }
                def seWorkflowData = se.getWorkflowData()
                if (!seWorkflowData) {
                    def msg = "No workflow data available for job [${jitem.jobIdentifier}]: ${se.extid}"
                    executionContext.getExecutionListener().log(0, msg);
                    result = createFailure(JobReferenceFailureReason.NotFound, msg)
                    return
                }
                if (seWorkflowData.hasConditionalSteps()) {
                    boolean featureEnabled = featureService.featurePresent(Features.EARLY_ACCESS_JOB_CONDITIONAL)
                    if(!featureEnabled) {
                        def msg = "Job [${jitem.jobIdentifier}] has conditional steps and the feature is not enabled: ${se.extid}"
                        executionContext.getExecutionListener().log(0, msg);
                        result = createFailure(JobReferenceFailureReason.JobFailed, msg)
                        return
                    }
                }
                newExecItem = executionUtilService.createExecutionItemForWorkflow(seWorkflowData, se.project)

                try {
                    newContext = createJobReferenceContext(
                            se,
                            exec,
                            executionContext,
                            jitem.args,
                            jitem.nodeFilter,
                            jitem.nodeKeepgoing,
                            jitem.nodeThreadcount,
                            jitem.nodeRankAttribute,
                            jitem.nodeRankOrderAscending,
                            node,
                            jitem.nodeIntersect,
                            jitem.importOptions,
                            true,
                            jitem.childNodes
                    )
                } catch (ExecutionServiceValidationException e) {
                    executionContext.getExecutionListener().log(0, "Option input was not valid for [${jitem.jobIdentifier}]: ${e.message}");
                    def msg = "Invalid options: ${e.errors.keySet()}"
                    result = createFailure(JobReferenceFailureReason.InvalidOptions, msg.toString())
                }

                def timeouttmp = '0'
                if(se.timeout){
                    if(se.timeout.contains('${')){
                        timeouttmp = DataContextUtils.replaceDataReferencesInString(se.timeout, newContext.dataContext)
                    }else{
                        timeouttmp = se.timeout
                    }
                }
                timeout = Sizes.parseTimeDuration(timeouttmp)
            }
        }

        if (null != result) {
            return result
        }

        ScheduledExecution.withTransaction {
            exec = Execution.get(execid as Long)
            executionReference = exec.asReference()
            refId = saveRefExecution(EXECUTION_RUNNING, null, se.uuid, exec.id)

            if (!(schedlist[0].successOnEmptyNodeFilter) && newContext.getNodes().getNodeNames().size() < 1) {
                String msg = "No nodes matched for the filters: " + newContext.getNodeSelector()
                executionContext.getExecutionListener().log(0, msg)
                saveRefExecution(EXECUTION_FAILED, refId)

                throw new StepException(msg, JobReferenceFailureReason.NoMatchedNodes)
            }
        }

        long startTime = System.currentTimeMillis()
        def wresult = metricService.withTimer(this.class.name, 'runJobReference') {
            WorkflowExecutionService wservice = executionContext.getFramework().getWorkflowExecutionService()

            def timeoutms = 1000 * timeout
            def shouldCheckTimeout = timeoutms > 0

            def executionLifecyclePluginConfigs = se ?
                                   executionLifecycleComponentService.getExecutionLifecyclePluginConfigSetForJob(se) :
                                   null
            def executionLifecyclePluginExecHandler = executionLifecycleComponentService.getExecutionHandler(executionLifecyclePluginConfigs, executionReference)

            //Execute beforeJobStarts lifecycle for the job reference step
            if (executionLifecyclePluginExecHandler != null) {
                ExecutionLifecycleStatus executionLifecycleStatus = executionLifecyclePluginExecHandler.beforeWorkflowIsSet(newContext, newExecItem).orElse(null)
                if(executionLifecycleStatus?.useNewValues){
                    newContext = executionLifecycleStatus.getExecutionContext()?:newContext

                    if(executionLifecycleStatus?.isUpdateWorkflowDataValues()){
                        newExecItem = executionLifecycleStatus.workflow
                    }
                }

            }

            Thread thread = new WorkflowExecutionServiceThread(
                    wservice,
                    newExecItem,
                    newContext,
                    null,
                    executionLifecyclePluginExecHandler
            )


            if(!exec.abortedby){
                thread.start()
                if (!jitem.ignoreNotifications) {
                    ScheduledExecution.withTransaction {
                        // Get a new object attached to the new session
                        def scheduledExecution = ScheduledExecution.get(id)
                        // Already resolved at the top of this method; passing it spares the
                        // notification path a query inside the transaction that spans its sends.
                        notificationService.asyncTriggerJobNotification('start', scheduledExecution.uuid,
                                [execution: exec, context: newContext, jobref: jitem.jobIdentifier,
                                 averageDuration: averageDuration])
                    }

                }
            }
            return executionUtilService.runRefJobWithTimer(thread, startTime, shouldCheckTimeout, timeoutms)

        }

        if (!wresult.result || !wresult.result.success || wresult.interrupt) {
            result = createFailure(JobReferenceFailureReason.JobFailed, "Job [${jitem.jobIdentifier}] failed")

        } else {
            result = createSuccess()
        }

        ScheduledExecution.withTransaction {
            def duration = System.currentTimeMillis() - startTime

            if (wresult.result) {
                def savedJobState = false
                if (!disableRefStats) {
                    updateJobRefScheduledExecStatistics(se.uuid, duration)
                }
                saveRefExecution(wresult.result.success ? EXECUTION_SUCCEEDED : EXECUTION_FAILED, refId)
            }

            Execution execution = Execution.get(execid as Long)


            def sucCount = 0
            def failedCount = 0
            if (wresult.result instanceof WorkflowExecutionResult) {
                WorkflowExecutionResult data = ((WorkflowExecutionResult) wresult.result)
                for (StepExecutionResult temp : data.getResultSet()) {
                    if (temp.success) {
                        sucCount++
                    } else {
                        failedCount++
                    }
                }
            }

            // Get a new object attached to the new session
            Map<String, String> data = ((WorkflowExecutionResult) wresult.result)?.getSharedContext()?.consolidate()?.getData(ContextView.global())
            if (data?.get("export")) {
                executionContext.getOutputContext().addOutput(ContextView.global(), "export", data.get("export"))
            }
            if(!jitem.ignoreNotifications) {
                def scheduledExecution = ScheduledExecution.get(id)

                long avgDurationThreshold = ExecutionJob.getNotifyAvgDurationThreshold(
                        scheduledExecution.notifyAvgDurationThreshold ?: "0",
                        averageDuration,
                        newContext.dataContext
                )
                if (avgDurationThreshold > 0 && duration > avgDurationThreshold) {
                    avgDurationExceeded(scheduledExecution.uuid, [
                            execution: execution,
                            context  : newContext,
                            jobref   : jitem.jobIdentifier,
                            export    : data,
                            // The historical average, not the trigger threshold, as in ExecutionJob.
                            averageDuration: averageDuration
                    ])
                }

                notificationService.asyncTriggerJobNotification(
                        wresult?.result.success ? 'success' : 'failure',
                        scheduledExecution.uuid,
                        [
                                execution : execution,
                                nodestatus: [succeeded: sucCount, failed: failedCount, total: newContext.getNodes().getNodeNames().size()],
                                context   : newContext,
                                jobref    : jitem.jobIdentifier,
                                export    : data,
                                // Already resolved at the top of this method; passing it spares the
                                // notification path a query inside the transaction that spans its sends.
                                averageDuration: averageDuration
                        ]
                )
            }

            result.sourceResult = wresult.result

        }

        return result
    }

    /**
     * Execute a subworkflow from the Step (only for Workflow Steps)
     * @param executionContext the execution context
     * @param runnerExecutionItem the runner execution item containing the subworkflow
     * @return StepExecutionResult with nested workflow output copied to the parent context
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    private def runSubworkflowExecutionItem(
            StepExecutionContext executionContext,
            SubWorkflowExecutionItem runnerExecutionItem,
            Closure createFailure,
            Closure createSuccess
    ) {
        def result

        // Get the subworkflow from the runner execution item
        WorkflowExecutionItem workflowItem = runnerExecutionItem.getSubWorkflow()

        if (!workflowItem) {
            def msg = "Runner execution item does not contain a subworkflow"
            executionContext.getExecutionListener().log(0, msg)
            return createFailure( StepFailureReason.ConfigurationFailure,msg)
        }

        try {

            // Start timing before the execution
            long startTime = System.currentTimeMillis()

            def wresult = metricService.withTimer(this.class.name, 'runRunnerWorkflow') {
                // Get the workflow execution service
                WorkflowExecutionService wservice = executionContext.getFramework().getWorkflowExecutionService()

                // Create and start the workflow execution thread
                Thread thread = new WorkflowExecutionServiceThread(
                        wservice,
                        workflowItem,
                        executionContext,
                        null,
                        null
                )

                thread.start()

                // Wait for the thread to complete (no timeout for runner workflows)
                return executionUtilService.runRefJobWithTimer(thread, startTime, false, 0)
            }

            copySubworkflowOutput(executionContext, wresult.result)

            // Process result after the workflow completes
            if (!wresult.result || !wresult.result.success || wresult.interrupt) {
                String errors = ""

                wresult.result.stepFailures.each { step, failure ->
                    errors += "Step ${step}: ${failure.failureMessage}\n"
                }

                result = createFailure(StepFailureReason.PluginFailed, errors)

            } else {
                result = createSuccess()
            }

            return result

        } catch (Exception e) {
            def msg = "Error executing runner workflow: ${e.message}"
            executionContext.getExecutionListener().log(0, msg)
            log.error(msg, e)
            throw new StepException(msg,StepFailureReason.Unknown)
        }
    }

    /**
     * Copies output produced by a nested workflow into the parent step output context.
     *
     * @param executionContext parent step execution context
     * @param workflowResult nested workflow result
     */
    private static void copySubworkflowOutput(
            StepExecutionContext executionContext,
            Object workflowResult
    ) {
        if (!(workflowResult instanceof WorkflowExecutionResult) || !executionContext.outputContext) {
            return
        }
        DataContext aggregateData = workflowResult.sharedContext?.getData(ContextView.global())
        aggregateData?.getData()?.each { String group, Map<String, String> values ->
            executionContext.outputContext.addOutput(group, values)
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    def saveRefExecution(String status, Long refId, String jobUuid = null, Long execId=null){
        return referencedExecutionDataProvider.updateOrCreateReference(refId, jobUuid, execId, status)
    }
    /**
     * Query for executions for the specified job
     * @param scheduledExecution the job
     * @param state status string
     * @param offset paging offset
     * @param max paging max
     * @return result map from {@link #queryExecutions(com.dtolabs.rundeck.app.support.ExecutionQuery, int, int)}
     */
    def queryJobExecutions(ScheduledExecution scheduledExecution,String state,int offset=0,int max=-1,boolean includeJobRef = false){
        def query=new ExecutionQuery()
        String jobProject = scheduledExecution.project
        query.jobIdListFilter=[scheduledExecution.uuid]
        query.includeJobRef = includeJobRef
        query.statusFilter=state
        query.projFilter=jobProject
        if(includeJobRef){
            query.execProjects = getAllowedProjects(jobProject, scheduledExecution.uuid)
        }
        return queryExecutions(query,offset,max)
    }

    List getAllowedProjects(String project, String jobUuid){
        AuthContext authContext = rundeckAuthContextProcessor.getAuthContextForSubjectAndProject(session.subject, project)
        def list = []
        if(project != null) {
            list = referencedExecutionDataProvider.executionProjectList(jobUuid)
        }
        def allowedProjects = []
        list.each { proj ->
            if(proj != project){
                if(!rundeckAuthContextProcessor.authorizeProjectResource(authContext, AuthConstants.RESOURCE_TYPE_EVENT, AuthConstants.ACTION_READ,
                        proj)){
                    log.debug('Cant read executions on project ' + proj)
                }else{
                    allowedProjects << proj
                }
            }else{
                allowedProjects << proj
            }
        }
        return allowedProjects

    }

    /**
     * Query executions
     * @param criteriaClosure criteriaClos
     * @param offset paging offset
     * @param max paging max
     * @return result map [total: int, result: List<Execution>]
     */
    def queryExecutions(Closure criteriaClos){
        def result = Execution.createCriteria().list(criteriaClos.curry(false))
        def total = Execution.createCriteria().count(criteriaClos.curry(true))
        return [result:result,total:total]
    }

  /** Persisted Execution properties accepted by {@link ExecutionQuery#sortBy}. */
  static final Map<String, String> EXECUTION_SORT_FIELDS = [
    id           : 'id',
    dateCompleted: 'dateCompleted',
    user         : 'user'
  ].asImmutable()

  /**
   * Builds the criteria ordering for an execution query. Supported sort fields are ordered in the
   * requested direction with id as tie-breaker; unsupported or absent fields keep the default
   * dateCompleted desc, id desc order.
   * @param query execution query providing sortBy and sortOrder
   * @return closure to be run with a criteria builder delegate
   */
  static Closure executionOrder(ExecutionQuery query) {
    String sortField = EXECUTION_SORT_FIELDS[query.sortBy]
    String sortDirection = query.sortOrder == 'ascending' ? 'asc' : 'desc'
    return {
      if (sortField) {
        order(sortField, sortDirection)
        if (sortField != 'id') {
          order('id', sortDirection)
        }
      } else {
        order('dateCompleted', 'desc')
        order('id', 'desc')  // Secondary sort by id for consistent pagination (faster than dateStarted)
      }
    }
  }

  /**
  * Query executions
  * @param query query
  * @param offset paging offset
  * @param max paging max
  * @return result map [total: int, result: List<Execution>]
  */
  def queryExecutions(ExecutionQuery query, int offset = 0, int max = -1) {

    // Standard Criteria-based query (original implementation)
    def jobQueryComponents = applicationContext.getBeansOfType(JobQuery)
    def criteriaClos = { isCount ->

      // Run main query criteria
      def queryCriteria = query.createCriteria(delegate, jobQueryComponents)
      queryCriteria()

      if (!isCount) {
        if (offset) {
          firstResult(offset)
        }
        if (max && max > 0) {
          maxResults(max)
        }
        and {
          Closure orderClos = executionOrder(query)
          orderClos.delegate = delegate
          orderClos()
        }
      }
    }

    def result = Execution.createCriteria().list(criteriaClos.curry(false))

    // Initialize total count
    def total = 0
    ExecutionCountCacheKey cacheKey = null
    def fromCache = false

    // Check cache first if enabled and query is cacheable
    // Queries with absolute date filters (without relative filters) are not cached
    def canCache = isExecutionCountCacheEnabled() && isCacheableQuery(query)
    
    if (canCache) {
        cacheKey = buildCountCacheKey(query)
        def cache = getExecutionCountCache()
        def cachedTotal = cache.getIfPresent(cacheKey)
        if (cachedTotal != null) {
            log.debug("ExecutionCount CACHE HIT: key=${cacheKey}, hash=${cacheKey.hashCode()}, count=${cachedTotal}, cacheSize=${cache.size()}")
            total = cachedTotal
            fromCache = true
        } else {
            log.debug("ExecutionCount CACHE MISS: key=${cacheKey}, hash=${cacheKey.hashCode()}, cacheSize=${cache.size()}")
        }
    } else {
        log.debug("ExecutionCount NOT CACHEABLE: cacheEnabled=${isExecutionCountCacheEnabled()}, isCacheable=${isCacheableQuery(query)}")
    }

    // If not from cache, determine the best count method
    if (!fromCache) {
        String countMethod = 'unknown'
        def startTime = System.currentTimeMillis()
        
        if (query.shouldUseUnionQuery() || canUseSimpleCount(query)) {
            // Use optimized HQL count from ExecutionQuery (handles both UNION and simple cases)
            countMethod = query.shouldUseUnionQuery() ? 'UNION' : 'SIMPLE_HQL'
            total = query.countExecutions()
        } else {
            // Standard criteria count (may include JOINs)
            countMethod = 'CRITERIA'
            total = Execution.createCriteria().count(criteriaClos.curry(true))
        }
        
        def elapsedMs = System.currentTimeMillis() - startTime
        log.debug("ExecutionCount QUERY: method=${countMethod}, count=${total}, elapsed=${elapsedMs}ms, canCache=${canCache}")

        // Store in cache if cacheable
        if (canCache && cacheKey) {
            getExecutionCountCache().put(cacheKey, total as Long)
            log.debug("ExecutionCount CACHED: key=${cacheKey}, count=${total}")
        }
    }


    // Edge case handling: Detect stale cached count and refresh if necessary
    // Only check if the total came from cache - otherwise it's already fresh
    if (fromCache) {
        def resultSize = result.size()
        boolean cacheIsStale = false

        if (resultSize > 0 && total < offset + resultSize) {
            // Cached total is lower than what we actually got - definitely stale
            log.debug("Stale cache detected: total ${total} < offset ${offset} + resultSize ${resultSize}")
            cacheIsStale = true
        } else if (resultSize == 0 && offset > 0 && total > offset) {
            // Empty result on a non-first page but cached total says there should be data
            log.debug("Stale cache detected: empty page at offset ${offset} but total is ${total}")
            cacheIsStale = true
        } else if (resultSize > 0 && resultSize < max && max > 0 && offset + resultSize < total) {
            // Got fewer results than max (partial page) but cached total says there's more
            log.debug("Stale cache detected: partial page with ${resultSize} results but total is ${total}")
            cacheIsStale = true
        }

        // If cache is stale, invalidate and get real count
        if (cacheIsStale) {
            log.debug("Refreshing stale cached count with real query")
            
            // Invalidate the stale cache entry using static method
            ExecutionCountCacheKey.invalidate(getExecutionCountCache(), cacheKey)
            
            // Get the real count using the same logic as the main count path
            if (query.shouldUseUnionQuery() || canUseSimpleCount(query)) {
                total = query.countExecutions()
            } else {
                total = Execution.createCriteria().count(criteriaClos.curry(true))
            }
            
            // Cache the fresh count
            getExecutionCountCache().put(cacheKey, total as Long)
        }
    }

    return [result: result, total: total]
  }

    /**
     * Check if this query can use simple count without JOINs.
     * Returns true if the optimization is enabled AND the query can be satisfied 
     * using only execution table columns.
     * 
     * Returns false if:
     *   - simpleCount.enabled config is false
     *   - Query has ILIKE filters (nodeFilter, optionFilter, adhocStringFilter)
     *   - Query requires JOIN with scheduled_execution
     * 
     * Filters that REQUIRE JOIN with scheduled_execution:
     *   - jobListFilter (job names)
     *   - jobFilter, jobExactFilter (job name patterns)
     *   - groupPath, groupPathExact (job group paths)
     *   - excludeJobListFilter, excludeJobIdListFilter (exclusions)
     *   - excludeGroupPath, excludeGroupPathExact (group exclusions)
     *   - excludeJobFilter, excludeJobExactFilter (job exclusions)
     *   - descFilter (job description)
     *   - adhoc=true/false (requires checking scheduledExecution IS NULL)
     * 
     * Filters that can use execution.job_uuid column (NO JOIN needed):
     *   - jobIdListFilter with UUID strings (not Long IDs)
     */
    boolean canUseSimpleCount(ExecutionQuery query) {
        // Check if simple count optimization is enabled
        if (!isSimpleCountEnabled()) {
            return false
        }

        // Filters that always require JOIN with scheduled_execution
        def joinRequiredFilters = ['jobListFilter', 'excludeJobListFilter', 'excludeJobIdListFilter',
                                   'jobFilter', 'jobExactFilter', 'groupPath', 'groupPathExact', 'descFilter',
                                   'excludeGroupPath', 'excludeGroupPathExact', 'excludeJobFilter', 'excludeJobExactFilter']

        // Check if any JOIN-required filters are set
        boolean hasJoinRequiredFilters = joinRequiredFilters.any { query[it] }
        if (hasJoinRequiredFilters) {
            return false
        }

        // adhoc filter requires checking scheduledExecution IS NULL/NOT NULL
        if (query.adhoc != null) {
            return false
        }

        // These filters require ILIKE queries that are only supported in the criteria-based count
        // (not yet implemented in the HQL countExecutions method)
        if (query.nodeFilter || query.optionFilter || query.adhocStringFilter) {
            return false
        }

        // jobIdListFilter can be handled without JOIN if all IDs are UUIDs (not Long IDs)
        // because we can filter on execution.job_uuid column directly
        if (query.jobIdListFilter) {
            // Check if any ID is a Long (legacy format) - these require JOIN
            boolean hasLongIds = query.jobIdListFilter.any { id ->
                try {
                    Long.valueOf(id.toString())
                    return true // It's a Long
                } catch (NumberFormatException e) {
                    return false // It's a UUID string
                }
            }
            if (hasLongIds) {
                return false // Long IDs require JOIN to scheduled_execution
            }
            // All IDs are UUIDs - can use execution.job_uuid column
        }

        return true
    }

    /**
     * Check if a query result can be cached.
     * 
     * Returns FALSE for:
     *   - Queries with absolute date filters not covered by relative filters
     *   - Queries with multiple job IDs (only single job ID is supported)
     * 
     * Returns TRUE for:
     *   - Queries with ONLY relative filters (recentFilter, olderFilter)
     *   - Queries without any date filters
     *   - Queries with 0 or 1 job ID filter
     */
    boolean isCacheableQuery(ExecutionQuery query) {
        // Check for multiple job IDs - not cacheable (cache key only supports single job)
        if (query.jobIdListFilter && query.jobIdListFilter.size() > 1) {
            log.debug("Query not cacheable: has multiple job IDs (${query.jobIdListFilter.size()})")
            return false
        }
        
        // Check for absolute date filters that are NOT covered by relative filters
        // recentFilter sets doendafterFilter, olderFilter sets doendbeforeFilter
        boolean hasUncoveredEndAfter = query.doendafterFilter && !query.recentFilter
        boolean hasUncoveredEndBefore = query.doendbeforeFilter && !query.olderFilter
        boolean hasStartFilters = query.dostartafterFilter || query.dostartbeforeFilter
        
        if (hasUncoveredEndAfter || hasUncoveredEndBefore || hasStartFilters) {
            log.debug("Query not cacheable: has absolute date filters not covered by relative filters")
            return false
        }
        
        return true
    }

    /**
     * Build a cache key for the count query based on query parameters.
     * Delegates to the static factory method on ExecutionCountCacheKey.
     * 
     * For RELATIVE time filters (recentFilter, olderFilter like "60d", "24h"):
     *   - Uses the relative filter string directly
     *   - This means all requests with same relative filter share the same cache entry
     * 
     * Only single job ID is supported in cache key. Multiple job IDs are handled by
     * isCacheableQuery() returning false.
     */
    ExecutionCountCacheKey buildCountCacheKey(ExecutionQuery query) {
        ExecutionCountCacheKey.fromQuery(query)
    }

  /**
     * Return statistics over a Query resultset.
     * @param query query
     * @return result map [total: long, duration: Map[average: double, max: long, min: long]]
     */
    def queryExecutionMetrics(ExecutionQuery query) {
        if(isSqlCompatible()){
            return queryExecutionMetricsByCriteria(query)
        } else {
            log.debug("Execution metrics query using local calculation")
            return queryExecutionMetricsOnMemory(query)
        }
    }

    /**
     * Convert a java.sql.Time from its hh:mm:ss form to number of milliseconds without TZ issues.
     * @param t
     * @return
     */
    static long sqlTimeToMillis(Time t) {
        if (t == null) return 0
        def arr = t.toString().split(":")
        return ((Long.parseLong(arr[0]) * 3600) + (Long.parseLong(arr[1]) * 60) + (Long.parseLong(arr[2]))) * 1000
    }

    boolean isH2Datasource() {
        try {
            def dataSource = applicationContext.getBean('dataSource', DataSource)
            return dataSource.getConnection().withCloseable { conn ->
                conn.metaData.databaseProductName == 'H2'
            }
        } catch (Exception ex) {
            log.debug("Unable to determine datasource type, assuming non-H2", ex)
            return false
        }
    }

    /**
     * Detects MySQL/MariaDB datasources, which require dedicated duration-sum SQL:
     * a plain {@code date_completed - date_started} projected as TIME overflows
     * MySQL's TIME range (max 838:59:59) once the aggregated duration across the
     * queried executions exceeds it.
     */
    boolean isMySqlDatasource() {
        try {
            def dataSource = applicationContext.getBean('dataSource', DataSource)
            return dataSource.getConnection().withCloseable { conn ->
                conn.metaData.databaseProductName in ['MySQL', 'MariaDB']
            }
        } catch (Exception ex) {
            log.debug("Unable to determine datasource type, assuming non-MySQL", ex)
            return false
        }
    }

    /**
     * Detects Oracle datasources. Oracle's {@code date - date} arithmetic produces an
     * INTERVAL DAY TO SECOND value; the Oracle JDBC driver's accessor for that type does
     * not implement {@code getTime()}, so projecting it as SQL TIME fails with
     * ORA-17004 ("Invalid column type"). Oracle needs both sides cast to DATE first,
     * turning the subtraction into classic date arithmetic (a NUMBER of fractional
     * days) that can be safely multiplied by 86400 for seconds.
     */
    boolean isOracleDatasource() {
        try {
            def dataSource = applicationContext.getBean('dataSource', DataSource)
            return dataSource.getConnection().withCloseable { conn ->
                conn.metaData.databaseProductName == 'Oracle'
            }
        } catch (Exception ex) {
            log.debug("Unable to determine datasource type, assuming non-Oracle", ex)
            return false
        }
    }

    /**
     * Detects Microsoft SQL Server datasources. SQL Server does not support subtracting
     * {@code datetime2} values (error 8117, "Operand data type datetime2 is invalid for
     * subtract operator"), so durations are computed with {@code DATEDIFF_BIG(MILLISECOND, ...) / 1000}.
     * This truncates to whole seconds like the other databases; {@code DATEDIFF(SECOND, ...)} counts second
     * boundaries crossed instead, so it can report up to a second more. DATEDIFF_BIG needs SQL Server 2016 or later.
     */
    boolean isSqlServerDatasource() {
        try {
            def dataSource = applicationContext.getBean('dataSource', DataSource)
            return dataSource.getConnection().withCloseable { conn ->
                conn.metaData.databaseProductName == 'Microsoft SQL Server'
            }
        } catch (Exception ex) {
            log.debug("Unable to determine datasource type, assuming non-SQL Server", ex)
            return false
        }
    }

    private boolean isSqlCompatible() {
        boolean isCompatible = false
        try {
            boolean isH2 = isH2Datasource()
            boolean isMySql = isMySqlDatasource()
            boolean isOracle = isOracleDatasource()
            boolean isSqlServer = isSqlServerDatasource()
            Execution.createCriteria().list(max:1) {
                projections {
                    if (isH2) {
                        sqlProjection 'DATEDIFF(\'SECOND\', date_started, date_completed) as durationSum', 'durationSum', StandardBasicTypes.LONG
                    } else if (isMySql) {
                        sqlProjection 'TIMESTAMPDIFF(SECOND, date_started, date_completed) as durationSum', 'durationSum', StandardBasicTypes.LONG
                    } else if (isOracle) {
                        sqlProjection 'round((CAST(date_completed AS DATE) - CAST(date_started AS DATE)) * 86400) as durationSum', 'durationSum', StandardBasicTypes.LONG
                    } else if (isSqlServer) {
                        sqlProjection 'DATEDIFF_BIG(MILLISECOND, date_started, date_completed) / 1000 as durationSum', 'durationSum', StandardBasicTypes.LONG
                    } else {
                        sqlProjection '(date_completed - date_started) as durationSum', 'durationSum', StandardBasicTypes.TIME
                    }
                }
            }
            isCompatible = true
        } catch (Exception ex) {
            log.debug("Execution metrics SQL compatibility check failed, falling back to in-memory metrics calculation", ex)
            isCompatible = false
        }
        return isCompatible
    }

    private def queryExecutionMetricsByCriteria(ExecutionQuery query){

        List<Closure> metricsCriterias = getCriteriaScenarios(query)
        def metricsData = [:]
        for (Closure c : metricsCriterias) {
            try {
                metricsData = Execution.createCriteria().get(c)
                log.debug("Resultset extracted.")
                break;
            } catch (Exception ignored) {
                log.debug("Cannot obtain resultset from criteria's function, attempting other criteria.")
            }
        }
        return metricsDataFromCriteriaResult(metricsData)

    }

    /**
     * Input map contains count: long, durationMax: Time, durationMin: Time, durationSum: Time
     * @param metricsData
     * @return
     */
    Map<String,Object> metricsDataFromCriteriaResult(Map<String,Object> metricsData) {

        def formattedMetrics = formatMetrics(metricsData)

        // Build response
        return [
            total   : formattedMetrics.totalCount,

            duration: [
                average: formattedMetrics.avgDuration,
                max    : formattedMetrics.maxDuration,
                min    : formattedMetrics.minDuration
            ],

            // Enhanced response with status counts and success rate
            succeeded: formattedMetrics.succeededCount,
            failed: formattedMetrics.failedCount,
            successRate: formattedMetrics.successRate
        ]

    }

    /**
     * Returns a list of criterias to be applied in runtime query to extract metric's resultset from db.
     *
     * Tha main goal is to support the query in all supported DB's, so each criteria will be
     * executed until it gets the result set and not an exception in 'queryExecutionMetricsByCriteria'.
     *
     * @param query - ExecutionQuery object
     *
     * */
    List<Closure> getCriteriaScenarios(ExecutionQuery query){
        def jobQueryComponents = applicationContext.getBeansOfType(JobQuery)

        if (isH2Datasource()) {
            def metricCriteriaH2 = {
                def baseQueryCriteria = query.createCriteria(delegate, jobQueryComponents)
                baseQueryCriteria()
                resultTransformer(CriteriaSpecification.ALIAS_TO_ENTITY_MAP)
                projections {
                    rowCount("count")
                    sqlProjection 'sum(DATEDIFF(\'SECOND\', date_started, date_completed)) as durationSum',
                            'durationSum', StandardBasicTypes.LONG
                    sqlProjection 'min(DATEDIFF(\'SECOND\', date_started, date_completed)) as durationMin',
                            'durationMin', StandardBasicTypes.LONG
                    sqlProjection 'max(DATEDIFF(\'SECOND\', date_started, date_completed)) as durationMax',
                            'durationMax', StandardBasicTypes.LONG
                    sqlProjection 'sum(case when status = \'succeeded\' then 1 else 0 end) as succeededCount',
                            'succeededCount', StandardBasicTypes.LONG
                    sqlProjection 'sum(case when status in (\'failed\', \'failed-with-retry\', \'timedout\') then 1 else 0 end) as failedCount',
                            'failedCount', StandardBasicTypes.LONG
                }
            }
            return Arrays.asList(metricCriteriaH2)
        }

        if (isMySqlDatasource()) {
            def metricCriteriaMySql = {
                def baseQueryCriteria = query.createCriteria(delegate, jobQueryComponents)
                baseQueryCriteria()
                resultTransformer(CriteriaSpecification.ALIAS_TO_ENTITY_MAP)
                projections {
                    rowCount("count")
                    sqlProjection 'sum(TIMESTAMPDIFF(SECOND, date_started, date_completed)) as durationSum',
                            'durationSum', StandardBasicTypes.LONG
                    sqlProjection 'min(TIMESTAMPDIFF(SECOND, date_started, date_completed)) as durationMin',
                            'durationMin', StandardBasicTypes.LONG
                    sqlProjection 'max(TIMESTAMPDIFF(SECOND, date_started, date_completed)) as durationMax',
                            'durationMax', StandardBasicTypes.LONG
                    sqlProjection 'sum(case when status = \'succeeded\' then 1 else 0 end) as succeededCount',
                            'succeededCount', StandardBasicTypes.LONG
                    sqlProjection 'sum(case when status in (\'failed\', \'failed-with-retry\', \'timedout\') then 1 else 0 end) as failedCount',
                            'failedCount', StandardBasicTypes.LONG
                }
            }
            return Arrays.asList(metricCriteriaMySql)
        }

        if (isOracleDatasource()) {
            // Oracle: date_completed/date_started are TIMESTAMP columns, so a plain subtraction
            // yields an INTERVAL DAY TO SECOND (whose JDBC accessor doesn't support getLong()).
            // Casting both sides to DATE forces classic Oracle date arithmetic, which returns a
            // NUMBER of fractional days; multiply by 86400 for integer seconds.
            def metricCriteriaOracle = {
                def baseQueryCriteria = query.createCriteria(delegate, jobQueryComponents)
                baseQueryCriteria()
                resultTransformer(CriteriaSpecification.ALIAS_TO_ENTITY_MAP)
                projections {
                    rowCount("count")
                    sqlProjection 'sum(round((CAST(date_completed AS DATE) - CAST(date_started AS DATE)) * 86400)) as durationSum',
                            'durationSum', StandardBasicTypes.LONG
                    sqlProjection 'min(round((CAST(date_completed AS DATE) - CAST(date_started AS DATE)) * 86400)) as durationMin',
                            'durationMin', StandardBasicTypes.LONG
                    sqlProjection 'max(round((CAST(date_completed AS DATE) - CAST(date_started AS DATE)) * 86400)) as durationMax',
                            'durationMax', StandardBasicTypes.LONG
                    sqlProjection 'sum(case when status = \'succeeded\' then 1 else 0 end) as succeededCount',
                            'succeededCount', StandardBasicTypes.LONG
                    sqlProjection 'sum(case when status in (\'failed\', \'failed-with-retry\', \'timedout\') then 1 else 0 end) as failedCount',
                            'failedCount', StandardBasicTypes.LONG
                }
            }
            return Arrays.asList(metricCriteriaOracle)
        }

        if (isSqlServerDatasource()) {
            // SQL Server: datetime2 values cannot be subtracted. DATEDIFF_BIG in milliseconds divided by 1000
            // truncates to whole seconds like the other databases, and returns BIGINT so the sum cannot overflow.
            def metricCriteriaSqlServer = {
                def baseQueryCriteria = query.createCriteria(delegate, jobQueryComponents)
                baseQueryCriteria()
                resultTransformer(CriteriaSpecification.ALIAS_TO_ENTITY_MAP)
                projections {
                    rowCount("count")
                    sqlProjection 'sum(DATEDIFF_BIG(MILLISECOND, date_started, date_completed) / 1000) as durationSum',
                            'durationSum', StandardBasicTypes.LONG
                    sqlProjection 'min(DATEDIFF_BIG(MILLISECOND, date_started, date_completed) / 1000) as durationMin',
                            'durationMin', StandardBasicTypes.LONG
                    sqlProjection 'max(DATEDIFF_BIG(MILLISECOND, date_started, date_completed) / 1000) as durationMax',
                            'durationMax', StandardBasicTypes.LONG
                    sqlProjection 'sum(case when status = \'succeeded\' then 1 else 0 end) as succeededCount',
                            'succeededCount', StandardBasicTypes.LONG
                    sqlProjection 'sum(case when status in (\'failed\', \'failed-with-retry\', \'timedout\') then 1 else 0 end) as failedCount',
                            'failedCount', StandardBasicTypes.LONG
                }
            }
            return Arrays.asList(metricCriteriaSqlServer)
        }

        def metricCriteriaB = {
            // Run main query criteria
            def baseQueryCriteria = query.createCriteria(delegate, jobQueryComponents)
            baseQueryCriteria()

            resultTransformer(CriteriaSpecification.ALIAS_TO_ENTITY_MAP)
            projections {

                rowCount("count")
                sqlProjection 'sum(extract(EPOCH from (date_completed - date_started))) as durationSum',
                        'durationSum',
                        StandardBasicTypes.LONG
                sqlProjection 'min(extract(EPOCH from (date_completed - date_started))) as durationMin',
                        'durationMin',
                        StandardBasicTypes.LONG
                sqlProjection 'max(extract(EPOCH from (date_completed - date_started))) as durationMax',
                        'durationMax',
                        StandardBasicTypes.LONG

                // Zero-overhead status count projections
                sqlProjection 'sum(case when status = \'succeeded\' then 1 else 0 end) as succeededCount',
                        'succeededCount',
                        StandardBasicTypes.LONG
                sqlProjection 'sum(case when status in (\'failed\', \'failed-with-retry\', \'timedout\') then 1 else 0 end) as failedCount',
                        'failedCount',
                        StandardBasicTypes.LONG
            }
        }
        return Arrays.asList(metricCriteriaB)
    }

    /**
     * Apply format according to the format of query's result.
     *
     * @param metricsData - resultset extracted from the db.
     *
     * */
    private Map<String,Object> formatMetrics(Map<String,Object> metricsData){

        def totalCount = metricsData?.count ? metricsData.count : 0
        def maxDuration = metricsData?.durationMax ? metricsData.durationMax : 0
        def minDuration = metricsData?.durationMin ? metricsData.durationMin : 0
        def durationSum = metricsData?.durationSum ? metricsData.durationSum : 0

        // Extract status counts
        def succeededCount = metricsData?.succeededCount ? metricsData.succeededCount : 0
        def failedCount = metricsData?.failedCount ? metricsData.failedCount : 0

        def avgDuration
        def maxDurationToMillis
        def minDurationToMillis
        // Check the raw values: the defaults above turn a 0 duration, or null when no matched execution has
        // completed, into Integer 0, which is neither a number of seconds nor a java.sql.Time.
        boolean timeDurations = [metricsData?.durationMax, metricsData?.durationMin, metricsData?.durationSum].any {
            it instanceof Time
        }
        if (!timeDurations) {
            // Durations are numbers of seconds. Convert them directly: converting them through java.sql.Time
            // depends on the JVM time zone and wraps at 24 hours.
            long sumMillis = secondsToMillis(metricsData?.durationSum)
            avgDuration = totalCount != 0 ? (sumMillis / totalCount) : 0
            maxDurationToMillis = secondsToMillis(metricsData?.durationMax)
            minDurationToMillis = secondsToMillis(metricsData?.durationMin)
        } else {
            avgDuration = totalCount != 0 ? (durationSum.getTime() / totalCount) : 0
            maxDurationToMillis = maxDuration != 0 ? sqlTimeToMillis(maxDuration) : 0
            minDurationToMillis = minDuration != 0 ? sqlTimeToMillis(minDuration) : 0
        }

        // Calculate success rate
        def successRate = totalCount != 0 ? (succeededCount / totalCount * 100).round(1) : 0

        return [
                totalCount: totalCount,
                maxDuration: maxDurationToMillis,
                minDuration: minDurationToMillis,
                avgDuration: avgDuration,
                succeededCount: succeededCount,
                failedCount: failedCount,
                successRate: successRate
        ]

    }

    /**
     * Convert a duration in seconds, as returned by the database specific metrics queries, to milliseconds
     *
     * @param seconds - Number : The result of the query, or null
     * @return the duration in milliseconds, 0 if null
     *
     * */
    @CompileStatic
    private static long secondsToMillis(Object seconds){
        return seconds != null ? ((Number) seconds).longValue() * 1000L : 0L
    }

    private def queryExecutionMetricsOnMemory(ExecutionQuery query){
        def jobQueryComponents = applicationContext.getBeansOfType(JobQuery)
        def metricCriteria2 = {
            def baseQueryCriteria = query.createCriteria(delegate, jobQueryComponents)
            baseQueryCriteria()
            resultTransformer(CriteriaSpecification.ALIAS_TO_ENTITY_MAP)
            projections {
                property("dateStarted","dateStarted")
                property("dateCompleted","dateCompleted")
                property("status","status")  // Add status for in-memory calculation
            }
        }
        List<Map<String, Timestamp>> result =  Execution.createCriteria().list(metricCriteria2)
        return metricsDataFromProjectionResult(result)
    }

    /**
     * input: List of Map containing keys dateCompleted, dateStarted, and status
     * @param result
     * @return
     */
    Map<String,Object> metricsDataFromProjectionResult(List<Map<String, Object>> result) {
        // Initialize status counters
        def succeededCount = 0
        def failedCount = 0

        List<Long> timeSpent = result?.collect { Map<String, Object> dataResult ->
            // Count status during existing iteration (zero overhead)
            def status = dataResult.status
            if (status == 'succeeded') {
                succeededCount++
            } else if (status in ['failed', 'failed-with-retry', 'timedout']) {
                failedCount++
            }

            if( dataResult.dateCompleted != null ){
                return dataResult.dateCompleted.getTime() - dataResult.dateStarted.getTime()
            }
            return null // null if there are running execs (date_completed == null)
        }
        def timeSpentWithoutRunningExecs = timeSpent
                .stream()
                .filter {it -> it != null}
                .collect(Collectors.toList())
        def totalCount = result?.size()
        Long maxDuration = timeSpentWithoutRunningExecs?.max()
        Long minDuration = timeSpentWithoutRunningExecs?.min()
        double avgDuration = totalCount != 0 ? ((timeSpentWithoutRunningExecs?.sum() ?: 0) / totalCount) : 0

        // Calculate success rate
        def successRate = totalCount != 0 ? (succeededCount / totalCount * 100).round(1) : 0

        return  [
            total   : totalCount,

            duration: [
                average: avgDuration,
                max    : maxDuration,
                min    : minDuration
            ],

            // Enhanced response with status counts and success rate
            succeeded: succeededCount,
            failed: failedCount,
            successRate: successRate
        ]
    }


    /**
     * Execute the node step, the executionItem is expected to be a {@link JobExecutionItem} to execute a Job reference
     * as a node step on a single node.
     * @param executionContext
     * @param executionItem
     * @return
     * @throws StepException
     */
    @Override
    // Suspends the class-level transaction for as long as the referenced job runs.
    //
    // @NotTransactional does not do this: it only keeps the method from starting a transaction of
    // its own, so the method ran inside the caller's, and a thread dump during a job reference shows
    // GrailsTransactionTemplate beneath it for the whole child execution.
    // A job reference to a 12-minute job therefore held one transaction, idle, for 12 minutes; the
    // connection does not survive that where the database or a proxy reaps idle sessions, and the
    // execution failed at the end with "Could not commit Hibernate transaction" -- after the
    // referenced job had already succeeded.
    //
    // NOT_SUPPORTED is what executeWorkflowStep already uses for the same reason, and it suspends
    // correctly, which is why job references as a plain step were unaffected.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    NodeStepResult executeNodeStep(StepExecutionContext executionContext, NodeStepExecutionItem executionItem,
                                   INodeEntry node) throws NodeStepException {
        if (!(executionItem instanceof JobExecutionItem)) {
            throw new IllegalArgumentException("Unsupported item type: " + executionItem.getClass().getName());
        }
        def createFailure= { FailureReason reason, String msg ->
            return NodeExecutorResultImpl.createFailure(reason, msg, node)
        }
        def createSuccess={
            return NodeExecutorResultImpl.createSuccess(node)
        }
        JobExecutionItem jitem = (JobExecutionItem) executionItem
        //don't override node filters, to allow option inputs to be used in the filters
        return runJobRefExecutionItem(executionContext, jitem, createFailure, createSuccess, node)
    }

    /**
     * Tidy up ThreadLocal instances on shutdown.
     */
    @PreDestroy
    public void onShutdownCleanUp() {
        ISO_8601_DATE_FORMAT_WITH_MS_XXX.remove()
        ISO_8601_DATE_FORMAT_XXX.remove()
        ISO_8601_DATE_FORMAT_WITH_MS.remove()
        ISO_8601_DATE_FORMAT.remove()
    }



    void avgDurationExceeded(schedUuid, Map content){
        notificationService.asyncTriggerJobNotification('avgduration', schedUuid, content)
    }

    List<PluginConfiguration> getGlobalPluginConfigurations(String project){
        def list = []

        // framework.globalfilter.* properties come from framework.properties
        def fwProps = frameworkService.getFrameworkPropertiesMap()
        def fwPlugins = fwProps ? ProjectNodeSupport.listPluginConfigurations(
                fwProps,
                'framework.globalfilter',
                ServiceNameConstants.LogFilter,
                true
        ) : []

        // project.globalfilter.* properties come from project properties
        def projProps = frameworkService.getProjectProperties(project)
        def projPlugins = projProps ? ProjectNodeSupport.listPluginConfigurations(
                projProps,
                'project.globalfilter',
                ServiceNameConstants.LogFilter,
                true
        ) : []
        list = list + projPlugins
        list = list + fwPlugins

        return list
    }

    /**
     * Process the beforeJobExecution event for existing Job Lifecycle Components
     * @param scheduledExecution The Job
     * @param optparams Option parameters
     * @param props Execution properties
     * @param authContext Authentication Context
     * @return JobLifecycleStatus object with process result.
     */
    JobLifecycleStatus checkBeforeJobExecution(ScheduledExecution scheduledExecution, optparams, props, authContext) {

        INodeSet nodes = scheduledExecutionService.getNodes(scheduledExecution, props.filter, authContext, new HashSet<String>([AuthConstants.ACTION_READ, AuthConstants.ACTION_RUN]))
        def nodeFilter = props.filter ? props.filter : scheduledExecution.asFilter()
        JobPreExecutionEventImpl event = new JobPreExecutionEventImpl(
            scheduledExecution.jobName,
            scheduledExecution.uuid,
            props.project,
            props.user,
            scheduledExecution.jobOptionsSet(),
            optparams,
            nodeFilter,
            nodes,
            props.extraMetadataMap)

        try {
            return jobLifecycleComponentService.beforeJobExecution(scheduledExecution.project, event)
        } catch(JobLifecycleComponentException e) {
            log.warn("Suppressed. beforeJobExecution check failure: " + e.getMessage())
            log.debug("beforeJobExecution check failure: " + e.getMessage(), e)
            def jobEventStatus = new JobEventStatusImpl(
                    successful: false,
                    eventType: event.getClass(),
                    optionsValues: event.optionsValues,
                    errorMessage: e.getMessage()
            )
            JobLifecycleComponentService.mergeEvent(jobEventStatus, event)
            return jobEventStatus
        }

    }

    def getEffectiveSuccessNodeList(Execution e){
        def modifiedSuccessNodeList = []
        if(e.succeededNodeList) {
            List<String> successNodeList = e.succeededNodeList?.split(',')
            def nodeSummary = workflowService.requestStateSummary(e, successNodeList)
            if(nodeSummary) {
                successNodeList.each { node ->
                    if (nodeSummary.workflowState.nodeSummaries[node]?.summaryState == 'SUCCEEDED') {
                        modifiedSuccessNodeList.add(node)
                    }
                }
            }
        }
        modifiedSuccessNodeList
    }

    def createMissedExecution(ScheduledExecution scheduledExecution, String scheduledServer, Date misfireTime) {
        Execution missed = new Execution()
        missed.scheduledExecution = scheduledExecution
        missed.dateStarted = misfireTime
        missed.dateCompleted = new Date()
        missed.project = scheduledExecution.project
        missed.user = scheduledExecution.user
        missed.userRoleList = scheduledExecution.userRoleList
        missed.serverNodeUUID = scheduledServer
        missed.setWorkflowData(new WorkflowDataImpl())
        missed.status = 'missed'
        missed.save()

        execReportDataProvider.saveReport(ExecReportUtil.buildSaveReportRequest(missed, scheduledExecution))

        if(scheduledExecution.notifications) {
            AuthContext authContext = rundeckAuthContextProcessor.
                    getAuthContextForUserAndRolesAndProject(
                            scheduledExecution.user,
                            scheduledExecution.userRoles,
                            scheduledExecution.project
                    )
            def contextBuilder = ExecutionContextImpl.builder()
            contextBuilder.with {
                storageTree(storageService.storageTreeWithContext(authContext))
                framework(frameworkService.rundeckFramework)
                frameworkProject(scheduledExecution.project)
                workflowData(scheduledExecution.getWorkflowData())
            }
            contextBuilder.authContext(authContext)
            Map content = [execution: missed, context: contextBuilder.build()]
            String jobUuid = scheduledExecution.uuid
            // The misfire checker runs this inside one transaction for every misfired trigger, and the
            // send can wait on SMTP and HTTP with retries. Deliver once that transaction has committed,
            // so the missed execution is visible to the notification, and on another thread, so no
            // database connection is held while it waits.
            ScheduledExecutionService.afterCommit {
                Promises.task {
                    notificationService.asyncTriggerJobNotification('failure', jobUuid, content)
                }
            }
        }
    }

    @Override
    List<SysConfigProp> getSystemConfigProps() {
        [
                SystemConfig.builder().with {
                    key "rundeck.executionDailyMetrics.enabled"
                    description "Enable Daily Execution Metrics Collection"
                    defaultValue "false"
                    required false
                    datatype "Boolean"
                    visibility 'Advanced'
                    category 'Execution'
                    authRequired("app_admin")
                    build()
                },
                SystemConfig.builder().with {
                    key "rundeck.api.executionQueryConfig.countPerformance.enabled"
                    description "Enable query performance for counting total executions in API execution queries"
                    defaultValue "false"
                    required false
                    datatype "Boolean"
                    visibility 'Advanced'
                    category 'API'
                    authRequired("app_admin")
                    build()
                },
                SystemConfig.builder().with {
                    key "rundeck.api.executionQueryConfig.countCache.enabled"
                    description "Enable cache for counting total executions in API execution queries"
                    defaultValue "false"
                    required false
                    datatype "Boolean"
                    visibility 'Advanced'
                    category 'API'
                    authRequired("app_admin")
                    build()
                },
                SystemConfig.builder().with {
                    key "rundeck.api.executionQueryConfig.countCache.ttl"
                    description "Time-to-live (TTL) in seconds for cached execution count entries in API execution queries"
                    defaultValue "30"
                    required false
                    datatype "Integer"
                    visibility 'Advanced'
                    category 'API'
                    authRequired("app_admin")
                    build()
                },
                SystemConfig.builder().with {
                    key AppConstants.SYSTEM_OPTION_INPUT_DEFAULT_PATTERN_KEY
                    description "Default allowlist regular expression applied to job option values that do not define their own validation regex. When set, an option value must fully match this pattern or the execution is rejected. Leave blank to disable. Overridden per-project by 'project.option.input.validation.default.pattern'."
                    defaultValue ""
                    required false
                    datatype "String"
                    visibility 'Advanced'
                    category 'Execution'
                    authRequired("app_admin")
                    build()
                },
                SystemConfig.builder().with {
                    key AppConstants.SYSTEM_REJECT_UNDECLARED_OPTIONS_KEY
                    description "Security control (opt-in; default off). When enabled, an execution that provides options not defined on the job is created and then failed at start. Left off by default so undeclared options pass through, preserving the current behavior."
                    defaultValue "false"
                    required false
                    datatype "Boolean"
                    visibility 'Advanced'
                    category 'Execution'
                    authRequired("app_admin")
                    build()
                },
                SystemConfig.builder().with {
                    key AppConstants.SYSTEM_SSH_EXPORT_QUOTING_KEY
                    description "Security control (opt-in; default off). When enabled, values exported to remote nodes via the node's ssh-variable-export-pattern are POSIX shell-quoted, preventing command injection through option values. Left off by default to preserve the current behavior. Note: when enabling, node export patterns should reference {value} without surrounding quotes."
                    defaultValue "false"
                    required false
                    datatype "Boolean"
                    visibility 'Advanced'
                    category 'Execution'
                    authRequired("app_admin")
                    build()
                },
        ] as List<SysConfigProp>
    }
}
