package rundeckapp

import com.codahale.metrics.MetricFilter
import com.codahale.metrics.MetricRegistry
import com.codahale.metrics.health.HealthCheck
import com.codahale.metrics.health.HealthCheckRegistry
import com.dtolabs.launcher.Setup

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
import com.dtolabs.rundeck.app.api.ApiMarshallerRegistrar
import com.dtolabs.rundeck.core.Constants
import com.dtolabs.rundeck.core.VersionConstants
import com.dtolabs.rundeck.core.config.Features
import com.dtolabs.rundeck.core.utils.ThreadBoundOutputStream
import com.dtolabs.rundeck.util.quartz.MetricsSchedulerListener
import com.fasterxml.jackson.databind.ObjectMapper
import grails.converters.JSON
import grails.events.bus.EventBus
import grails.plugin.springsecurity.SecurityFilterPosition
import grails.plugin.springsecurity.SpringSecurityUtils
import grails.util.Environment
import groovy.sql.Sql
import org.rundeck.app.AppConstants
import org.grails.plugins.metricsweb.CallableGauge
import org.quartz.Scheduler
import org.rundeck.security.RealmPropertiesWeakFormatScanner
import rundeck.services.LogFileStorageService
import rundeck.services.feature.FeatureService
import rundeckapp.cli.CommandLineSetup
import webhooks.Webhook

import jakarta.servlet.ServletContext
import java.nio.charset.Charset
import java.text.SimpleDateFormat

class BootStrap {

    def grailsApplication
    def scheduledExecutionService
    def executionService
    def executionUtilService
    def frameworkService
    def workflowService
    def logFileStorageService
    def reportService
    def configurationService
    def fileUploadService
    def filterInterceptor
    Scheduler quartzScheduler
    MetricRegistry metricRegistry
    def messageSource
    def scmService
    HealthCheckRegistry healthCheckRegistry
    def dataSource
    ApiMarshallerRegistrar apiMarshallerRegistrar
    def authenticationManager
    def EventBus grailsEventBus
    def configStorageService
    FeatureService featureService
    ServletContext servletContext  // Injected in Grails 7 instead of passed as parameter

    def timer(String name,Closure clos){
        long bstart=System.currentTimeMillis()
        log.debug("BEGIN: ${name}")
        def res=clos()
        log.debug("${name} in ${System.currentTimeMillis()-bstart}ms")
        return res
    }

    def init = {
        // Marshal enums to "STRING" instead of {"enumType":"com.package.MyEnum", "name":"OBJECT"}
        JSON.registerObjectMarshaller(Enum, { Enum e -> e.toString() })

        // Grails 7: Register custom JSON marshallers for Plugin configuration objects
        // Property and Description objects from core module cannot be serialized by default 
        // JSON converter due to Java module encapsulation. These marshallers extract public 
        // interface fields and handle recursive serialization.
        // See Pattern #25 in GRAILS7_MIGRATION_NOTES.md
        
        // Property marshaller (used by Description marshaller for properties array)
        JSON.registerObjectMarshaller(com.dtolabs.rundeck.core.plugins.configuration.Property) { 
            com.dtolabs.rundeck.core.plugins.configuration.Property prop ->
            return [
                name: prop.name,
                title: prop.title,
                description: prop.description,
                type: prop.type?.toString(),
                required: prop.required,
                defaultValue: prop.defaultValue,
                selectValues: prop.selectValues,
                selectLabels: prop.selectLabels,
                scope: prop.scope?.toString(),
                renderingOptions: prop.renderingOptions,
                blankIfUnexpandable: prop.blankIfUnexpandable
            ]
        }
        
        // Description marshaller (automatically uses Property marshaller for nested properties)
        JSON.registerObjectMarshaller(com.dtolabs.rundeck.core.plugins.configuration.Description) {
            com.dtolabs.rundeck.core.plugins.configuration.Description desc ->
            return [
                name: desc.name,
                title: desc.title,
                description: desc.description,
                properties: desc.properties  // Property marshaller handles this automatically
            ]
        }

        //setup profiler logging
        if(!(grailsApplication.config.getProperty("grails.profiler.disable", Boolean.class, false)) && grailsApplication.mainContext.profilerLog) {
            //re-enable log output for profiler info, which is disabled by miniprofiler
            grailsApplication.mainContext.profilerLog.appenderNames = ["loggingAppender", 'miniProfilerAppender']
        }
        long bstart=System.currentTimeMillis()
        apiMarshallerRegistrar.registerApiMarshallers()
        //version info
        servletContext.setAttribute("version.build",VersionConstants.BUILD)
        servletContext.setAttribute("version.date",VersionConstants.DATE)
        servletContext.setAttribute("version.date_string",VersionConstants.DATE_STRING)
        def shortBuildDate = new SimpleDateFormat("yyyy-MM-dd").format(VersionConstants.DATE)
        servletContext.setAttribute("version.date_short", shortBuildDate)
        servletContext.setAttribute("version.number",VersionConstants.VERSION)
        servletContext.setAttribute("version.ident",VersionConstants.VERSION_IDENT)
        def appname=messageSource.getMessage('main.app.name',null,'',null) ?: messageSource.getMessage('main.app.default.name',null,'',null) ?: 'Rundeck'

        servletContext.setAttribute("app.ident",grailsApplication.metadata.getProperty('build.ident', String, null))
        log.info("Starting ${appname} ${servletContext.getAttribute('app.ident')} ($shortBuildDate) ...")
        if(Boolean.getBoolean('rundeck.bootstrap.build.info')){
            // grails.util.Metadata no longer implements Map (R12), so it cannot be iterated: findAll
            // fell through to the Object variant and handed the closure the Metadata itself, failing
            // with "No such property: key for class: grails.util.Metadata" and killing startup. There
            // is no key-enumeration API left, and these are the only keys build.gradle writes, so they
            // are looked up by name like every other metadata read in this codebase.
            def buildInfo = [
                    'build.core.git.description',
                    'build.core.git.commit',
                    'build.core.git.branch',
            ].collectEntries { String k ->
                [(k): grailsApplication.metadata.getProperty(k, String, null)]
            }.findAll { it.value != null }
            log.info("${appname} Build: ${buildInfo}")
        }
        /*filterInterceptor.handlers.sort { FilterToHandlerAdapter handler1,
                                          FilterToHandlerAdapter handler2 ->
            FilterConfig filter1 = handler1.filterConfig
            FilterConfig filter2 = handler2.filterConfig
            filter1.name <=> filter2.name
        }*/

        def String rdeckBase
        if(!grailsApplication.config.getProperty("rdeck.base",String.class)){
            //look for system property
            rdeckBase=System.getProperty('rdeck.base')
            log.info("using rdeck.base system property: ${rdeckBase}");
            def newconf= new ConfigObject()
            newconf.rdeck.base = rdeckBase
            grailsApplication.config.merge(newconf)
        }else{
            rdeckBase=grailsApplication.config.getProperty("rdeck.base",String.class)
            log.info("using rdeck.base config property: ${rdeckBase}");
        }
        def serverLibextDir = grailsApplication.config.getProperty("rundeck.server.plugins.dir",String.class, "${rdeckBase}/libext")
        File pluginsDir = new File(serverLibextDir)
        def clusterMode = false
        def serverNodeUUID = null
        def canApplyServerUpdates = true
        if (Environment.getCurrent()!=Environment.TEST) {
            if (!rdeckBase) {
                throw new RuntimeException("config file did not contain property: rdeck.base")
            }
            servletContext.setAttribute("RDECK_BASE", rdeckBase)

            File basedir = new File(rdeckBase)
            if (!basedir.isDirectory()) {
                basedir.mkdir()
            }
            //see if initialization system property is set
            def configDir = Constants.getFrameworkConfigDir(rdeckBase)
            File fprops = new File(configDir, "framework.properties")
            boolean isFirstRun=false
            if (!fprops.exists()) {
                isFirstRun=true
                log.info("Performing rundeck first-run initialization...")
                //setup the base dir
                Setup setup = new Setup()
                setup.getParameters().setBaseDir(basedir.getAbsolutePath())
                //determine hostname and port from grails config if available
                String hostname
                String port
                if (grailsApplication.config.getProperty("grails.serverURL", String.class)) {
                    URL url = new URL(grailsApplication.config.getProperty("grails.serverURL",String.class))
                    hostname = url.getHost()
                    port = url.getPort().toString()
                    def urlstr = url.toExternalForm().replaceAll('/+$', '')
                    setup.getParameters().properties["framework.server.url"] = urlstr
                    setup.getParameters().properties["framework.rundeck.url"] = urlstr
                } else {
                    //determine hostname
                    hostname = InetAddress.getLocalHost().getHostName()
                    if (hostname =~ /^[\d\.]+$/) {
                        hostname = "localhost"
                    }
                    port = "4440"
                }
                setup.getParameters().properties["rundeck.server.uuid"] = System.getenv("RUNDECK_SERVER_UUID") ?: System.getProperty("rundeck.server.uuid",UUID.randomUUID().toString())
                setup.getParameters().setServerName(hostname)
                setup.getParameters().properties["framework.server.port"] = port

                setup.performSetup()
                log.info("Rundeck initialization complete.")
            }
            if (!fprops.exists()) {
                throw new RuntimeException("framework configuration file not found: " + fprops.getAbsolutePath())
            }
            InputStream is = new FileInputStream(fprops);
            Properties properties = new Properties()
            try {
                properties.load(is)
            } finally {
                if (null != is) {
                    is.close()
                }
            }

            Properties props2 = com.dtolabs.rundeck.core.utils.PropertyUtil.expand(properties)
            servletContext.setAttribute("FRAMEWORK_PROPERTIES", props2)
            log.info("loaded configuration: " + fprops.getAbsolutePath())

            String nodeName = properties.getProperty("framework.server.name")
            if (!nodeName) {
                throw new RuntimeException("Expected 'framework.server.name' in framework.properties: Not found")
            }
            servletContext.setAttribute("FRAMEWORK_NODE", nodeName)
            //check cluster mode
            clusterMode = grailsApplication.config.getProperty("rundeck.clusterMode.enabled", Boolean.class, false)
            servletContext.setAttribute("CLUSTER_MODE_ENABLED", Boolean.toString(clusterMode))
            if (clusterMode) {
                serverNodeUUID = properties.getProperty("rundeck.server.uuid")
                if (!serverNodeUUID) {
                    throw new RuntimeException("Cluster mode: rundeck.clusterMode.enabled is set to 'true', but " +
                            "'rundeck.server.uuid' not found in framework.properties")
                }
                try {
                    UUID.fromString(serverNodeUUID)
                } catch (IllegalArgumentException e) {
                    throw new RuntimeException("Cluster mode: 'rundeck.server.uuid' in framework.properties was not " +
                            "a valid UUID: ${serverNodeUUID}. ")
                }
                servletContext.setAttribute("SERVER_UUID", serverNodeUUID)
                log.warn("Cluster mode enabled, this server's UUID: ${serverNodeUUID}")

                String primaryServerId = configurationService.getString("primaryServerId")
                //If a primary server id is set then use this server to apply server updates, otherwise
                //allow this server to apply updates even though another server might be doing the same updates concurrently
                canApplyServerUpdates = primaryServerId ? primaryServerId == serverNodeUUID : true

                if(!primaryServerId) log.warn("Running in cluster mode without rundeck.primaryServerId set. Please set rundeck.primaryServerId to the UUID of the primary server in the cluster")
            }
            //auth tokens stored in file
            def tokensfile = properties.getProperty("rundeck.tokens.file")
            if (tokensfile) {
                Properties userTokens = new Properties()
                try {
                    new File(tokensfile).withInputStream {
                        userTokens.load(it)
                    }
                } catch (IOException e) {
                    log.error("Unable to load static tokens file: "+e.getMessage())
                }
                Properties tokenMap = convertToTokenMap(userTokens)
                servletContext.setAttribute("TOKENS_FILE_PATH", new File(tokensfile).absolutePath)
                servletContext.setAttribute("TOKENS_FILE_PROPS", tokenMap)
                if (tokenMap) {
                    log.debug("Loaded ${tokenMap.size()} tokens from tokens file: ${tokensfile}...")
                }
            }
        }

        //initialize manually to avoid circular reference problem with spring
        timer("Initialized WorkflowService"){
            workflowService.initialize()
        }
        timer("Initialized ScmService"){
            scmService.initialize()
        }
        String logLevel = grailsApplication.config.getProperty("loglevel.default",String.class)
        if(logLevel){
            servletContext.setAttribute("LOGLEVEL_DEFAULT", logLevel)
        }else{
            servletContext.setAttribute("LOGLEVEL_DEFAULT", "INFO")
        }

        // Check for deprecated rss.enabled flag
        def oldRssEnabled = grailsApplication.config.getProperty("rss.enabled", Boolean.class, false)
        def legacyRssEnabled = grailsApplication.config.getProperty("rundeck.feature.legacyRSS.enabled", Boolean.class, false)
        
        if(oldRssEnabled && !legacyRssEnabled){
            // Customer has old flag but not new flag - show error and don't enable
            log.error("=" * 80)
            log.error("RSS FEED FEATURE CONFIGURATION ERROR")
            log.error("The 'rss.enabled' property is DEPRECATED and no longer works by itself.")
            log.error("")
            log.error("To continue using RSS feeds (NOT RECOMMENDED), you must set:")
            log.error("  rundeck.feature.legacyRSS.enabled=true")
            log.error("")
            log.error("Security Risk: RSS feeds provide UNAUTHENTICATED public access to:")
            log.error("  - Execution history and timing")
            log.error("  - Job names and structure")
            log.error("  - User activity patterns")
            log.error("")
            log.error("This feature will be REMOVED in a future Rundeck version.")
            log.error("Please migrate to authenticated alternatives:")
            log.error("  - API: /api/14/project/[PROJECT]/executions")
            log.error("  - Webhooks: Real-time execution notifications")
            log.error("")
            log.error("For assistance, contact support at: https://support.pagerduty.com")
            log.error("=" * 80)
            log.info("RSS feeds disabled")
        }else if(legacyRssEnabled){
            // Customer explicitly enabled legacy RSS - enable but warn
            servletContext.setAttribute("RSS_ENABLED", 'true')
            log.warn("=" * 80)
            log.warn("RSS FEED FEATURE IS DEPRECATED AND WILL BE REMOVED IN A FUTURE RUNDECK VERSION")
            log.warn("This feature provides unauthenticated public access to execution history")
            log.warn("Security Risk: Job names, execution timing, and user activity may be exposed")
            log.warn("Please migrate to authenticated alternatives: API endpoints or Webhooks")
            log.warn("For assistance, contact support at: https://support.pagerduty.com")
            log.warn("=" * 80)
        }else{
            log.info("RSS feeds disabled")
        }

        // RUN-4693: warn at startup when the undeclared-option reject control is turned off. This is a
        // security control (it stops option values that are not declared on a job from reaching the
        // option data context and RD_OPTION_* environment variables without validation); disabling it
        // re-opens that passthrough, so make the weakened posture visible in the logs.
        if (!configurationService.getBoolean(AppConstants.SYSTEM_REJECT_UNDECLARED_OPTIONS, true)) {
            log.warn("=" * 80)
            log.warn("SECURITY: ${AppConstants.SYSTEM_REJECT_UNDECLARED_OPTIONS_KEY}=false")
            log.warn("Undeclared job options are ALLOWED to pass through to executions.")
            log.warn("Option values not defined on a job will reach the option data context and")
            log.warn("RD_OPTION_* environment variables WITHOUT server-side validation.")
        }

        // Grails 8 / grails-spring-security 8: the plugin's ComponentBasedConfigBlender
        // unconditionally registers its GORM-backed daoAuthenticationProvider as the *primary*
        // provider and merely appends user-defined ones, ignoring the explicit
        // grails.plugin.springsecurity.providerNames list in application.groovy (which deliberately
        // omits it, because Rundeck authenticates against realm.properties/JAAS, not a GORM user
        // domain class). With no userDomainClassName configured, that provider throws
        // InternalAuthenticationServiceException -- which ProviderManager rethrows immediately
        // instead of falling through, so realmAuthProvider/jaasAuthProvider never run and every
        // login fails. Remove it to restore the configured intent.
        // ...but only when no user domain class is configured. A distribution that *does* configure
        // one authenticates its own users through exactly this provider, and removing it there locks
        // out every such user while realm.properties/JAAS logins keep working -- a failure that looks
        // like a wrong password rather than a missing provider.
        String userDomainClass = grailsApplication.config.getProperty(
                'grails.plugin.springsecurity.userLookup.userDomainClassName', String)

        if (userDomainClass) {
            log.info("Keeping the GORM-backed daoAuthenticationProvider: a user domain class is " +
                     "configured (${userDomainClass})")
        } else if (grailsApplication.mainContext.containsBean('daoAuthenticationProvider')) {
            def gormAuthProvider = grailsApplication.mainContext.getBean('daoAuthenticationProvider')
            if (authenticationManager.providers.remove(gormAuthProvider)) {
                log.info("Removed the plugin's GORM-backed daoAuthenticationProvider from the " +
                         "authentication chain (no user domain class; see providerNames config)")
            }
        }

        //Setup the correct authentication provider for the configured authentication mechanism
        if(grailsApplication.config.getProperty("rundeck.useJaas",Boolean.class, false)) {
            log.info("Using jaas authentication")
            // Grails 7/Spring Security 6: OPENID_FILTER removed (OpenID 2.0 deprecated), using FORM_LOGIN_FILTER as reference
            SpringSecurityUtils.clientRegisterFilter("jaasApiIntegrationFilter", SecurityFilterPosition.FORM_LOGIN_FILTER.order + 150)
            authenticationManager.providers.add(grailsApplication.mainContext.getBean("jaasAuthProvider"))
        } else {
            log.info("Using builtin realm authentication")
            authenticationManager.providers.add(grailsApplication.mainContext.getBean("realmAuthProvider"))

            // RUN-4555: warn at startup when realm.properties contains accounts stored in a weak
            // or unrecognized password format (MD5/CRYPT/plaintext). The password encoder no longer
            // accepts a plaintext fallback, but weak formats are still accepted for compatibility;
            // surface them so admins know to migrate those accounts to BCrypt.
            String realmFilePath = grailsApplication.config.getProperty("rundeck.security.fileUserDataSource", String.class)
            File realmFile = realmFilePath ? new File(realmFilePath) : null
            if (realmFile?.exists()) {
                Properties realmProperties = new Properties()
                realmFile.withInputStream { realmProperties.load(it) }
                List<String> weakUsernames = RealmPropertiesWeakFormatScanner.findWeakFormatUsernames(realmProperties)
                if (weakUsernames) {
                    log.warn("=" * 80)
                    log.warn("SECURITY: realm.properties contains accounts using a weak or unrecognized")
                    log.warn("password format (MD5, CRYPT, or plaintext instead of BCrypt).")
                    log.warn("Affected accounts: ${weakUsernames.join(', ')}")
                    log.warn("If this file is disclosed, these credentials are exposed to offline cracking.")
                    log.warn("Migrate affected accounts to BCRYPT-encoded passwords.")
                    log.warn("=" * 80)
                }
            }
        }

        if(grailsApplication.config.getProperty("rundeck.security.authorization.preauthenticated.enabled",Boolean.class, false)
                || grailsApplication.config.getProperty("grails.plugin.springsecurity.useX509",Boolean.class, false)){
            authenticationManager.providers.add(grailsApplication.mainContext.getBean("preAuthenticatedAuthProvider"))
        }

        if(grailsApplication.config.getProperty("rundeck.security.authorization.preauthenticated.enabled",Boolean.class, false)){
            SpringSecurityUtils.clientRegisterFilter("rundeckPreauthFilter", SecurityFilterPosition.PRE_AUTH_FILTER.order - 10)
            log.info("Preauthentication is enabled")
        } else {
            log.info("Preauthentication is disabled")
        }

        if(grailsApplication.config.getProperty("rundeck.security.enforceMaxSessions", Boolean.class, false)) {
            SpringSecurityUtils.clientRegisterFilter("concurrentSessionFilter", SecurityFilterPosition.CONCURRENT_SESSION_FILTER.order)
        }

        String redirectUrl = grailsApplication.config.getProperty("rundeck.logout.redirect.url",String.class, '')
        if(!redirectUrl.isEmpty()) {
            log.debug("Setting logout url to: ${redirectUrl}")
            def logoutSuccessHandler = grailsApplication.mainContext.getBean("logoutSuccessHandler")
            logoutSuccessHandler.defaultTargetUrl = redirectUrl
        }

        String executionFollowBuffer = grailsApplication.config.getProperty("execution.follow.buffersize",String.class)
        if(executionFollowBuffer){
            servletContext.setAttribute("execution.follow.buffersize",executionFollowBuffer)
        }else{
            servletContext.setAttribute("execution.follow.buffersize",(50*1024).toString())
        }
        boolean markdownEnabled = grailsApplication.config.getProperty("output.markdown.enabled",Boolean.class, false)
        if(markdownEnabled){
            servletContext.setAttribute("output.markdown.enabled",markdownEnabled)
        }else{
            servletContext.setAttribute("output.markdown.enabled","false")
        }
        String nowrunningInterval = grailsApplication.config.getProperty("nowrunning.interval",String.class)
        if(nowrunningInterval){
            servletContext.setAttribute("nowrunning.interval",nowrunningInterval)
        }else{
            servletContext.setAttribute("nowrunning.interval",(15).toString())
        }
        boolean outputDownloadFormatted = grailsApplication.config.getProperty("output.download.formatted",Boolean.class, false)
        if(outputDownloadFormatted){
            servletContext.setAttribute("output.download.formatted",outputDownloadFormatted)
        }else{
            servletContext.setAttribute("output.download.formatted","true")
        }
        boolean loggingMetadata = grailsApplication.config.getProperty("logging.ant.metadata",Boolean.class, false)
        if(loggingMetadata){
            servletContext.setAttribute("logging.ant.metadata",loggingMetadata)
        }else{
            servletContext.setAttribute("logging.ant.metadata","true")
        }
        def defaultLastLines = grailsApplication.config.getProperty("rundeck.gui.execution.tail.lines.default",String.class, '')
        defaultLastLines = defaultLastLines instanceof String ? defaultLastLines.toInteger() : defaultLastLines
        if(!defaultLastLines || !(defaultLastLines instanceof Integer) || defaultLastLines < 1){
            if(defaultLastLines){
                log.warn("Invalid value for rundeck.gui.execution.tail.lines.default: Not a positive Integer: ${defaultLastLines}")
             }
             grailsApplication.config.rundeck.gui.execution.tail.lines.default = 20
         }
         def maxLastLines = grailsApplication.config.getProperty("rundeck.gui.execution.tail.lines.max",String.class, '')
         maxLastLines = maxLastLines instanceof String ? maxLastLines.toInteger() : maxLastLines
         if(!maxLastLines || !(maxLastLines instanceof Integer) || maxLastLines < 1){
             grailsApplication.config.rundeck.gui.execution.tail.lines.max = 500
         }
         if(featureService.featurePresent(Features.CLEAN_EXECUTIONS_HISTORY)){
             log.debug("Feature 'cleanExecutionHistoryJob' is enabled")
             if(featureService.featurePresent(Features.CLEAN_EXECUTIONS_HISTORY_ASYNC_START)){
                 frameworkService.rescheduleAllCleanerExecutionsJobAsync()
             }else{
                 frameworkService.rescheduleAllCleanerExecutionsJob()
             }
         } else {
             log.debug("Feature 'cleanExecutionHistoryJob' is disabled")
         }


         healthCheckRegistry?.register("quartz.scheduler.threadPool",new HealthCheck() {
             @Override
             protected com.codahale.metrics.health.HealthCheck.Result check() throws Exception {
                 def size = quartzScheduler.getMetaData().threadPoolSize

                def jobs = quartzScheduler.getCurrentlyExecutingJobs().size()
                if( size > jobs ){
                    com.codahale.metrics.health.HealthCheck.Result.healthy()
                }  else{
                    com.codahale.metrics.health.HealthCheck.Result.unhealthy("${jobs}/${size} threads used")
                }
            }
        })
        int dbHealthTimeout = configurationService.getInteger("metrics.datasource.health.timeout", 5)
        healthCheckRegistry?.register("dataSource.connection.time", new HealthCheck() {
            @Override
            protected com.codahale.metrics.health.HealthCheck.Result check() throws Exception {
                long start=System.currentTimeMillis()
                def metricDataSource=dataSource.connection
                def valid = metricDataSource.isValid(60)
                long dur=System.currentTimeMillis()-start
                metricDataSource.close()
                if(dur<(dbHealthTimeout*1000L)){
                    com.codahale.metrics.health.HealthCheck.Result.healthy("Datasource connection healthy with timeout ${dbHealthTimeout} seconds")
                }  else{
                    com.codahale.metrics.health.HealthCheck.Result.unhealthy("Datasource connection timeout after ${dbHealthTimeout} seconds")
                }
            }
        })

        int dbPingTimeout = configurationService.getInteger("metrics.datasource.ping.timeout", 60)
        metricRegistry.register(MetricRegistry.name("dataSource.connection","pingTime"),new CallableGauge<Long>({
            long start=System.currentTimeMillis()
            def metricDataSource=dataSource.connection
            def valid = metricDataSource.isValid(dbPingTimeout)
            metricDataSource.close()
            return System.currentTimeMillis()-start
        }))
        //set up some metrics collection for the Quartz scheduler
        metricRegistry.register(MetricRegistry.name("rundeck.scheduler.quartz","runningExecutions"),new CallableGauge<Integer>({
            quartzScheduler.getCurrentlyExecutingJobs().size()
        }))
        metricRegistry.register(MetricRegistry.name("rundeck.scheduler.quartz","threadPoolSize"),new CallableGauge<Integer>({
            quartzScheduler.getMetaData().threadPoolSize
        }))
        def counter = metricRegistry.counter(MetricRegistry.name("rundeck.scheduler.quartz", "scheduledJobs"))
        quartzScheduler.getListenerManager().addSchedulerListener(new MetricsSchedulerListener(counter))

        if (configurationService.executionModeActive) {
            log.info("Rundeck is ACTIVE: executions can be run.")
        } else {
            log.info("Rundeck is in PASSIVE MODE: No executions can be run.")
        }

        if (!Charset.defaultCharset().equals(Charset.forName("UTF-8"))) {
            log.warn("The JVM default encoding is not UTF-8: "
                    + Charset.defaultCharset().displayName()
                    + ", you may not see output as expected for multibyte locales. " +
                    "Specify -Dfile.encoding=UTF-8 in the JVM options."
            )
        }
        //configure System.out and System.err so that remote command execution will write to a specific print stream
        if(Environment.getCurrent() != Environment.TEST){

            def ThreadBoundOutputStream newOut = ThreadBoundOutputStream.bindSystemOut()
            def ThreadBoundOutputStream newErr = ThreadBoundOutputStream.bindSystemErr()

            executionService.sysThreadBoundOut=newOut
            executionService.sysThreadBoundErr=newErr
            executionUtilService.sysThreadBoundOut=newOut
            executionUtilService.sysThreadBoundErr=newErr
            executionService.defaultLogLevel=servletContext.getAttribute("LOGLEVEL_DEFAULT")


            def cleanupMode = configurationService.getString(
                    'executionService.startup.cleanupMode',
                    'async'
            )
            def cleanupStatus = configurationService.getString(
                    'executionService.startup.cleanupStatus',
                    'incomplete'
            )
            if ('sync' == cleanupMode) {
                timer("executionService.cleanupRunningJobs") {
                    executionService.cleanupRunningJobs(clusterMode ? serverNodeUUID : null, cleanupStatus, new Date())
                }
            } else {
                log.debug("executionService.cleanupRunningJobs: starting asynchronously")

                executionService.cleanupRunningJobsAsync(
                        clusterMode ? serverNodeUUID : null,
                        cleanupStatus,
                        new Date()
                )
            }

            if (clusterMode && configurationService.getBoolean(
                    "scheduledExecutionService.startup.claimScheduledJobs",
                    false
            )) {
                timer("scheduledExecutionService.claimScheduledJobs") {
                    scheduledExecutionService.claimScheduledJobs(serverNodeUUID)
                }
            }

            if(configurationService.executionModeActive) {
                def rescheduleMode = configurationService.getString(
                        'scheduledExecutionService.startup.rescheduleMode',
                        'async'
                )
                if ('sync' == rescheduleMode) {
                    timer("scheduledExecutionService.rescheduleJobs") {
                        scheduledExecutionService.rescheduleJobs(clusterMode ? serverNodeUUID : null)
                    }
                } else {
                    log.debug("scheduledExecutionService.rescheduleJobs: starting asynchronously")
                    scheduledExecutionService.rescheduleJobsAsync(clusterMode ? serverNodeUUID : null)
                }
            }

             def resumeMode = configurationService.getString(LogFileStorageService.STARTUP_RESUMEMODE, "")
             if ('sync' == resumeMode) {
                 timer("logFileStorageService.resumeIncompleteLogStorage") {
                     logFileStorageService.resumeIncompleteLogStorage(clusterMode ? serverNodeUUID : null)
                 }
             } else if ('async' == resumeMode) {
                 log.debug("logFileStorageService.resumeIncompleteLogStorage: resuming asynchronously")
                 logFileStorageService.resumeIncompleteLogStorageAsync(clusterMode ? serverNodeUUID : null)
             }else{
                 log.debug("logFileStorageService.resumeIncompleteLogStorage: skipping per configuration")
             }
             fileUploadService.onBootstrap()

            if(grailsApplication.config.getProperty("dataSource.driverClassName",String.class,'')=='org.h2.Driver'){
                log.warn("[Development Mode] Usage of H2 database is recommended only for development and testing")
            }
            if(canApplyServerUpdates) {
                ensureTypeOnAuthToken()
            }

        }
        if(System.getProperty(CommandLineSetup.SYS_PROP_MIGRATE_ONLY) != "true") {
            grailsEventBus.notify('rundeck.bootstrap')
        } else {
            log.info("Migrate only detected. Skipping bootstrap event.")
        }
        log.info("Rundeck startup finished in ${System.currentTimeMillis()-bstart}ms")
    }

    def ensureTypeOnAuthToken() {
        Sql sql = new Sql(dataSource)
        try {
            int updatedRows = sql.executeUpdate("UPDATE auth_token SET type = 'USER' WHERE type = ''")
            if(updatedRows) {
                log.info("Updated ${updatedRows} auth_token from type '' to 'USER'")
            }
        } catch(Exception ex) {
            log.warn("Unable to ensure all auth tokens have a type. Please run the following sql statement manually on your Rundeck database: ")
            log.warn("UPDATE auth_token SET type = 'USER' WHERE type = ''")
            log.error("Update execution error: ",ex)
        }
    }

     def destroy = {
         metricRegistry?.removeMatching(MetricFilter.ALL)
         log.info("Rundeck Shutdown detected")
     }

    /**
     * Convert to a map whose keys are tokens.
     * @param userMap a map "user" -> "token[;...][role,...]"
     * @return a map "token" -> "user,role[,...]"
     */
    static Properties convertToTokenMap(Properties userMap) {
        def tokenMap = new Properties()
        def splitTokensAndRolesRegex = " *, *"
        def splitTokensRegex = " *; *"
        userMap.each { k, v ->
            def user = k.toString()
            def tokensAndRoles = v.toString()
            def split = tokensAndRoles.split(splitTokensAndRolesRegex)
            def tokens = split[0]
            def roles
            if (split.length > 1) {
                def groupList = split.drop(1)
                roles = groupList.join(',')
            } else {
                roles = 'api_token_group'
            }
            tokens.split(splitTokensRegex).each { token ->
                tokenMap[token] = user + ',' + roles
            }
        }
        return tokenMap
    }
}



