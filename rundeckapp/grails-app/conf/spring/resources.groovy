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


import asset.pipeline.grails.AssetProcessorService
import com.dtolabs.rundeck.app.api.ApiMarshallerRegistrar
import com.dtolabs.rundeck.app.gui.GroupedJobListLinkHandler
import com.dtolabs.rundeck.app.gui.JobListLinkHandlerRegistry
import com.dtolabs.rundeck.app.gui.SystemConfigMenuItem
import com.dtolabs.rundeck.app.gui.SystemReportMenuItem
import com.dtolabs.rundeck.app.gui.UserSummaryMenuItem
import com.dtolabs.rundeck.app.internal.framework.ConfigFrameworkPropertyLookupFactory
import com.dtolabs.rundeck.app.config.RundeckConfig
import com.dtolabs.rundeck.app.internal.framework.FrameworkPropertyLookupFactory
import com.dtolabs.rundeck.app.internal.framework.NodeExecutorServiceFactory
import com.dtolabs.rundeck.app.internal.framework.RundeckFrameworkFactory
import com.dtolabs.rundeck.app.internal.framework.RundeckNodeExecutorProfile
import com.dtolabs.rundeck.app.mail.DynamicMailSender
import com.dtolabs.rundeck.app.tree.DelegateStorageTree
import com.dtolabs.rundeck.app.tree.StorageTreeCreator
import com.dtolabs.rundeck.core.Constants
import com.dtolabs.rundeck.core.authorization.AclsUtil
import com.dtolabs.rundeck.core.authorization.Log4jAuthorizationLogger
import com.dtolabs.rundeck.core.authorization.providers.BaseValidatorImpl
import com.dtolabs.rundeck.core.authorization.providers.YamlValidator
import com.dtolabs.rundeck.core.cluster.ClusterInfoService
import com.dtolabs.rundeck.core.common.BaseFrameworkExecutionProviders
import com.dtolabs.rundeck.core.common.BaseFrameworkExecutionServices
import com.dtolabs.rundeck.core.common.FrameworkExecutionProviderServices
import com.dtolabs.rundeck.core.common.FrameworkFactory
import com.dtolabs.rundeck.core.common.NodeSupport
import com.dtolabs.rundeck.core.common.ServiceSupport
import com.dtolabs.rundeck.core.config.Features
import com.dtolabs.rundeck.core.execution.impl.local.LocalNodeExecutor
import com.dtolabs.rundeck.core.execution.logstorage.ExecutionFileManagerService
import com.dtolabs.rundeck.core.execution.ExecutionServiceImpl
import com.dtolabs.rundeck.core.execution.service.NodeSpecifiedPlugins
import com.dtolabs.rundeck.core.plugins.FilePluginCache
import com.dtolabs.rundeck.core.plugins.JarPluginScanner
import com.dtolabs.rundeck.core.plugins.PluginManagerService
import com.dtolabs.rundeck.core.plugins.ScriptPluginScanner
import com.dtolabs.rundeck.core.plugins.WatchingPluginDirProvider
import com.dtolabs.rundeck.core.plugins.configuration.PluginAdapterImpl
import com.dtolabs.rundeck.core.resources.format.ResourceFormats
import com.dtolabs.rundeck.core.storage.AuthRundeckStorageTree
import com.dtolabs.rundeck.core.storage.KeyStorageContextProvider
import com.dtolabs.rundeck.core.storage.ProjectKeyStorageContextProvider
import com.dtolabs.rundeck.core.storage.TreeStorageManager
import com.dtolabs.rundeck.core.storage.service.PluggableStoragePluginProviderService
import com.dtolabs.rundeck.core.storage.service.StoragePluginProviderService
import com.dtolabs.rundeck.core.utils.GrailsServiceInjectorJobListener
import com.dtolabs.rundeck.core.utils.RequestAwareLinkGenerator
import com.dtolabs.rundeck.core.utils.cache.FileCache
import com.dtolabs.rundeck.plugins.ServiceNameConstants
import com.dtolabs.rundeck.server.plugins.AppExecutionPluginLoader
import com.dtolabs.rundeck.server.plugins.PluginCustomizer
import com.dtolabs.rundeck.server.plugins.PluginFactoryBean
import com.dtolabs.rundeck.server.plugins.RundeckEmbeddedPluginExtractor
import com.dtolabs.rundeck.server.plugins.RundeckPluginRegistry
import com.dtolabs.rundeck.server.plugins.fileupload.FSFileUploadPlugin
import com.dtolabs.rundeck.server.plugins.jobreference.JobReferenceNodeStepExecutor
import com.dtolabs.rundeck.server.plugins.jobreference.JobReferencePluginFactoryBean
import com.dtolabs.rundeck.server.plugins.jobreference.JobReferenceStepExecutor
import com.dtolabs.rundeck.server.plugins.loader.ApplicationContextPluginFileSource
import com.dtolabs.rundeck.server.plugins.logging.*
import com.dtolabs.rundeck.server.plugins.logs.*
import com.dtolabs.rundeck.server.plugins.logstorage.TreeExecutionFileStoragePlugin
import com.dtolabs.rundeck.server.plugins.logstorage.TreeExecutionFileStoragePluginFactory
import com.dtolabs.rundeck.server.plugins.notification.DummyEmailNotificationPlugin
import com.dtolabs.rundeck.server.plugins.notification.DummyWebhookNotificationPlugin
import com.dtolabs.rundeck.server.plugins.runner.SubWorkflowWorkflowStepExecutor
import com.dtolabs.rundeck.server.plugins.services.*
import com.dtolabs.rundeck.server.plugins.storage.DbStoragePlugin
import com.dtolabs.rundeck.server.plugins.storage.DbStoragePluginFactory
import com.dtolabs.rundeck.server.AuthContextEvaluatorCacheManager
import com.dtolabs.rundeck.server.plugins.storage.FileStoragePlugin
import grails.plugin.springsecurity.SpringSecurityUtils
import grails.util.Environment
import groovy.io.FileType
import org.rundeck.app.AppRestarter
import org.rundeck.app.api.ApiInfo
import org.rundeck.app.authorization.BaseAuthContextEvaluator
import org.rundeck.app.authorization.BaseAuthContextProcessor
import org.rundeck.app.authorization.BaseAuthContextProvider
import org.rundeck.app.authorization.ContextACLStorageFileManagerFactory
import org.rundeck.app.authorization.RdAuthorizeInterceptor
import org.rundeck.app.authorization.RdWebDefaultParameterNamesMapper
import org.rundeck.app.authorization.RundeckAuthorizedServicesProvider
import org.rundeck.app.authorization.TimedAuthContextEvaluator
import org.rundeck.app.authorization.domain.AppNamedAuthProvider
import org.rundeck.app.authorization.domain.appType.AppResourceTypeAuthorizingProvider
import org.rundeck.app.authorization.domain.execution.AppExecutionResourceAuthorizingProvider
import org.rundeck.app.authorization.domain.job.AppJobResourceAuthorizingProvider
import org.rundeck.app.authorization.domain.project.AppProjectAdhocResourceAuthorizingProvider
import org.rundeck.app.authorization.domain.project.AppProjectResourceAuthorizingProvider
import org.rundeck.app.authorization.domain.RundeckAppAuthorizer
import org.rundeck.app.authorization.domain.projectAcl.AppProjectAclAuthorizingProvider
import org.rundeck.app.authorization.domain.projectType.AppProjectTypeAuthorizingProvider
import org.rundeck.app.authorization.domain.system.AppSystemAuthorizingProvider
import org.rundeck.app.cluster.ClusterInfo
import org.rundeck.app.components.JobJSONFormat
import org.rundeck.app.components.RundeckJobDefinitionManager
import org.rundeck.app.components.JobXMLFormat
import org.rundeck.app.components.JobYAMLFormat
import org.rundeck.app.config.FeatureFlagConfigurable
import org.rundeck.app.data.job.metadata.JobAuthorizationMetadataComponent
import org.rundeck.app.data.job.metadata.JobExecutionAclMetadataComponent
import org.rundeck.app.data.job.metadata.JobScheduleMetadataComponent
import org.rundeck.app.data.job.metadata.JobScmMetadataComponent
import org.rundeck.app.data.job.metadata.JobStatsMetadataComponent
import org.rundeck.app.data.project.ProjectAuthorizationMetadataComponent
import org.rundeck.app.data.project.ProjectConfigMetadataComponent
import org.rundeck.app.data.project.ProjectMessageMetadataComponent
import org.rundeck.app.data.project.ProjectScmMetadataComponent
import org.rundeck.app.data.providers.GormExecReportDataProvider
import org.rundeck.app.data.options.DefaultJobOptionUrlExpander
import org.rundeck.app.data.options.DefaultRemoteJsonOptionRetriever
import org.rundeck.app.data.providers.GormExecutionDataProvider
import org.rundeck.app.data.providers.GormJobStatsDataProvider
import org.rundeck.app.data.providers.GormPluginMetaDataProvider
import org.rundeck.app.data.providers.GormProjectDataProvider
import org.rundeck.app.data.providers.GormJobDataProvider
import org.rundeck.app.data.providers.GormReferencedExecutionDataProvider
import org.rundeck.app.data.providers.GormTokenDataProvider
import org.rundeck.app.data.providers.logstorage.GormLogFileStorageRequestProvider
import org.rundeck.app.data.providers.storage.GormStorageDataProvider
import org.rundeck.app.data.providers.GormUserDataProvider
import org.rundeck.app.data.providers.GormWebhookDataProvider
import org.rundeck.app.data.providers.storedEvent.GormStoredEventProvider
import org.rundeck.app.data.workflow.WorkflowDataWorkflowExecutionItemFactory
import org.rundeck.app.quartz.ExecutionJobQuartzJobSpecifier
import org.rundeck.app.services.EnhancedNodeService
import org.rundeck.app.spi.RundeckSpiBaseServicesProvider
import org.rundeck.app.spi.features.FeatureInfo
import org.rundeck.core.auth.app.RundeckAccess
import org.rundeck.security.*
import org.rundeck.web.DefaultRequestIdProvider
import org.rundeck.web.ExceptionHandler
import org.rundeck.web.WebUtil
import org.rundeck.web.infosec.ContainerPrincipalRoleSource
import org.rundeck.web.infosec.ContainerRoleSource
import org.rundeck.web.infosec.HMacSynchronizerTokensManager
import org.rundeck.web.infosec.PreauthenticatedAttributeRoleSource
import org.springframework.beans.factory.config.MapFactoryBean
import org.springframework.boot.jdbc.health.DataSourceHealthIndicator
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.core.task.SimpleAsyncTaskExecutor
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.security.authentication.dao.DaoAuthenticationProvider
import org.springframework.security.core.session.SessionRegistryImpl
import org.springframework.security.provisioning.InMemoryUserDetailsManager
import org.springframework.security.web.authentication.logout.CookieClearingLogoutHandler
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationProvider
import org.springframework.security.web.authentication.session.CompositeSessionAuthenticationStrategy
import org.springframework.security.web.authentication.session.ConcurrentSessionControlAuthenticationStrategy
import org.springframework.security.web.authentication.session.RegisterSessionAuthenticationStrategy
import org.springframework.security.web.authentication.session.SessionFixationProtectionStrategy
import org.springframework.security.web.jaasapi.JaasApiIntegrationFilter
import org.springframework.security.web.session.ConcurrentSessionFilter
import rundeck.interceptors.DefaultInterceptorHelper
import rundeck.services.DirectNodeExecutionService
import rundeck.services.ExecutionLifecycleComponentService
import rundeck.services.ExecutionValidatorService
import rundeck.services.JobLifecycleComponentService
import rundeck.services.LocalJobSchedulesManager
import rundeck.services.NodeSourceLoaderService
import rundeck.services.PasswordFieldsService
import rundeck.services.QuartzJobScheduleManagerService
import rundeck.services.audit.AuditEventsService
import rundeck.services.jobs.JobQueryService
import rundeck.services.jobs.LocalJobQueryService
import rundeck.services.scm.ScmJobImporter
import rundeck.services.workflow.DefaultStateExecutionFileProducer
import rundeck.services.workflow.DefaultWorkflowStateDataLoader
import rundeckapp.init.ExternalStaticResourceConfigurer
import rundeckapp.init.PluginCachePreloader
import rundeckapp.init.InfrastructureRoleBeanDefinitionRegistryPostProcessor
import rundeckapp.init.QuartzPropertiesBeanFactoryPostProcessor
import rundeckapp.init.RecycleSafeGrailsWebRequestTaskDecorator
import rundeckapp.init.RundeckConfigReloader
import rundeckapp.init.RundeckExtendedMessageBundle
import rundeckapp.init.servlet.JettyServletContainerCustomizer
import rundeckapp.init.servlet.JettyServletHstsCustomizer

import javax.security.auth.login.Configuration

beans={
    xmlns context: "http://www.springframework.org/schema/context"
    xmlns aop:"http://www.springframework.org/schema/aop"

    aop {
        config("proxy-target-class": false) {
            pointcut(id: "rdAuthInterceptorPointcut", expression: "@annotation(org.rundeck.core.auth.web.RdAuthorize)")
            advisor('pointcut-ref': "rdAuthInterceptorPointcut", 'advice-ref': "rdAuthorizeInterceptor")
            pointcut(id: "rdAuthSystemInterceptorPointcut", expression: "@annotation(org.rundeck.core.auth.web.RdAuthorizeSystem)")
            advisor('pointcut-ref': "rdAuthSystemInterceptorPointcut", 'advice-ref': "rdAuthorizeInterceptor")
            pointcut(id: "rdAuthProjectInterceptorPointcut", expression: "@annotation(org.rundeck.core.auth.web.RdAuthorizeProject)")
            advisor('pointcut-ref': "rdAuthProjectInterceptorPointcut", 'advice-ref': "rdAuthorizeInterceptor")
            pointcut(id: "rdAuthProjectAdhocInterceptorPointcut", expression: "@annotation(org.rundeck.core.auth.web.RdAuthorizeAdhoc)")
            advisor('pointcut-ref': "rdAuthProjectAdhocInterceptorPointcut", 'advice-ref': "rdAuthorizeInterceptor")
            pointcut(id: "rdAuthExecutionInterceptorPointcut", expression: "@annotation(org.rundeck.core.auth.web.RdAuthorizeExecution)")
            advisor('pointcut-ref': "rdAuthExecutionInterceptorPointcut", 'advice-ref': "rdAuthorizeInterceptor")
            pointcut(id: "rdAuthProjectTypeInterceptorPointcut", expression: "@annotation(org.rundeck.core.auth.web.RdAuthorizeProjectType)")
            advisor('pointcut-ref': "rdAuthProjectTypeInterceptorPointcut", 'advice-ref': "rdAuthorizeInterceptor")
            pointcut(id: "rdAuthApplicationTypeInterceptorPointcut", expression: "@annotation(org.rundeck.core.auth.web.RdAuthorizeApplicationType)")
            advisor('pointcut-ref': "rdAuthApplicationTypeInterceptorPointcut", 'advice-ref': "rdAuthorizeInterceptor")
            pointcut(id: "rdAuthJobInterceptorPointcut", expression: "@annotation(org.rundeck.core.auth.web.RdAuthorizeJob)")
            advisor('pointcut-ref': "rdAuthJobInterceptorPointcut", 'advice-ref': "rdAuthorizeInterceptor")
            pointcut(id: "rdAuthProjectAclInterceptorPointcut", expression: "@annotation(org.rundeck.core.auth.web.RdAuthorizeProjectAcl)")
            advisor('pointcut-ref': "rdAuthProjectAclInterceptorPointcut", 'advice-ref': "rdAuthorizeInterceptor")
        }
    }

    // Marks the rdAuth* advisors above (and a couple of Grails plugin infrastructure beans) as
    // ROLE_INFRASTRUCTURE so Spring's BeanPostProcessorChecker doesn't log spurious startup warnings
    // for them. See the class Javadoc for details.
    infrastructureRoleBeanDefinitionRegistryPostProcessor(InfrastructureRoleBeanDefinitionRegistryPostProcessor)
    quartzPropertiesBeanFactoryPostProcessor(QuartzPropertiesBeanFactoryPostProcessor)

    // Overrides the bean of the same name from ControllersAsyncGrailsPlugin. Its decorator rebuilds
    // the GrailsWebRequest on the worker thread and throws when Jetty has already recycled the
    // originating request, which kills the pool thread and drops the task. See the class javadoc.
    grailsWebRequestTaskDecorator(RecycleSafeGrailsWebRequestTaskDecorator)

    rdAuthorizeInterceptor(RdAuthorizeInterceptor)
    rundeckWebDefaultParameterNamesMapper(RdWebDefaultParameterNamesMapper) {
        /**
         * Default names for ID parameters for resource types
         */
        webDefaultParameterNames = [
            (RundeckAccess.Project.TYPE)  : 'project',
            (RundeckAccess.Adhoc.TYPE)    : 'project',
            (RundeckAccess.Execution.TYPE): 'id',
            (RundeckAccess.Job.TYPE): 'id'
        ]
    }

    if (application.config.getProperty("rundeck.multiURL.enabled", Boolean.class, false)) {
        Class requestAwareLinkGeneratorClass = RequestAwareLinkGenerator
        String serverURL = application.config.getProperty("grails.serverURL",String.class)
        String contextPath = application.config.getProperty("server.servlet.context-path", String.class, "")
        if (serverURL && (contextPath && "/" != contextPath)) {
            log.info("RequestAwareLinkGenerator using url ${serverURL} and context-path ${contextPath}")
            grailsLinkGenerator(requestAwareLinkGeneratorClass, serverURL, contextPath) {}
            // RUN-4332: When overriding grailsLinkGenerator, fix assetProcessorService contextPath null
            // See: https://github.com/wondrify/asset-pipeline/issues/444#issuecomment-3958024443
            assetProcessorService(AssetProcessorService) { bean ->
                bean.autowire = true
            }
        } else if (serverURL) {
            log.info("context-path not set, RequestAwareLinkGenerator using url ${serverURL}")
            grailsLinkGenerator(requestAwareLinkGeneratorClass, serverURL) {}
            // RUN-4332: When overriding grailsLinkGenerator, fix assetProcessorService contextPath null
            // See: https://github.com/wondrify/asset-pipeline/issues/444#issuecomment-3958024443
            assetProcessorService(AssetProcessorService) { bean ->
                bean.autowire = true
            }
        } else {
            log.warn("rundeck.multiURL enabled but no grails.serverURL found. This feature will be disabled.")
        }
    }
    defaultGrailsServiceInjectorJobListener(GrailsServiceInjectorJobListener){
        name= 'defaultGrailsServiceInjectorJobListener'
        services=[grailsApplication: ref('grailsApplication'),
                executionService: ref('executionService'),
                frameworkService: ref('frameworkService'),
                metricRegistry:ref('metricRegistry'),
                executionUtilService:ref('executionUtilService'),
                jobSchedulerService:ref('jobSchedulerService'),
                  authContextProvider:ref('rundeckAuthContextProvider'),
                jobSchedulesService:ref('jobSchedulesService')]
        quartzScheduler=ref('quartzScheduler')
    }
    def rdeckBase
    if (!application.config.getProperty("rdeck.base", String.class)) {
        //look for system property
        rdeckBase = System.getProperty('rdeck.base')
    } else {
        rdeckBase = application.config.getProperty("rdeck.base", String.class)
    }
    if(!rdeckBase){
        System.err.println("rdeck.base was not defined in application config or as a system property")
        return
    }

    rundeckI18nEnhancer(RundeckExtendedMessageBundle, ref("messageSource"),"file:${rdeckBase}/i18n/messages".toString())

    if(application.config.getProperty("rundeck.gui.staticUserResources.enabled",Boolean.class,false)) {
        externalStaticResourceConfigurer(ExternalStaticResourceConfigurer) {
            String filesystemLocation = application.config.getProperty("rundeck.gui.staticUserResources.filesystemLocation", String.class, "")
            resourceUriLocation = filesystemLocation?.isEmpty() ? "file:${rdeckBase}/user-assets/" : filesystemLocation
        }
    }

    def serverLibextDir = application.config.getProperty("rundeck.server.plugins.dir",String.class,"${rdeckBase}/libext")
    File pluginDir = new File(serverLibextDir)
    def serverLibextCacheDir = application.config.getProperty("rundeck.server.plugins.cacheDir", String.class,"${serverLibextDir}/cache")
    File cacheDir= new File(serverLibextCacheDir)
    File varDir= new File(Constants.getBaseVar(rdeckBase))

    rundeckNodeService(EnhancedNodeService)

    if(application.config.getProperty("rundeck.loadFrameworkPropertiesFromRundeckConfig", Boolean.class, false)) {
        frameworkPropertyLookupFactory(ConfigFrameworkPropertyLookupFactory) { }
    } else {
        frameworkPropertyLookupFactory(FrameworkPropertyLookupFactory){
            baseDir=rdeckBase
        }
    }

    frameworkPropertyLookup(frameworkPropertyLookupFactory:'create'){

    }

    rundeckNodeSupport(NodeSupport){
        lookup = ref('frameworkPropertyLookup')
    }

    frameworkFilesystem(FrameworkFactory,rdeckBase){ bean->
        bean.factoryMethod='createFilesystemFramework'
    }
    rundeckNodeSpecifiedProviderNames(NodeSpecifiedPlugins){
        projectManager = ref('projectManagerService')
        frameworkNodes = ref('rundeckNodeSupport')
        nodeExecutorService = ref('rundeckNodeExecutorService')
    }
    rundeckNodeExecutorProfile(RundeckNodeExecutorProfile){
        defaultLocalProvider = LocalNodeExecutor.SERVICE_PROVIDER_TYPE
        defaultRemoteProvider = "sshj-ssh"
        localRegistry = [
                (LocalNodeExecutor.SERVICE_PROVIDER_TYPE): LocalNodeExecutor,
                (LocalNodeExecutor.SERVICE_PROVIDER_TYPE_ALIAS): LocalNodeExecutor,
        ]
    }
    rundeckNodeExecutorService(NodeExecutorServiceFactory)
    rundeckBaseFrameworkExecutionServices(BaseFrameworkExecutionServices){
        framework = ref('rundeckFramework')
        nodeExecutorService = ref('rundeckNodeExecutorService')
    }
    rundeckBaseFrameworkExecutionProviders(BaseFrameworkExecutionProviders){
        executionServices = ref('rundeckBaseFrameworkExecutionServices')
    }

    rundeckappExecutionPluginsLoader(AppExecutionPluginLoader){
        pluginService=ref('pluginService')
        rundeckNodeSupport=ref('rundeckNodeSupport')
        nodeProviderName=ref('rundeckNodeSpecifiedProviderNames')
        /////////
        //NOTE: these two dependencies are purposely disabled, they must be lazy loaded due to cyclic dependency
        //rundeckBaseFrameworkExecutionProviders = ref('rundeckBaseFrameworkExecutionProviders')
        //framework = ref('rundeckFramework')
        ////////
    }
    rundeckExecutionPluginService(ExecutionServiceImpl){
        executionProviders = ref('rundeckappExecutionPluginsLoader')
    }
    rundeckFrameworkServiceSupport(ServiceSupport){
        executionService = ref('rundeckExecutionPluginService')
        executionProviders = ref('rundeckappExecutionPluginsLoader')
        executionServices = ref('rundeckBaseFrameworkExecutionServices')
    }

    frameworkFactory(RundeckFrameworkFactory){
        serviceSupport = ref('rundeckFrameworkServiceSupport')
        frameworkFilesystem=frameworkFilesystem
        propertyLookup=ref('frameworkPropertyLookup')
        dbProjectManager=ref('projectManagerService')
        pluginManagerService=ref('rundeckServerServiceProviderLoader')
    }

    rundeckFramework(frameworkFactory:'createFramework'){ bean ->
        /*
         * rundeckFramework is a factory-method bean, so it cannot be exposed early to break a cycle, and
         * frameworkService reaches it again through the execution services, runner and license beans. The cycle
         * only resolves when frameworkService (a setter-injected singleton, exposable early) is entered first.
         * Make that the case regardless of which bean the context happens to pre-instantiate first.
         */
        bean.dependsOn = ['frameworkService']
    }

    clusterInfoService(ClusterInfo) {
        clusterInfoServiceDelegate = ref('frameworkService')
    }
    rundeckApiInfoService(ApiInfo)
    rundeckFeatureInfoService(FeatureInfo)

    rundeckSpiBaseServicesProvider(RundeckSpiBaseServicesProvider) {
        services = [
            (ClusterInfoService)         : ref('clusterInfoService'),
            (ApiInfo)                    : ref('rundeckApiInfoService'),
            (ExecutionFileManagerService): ref('logFileStorageService'),
            (ResourceFormats)            : ref('pluginService'),
            (FeatureInfo)                : ref('rundeckFeatureInfoService'),
        ]
    }

    directNodeExecutionService(DirectNodeExecutionService)

    rundeckAuthorizedServicesProvider(RundeckAuthorizedServicesProvider) {
        baseServices = ref('rundeckSpiBaseServicesProvider')
    }

    authContextEvaluatorCacheManager(AuthContextEvaluatorCacheManager){
        enabled = grailsApplication.config.getProperty("rundeck.auth.evaluation.cache.enabled", Boolean.class, false)
        expirationTime = grailsApplication.config.getProperty("rundeck.auth.evaluation.cache.expire", Long.class, 120)
        metricService = ref('metricService')
    }

    baseAuthContextEvaluator(BaseAuthContextEvaluator){
        authContextEvaluatorCacheManager = ref('authContextEvaluatorCacheManager')
        nodeSupport = ref('rundeckNodeSupport')
    }
    rundeckAuthContextEvaluator(TimedAuthContextEvaluator){
        rundeckAuthContextEvaluator = ref('baseAuthContextEvaluator')
    }

    rundeckYamlAclValidatorFactory(BaseValidatorImpl){bean->
        bean.factoryMethod = 'factory'
    }
    rundeckYamlAclValidator(YamlValidator)

    rundeckAuthContextProvider(BaseAuthContextProvider)
    rundeckAuthContextProcessor(BaseAuthContextProcessor){
        rundeckAuthContextProvider=ref('rundeckAuthContextProvider')
        rundeckAuthContextEvaluator=ref('rundeckAuthContextEvaluator')
    }

    rundeckExecutionAuthorizer(AppExecutionResourceAuthorizingProvider)
    rundeckExecutionNamedAuthDefinitionProvider(RundeckAccess.Execution)
    rundeckJobAuthorizer(AppJobResourceAuthorizingProvider)
    rundeckJobNamedAuthDefinitionProvider(RundeckAccess.Job)
    rundeckProjectAuthorizer(AppProjectResourceAuthorizingProvider)
    rundeckProjectNamedAuthDefinitionProvider(RundeckAccess.Project)
    rundeckProjectAdhocAuthorizer(AppProjectAdhocResourceAuthorizingProvider)
    rundeckProjectAdhocNamedAuthDefinitionProvider(RundeckAccess.Adhoc)
    rundeckProjectAclAuthorizer(AppProjectAclAuthorizingProvider)
    rundeckProjectAclNamedAuthDefinitionProvider(RundeckAccess.ProjectAcl)
    rundeckSystemAuthorizer(AppSystemAuthorizingProvider)
    rundeckSystemNamedAuthDefinitionProvider(RundeckAccess.System)

    rundeckProjectTypeNamedAuthDefinitionProvider(RundeckAccess.ProjectType)
    rundeckProjectTypeAuthorizer(AppProjectTypeAuthorizingProvider)

    rundeckAppTypeNamedAuthDefinitionProvider(RundeckAccess.ApplicationType)
    rundeckAppResourceTypeAuthorizer(AppResourceTypeAuthorizingProvider)

    rundeckAppAuthorizer(RundeckAppAuthorizer)
    rundeckNamedAuthProvider(AppNamedAuthProvider)

    aclStorageFileManager(ContextACLStorageFileManagerFactory){
        systemPrefix = ContextACLStorageFileManagerFactory.ACL_STORAGE_PATH_BASE
        projectPattern = ContextACLStorageFileManagerFactory.ACL_PROJECT_STORAGE_PATH_PATTERN
        validatorFactory=ref('rundeckYamlAclValidatorFactory')
    }

    def configDir = new File(Constants.getFrameworkConfigDir(rdeckBase))

    log4jAuthorizationLogger(Log4jAuthorizationLogger)

    rundeckFilesystemPolicyAuthorization(AclsUtil, configDir, ref('log4jAuthorizationLogger')){ bean->
        bean.factoryMethod='createFromDirectory'
    }

    rundeckJobScheduleManager(QuartzJobScheduleManagerService){
        quartzScheduler=ref('quartzScheduler')
    }

    rundeckJobSchedulesManager(LocalJobSchedulesManager){
        scheduledExecutionService = ref('scheduledExecutionService')
        frameworkService = ref('frameworkService')
        quartzScheduler = ref('quartzScheduler')
    }

    nodeSourceLoaderService(NodeSourceLoaderService){
        frameworkService = ref('frameworkService')
        pluginService=ref('pluginService')
        projectManagerService = ref('projectManagerService')
        rundeckSpiBaseServicesProvider = ref('rundeckSpiBaseServicesProvider')
    }


    executionValidatorService(ExecutionValidatorService)

    localJobQueryService(LocalJobQueryService)

    jobQueryService(JobQueryService){
        localJobQueryService = ref('localJobQueryService')
    }

    //cache for provider loaders bound to a file
    providerFileCache(FileCache)

    pluginDirProvider(WatchingPluginDirProvider, pluginDir)

    //scan for jar plugins
    jarPluginScanner(JarPluginScanner, ref('pluginDirProvider'), cacheDir, ref('providerFileCache'))

    //scan for script-based plugins
    scriptPluginScanner(ScriptPluginScanner, ref('pluginDirProvider'), cacheDir, ref('providerFileCache'))

    //cache for plugins loaded via scanners
    filePluginCache(FilePluginCache, ref('providerFileCache')) {
        scanners = [
                ref('jarPluginScanner'),
                ref('scriptPluginScanner')
        ]
    }

    rundeckPluginAdapter(PluginAdapterImpl){
        featureInfoService = ref('rundeckFeatureInfoService')
    }

    rundeckFrameworkExecutionProviderServices(FrameworkExecutionProviderServices){
         frameworkExecutionServices = ref('rundeckBaseFrameworkExecutionServices')
    }

    /*
     * Define beans for Rundeck core-style plugin loader to load plugins from jar/zip files
     */
    rundeckServerServiceProviderLoader(PluginManagerService) {
        extdir = pluginDir
        cachedir = cacheDir
        cache = filePluginCache
        serviceAliases = [WorkflowNodeStep: 'RemoteScriptNodeStep']
        frameworkExecutionProviderServices = ref('rundeckFrameworkExecutionProviderServices')
    }

    /**
     * the Job life cycle plugin provider service
     */
    jobLifecyclePluginProviderService(JobLifecyclePluginProviderService){
        rundeckServerServiceProviderLoader=ref('rundeckServerServiceProviderLoader')
    }

    /**
     * the Execution life cycle plugin provider service
     */
    executionLifecyclePluginProviderService(ExecutionLifecyclePluginProviderService){
        rundeckServerServiceProviderLoader=ref('rundeckServerServiceProviderLoader')
    }

    /**
     * the Execution life cycle component service
     */
    executionLifecycleComponentService(ExecutionLifecycleComponentService)


    /**
     * the Execution life cycle component service
     */
    jobLifecycleComponentService(JobLifecycleComponentService)

    /**
     * the Notification plugin provider service
     */
    notificationPluginProviderService(NotificationPluginProviderService){
        rundeckServerServiceProviderLoader=ref('rundeckServerServiceProviderLoader')
    }
    /**
     * the StreamingLogReader plugin provider service
     */
    streamingLogReaderPluginProviderService(StreamingLogReaderPluginProviderService){
        rundeckServerServiceProviderLoader=ref('rundeckServerServiceProviderLoader')
    }
    /**
     * the StreamingLogReader plugin provider service
     */
    streamingLogWriterPluginProviderService(StreamingLogWriterPluginProviderService){
        rundeckServerServiceProviderLoader=ref('rundeckServerServiceProviderLoader')
    }
    /**
     * the LogFileStorage plugin provider service (rundeck v2.0+)
     */
    executionFileStoragePluginProviderService(ExecutionFileStoragePluginProviderService) {
        rundeckServerServiceProviderLoader = ref('rundeckServerServiceProviderLoader')
//        pluginRegistry=ref("rundeckPluginRegistry")
    }
    logFileTaskExecutor(SimpleAsyncTaskExecutor, "LogFileTask") {
        concurrencyLimit = 1 + application.config.getProperty("rundeck.execution.logs.fileStorage.retrievalTasks.concurrencyLimit", Integer.class, 5)
    }
    logFileStorageTaskExecutor(SimpleAsyncTaskExecutor, "LogFileStorageTask") {
        concurrencyLimit = 1 + application.config.getProperty("rundeck.execution.logs.fileStorage.storageTasks.concurrencyLimit", Integer.class, 10)
    }
    logFileStorageTaskScheduler(ThreadPoolTaskScheduler) {
        threadNamePrefix="LogFileStorageScheduledTask"
        poolSize= application.config.getProperty("rundeck.execution.logs.fileStorage.scheduledTasks.poolSize", Integer.class, 5)

    }
    logFileStorageDeleteRemoteTask(ThreadPoolTaskExecutor) {
        threadNamePrefix="LogFileStorageDeleteRemoteTask"
        maxPoolSize= application.config.getProperty("rundeck.execution.logs.fileStorage.removeTasks.poolSize", Integer.class, 5)

    }
    nodeTaskExecutor(SimpleAsyncTaskExecutor,"NodeService-SourceLoader") {
        concurrencyLimit = application.config.getProperty("rundeck.nodeService.concurrencyLimit", Integer.class, 25) //-1 for unbounded
    }
    //alternately use ThreadPoolTaskExecutor ...
//    nodeTaskExecutor(ThreadPoolTaskExecutor) {
//        threadNamePrefix="NodeService-SourceLoader"
//        corePoolSize= (application.config.rundeck?.nodeService?.corePoolSize ?: 5)
//        maxPoolSize= (application.config.rundeck?.nodeService?.maxPoolSize ?: 40)
//    }

    pluggableStoragePluginProviderService(PluggableStoragePluginProviderService) {
        rundeckServerServiceProviderLoader = ref('rundeckServerServiceProviderLoader')
    }
    storagePluginProviderService(StoragePluginProviderService, [(FileStoragePlugin.PROVIDER_NAME): FileStoragePlugin.class]) {
        pluggableStoragePluginProviderService = ref('pluggableStoragePluginProviderService')
    }

    storageConverterPluginProviderService(StorageConverterPluginProviderService) {
        rundeckServerServiceProviderLoader = ref('rundeckServerServiceProviderLoader')
    }

    rundeckJobDefinitionManager(RundeckJobDefinitionManager)
    rundeckJobXmlFormat(JobXMLFormat){
        jobXmlValueListDelimiter = application.config.getProperty('rundeck.jobsImport.xmlValueListDelimiter', String)
    }
    rundeckJobYamlFormat(JobYAMLFormat) {
        trimSpacesFromLines = application.config.getProperty('rundeck.job.export.yaml.trimSpaces', Boolean)
    }
    rundeckJobJsonFormat(JobJSONFormat) {
        trimSpacesFromLines = application.config.getProperty('rundeck.job.export.json.trimSpaces', Boolean)
    }

    scmExportPluginProviderService(ScmExportPluginProviderService) {
        rundeckServerServiceProviderLoader = ref('rundeckServerServiceProviderLoader')
    }

    scmImportPluginProviderService(ScmImportPluginProviderService) {
        rundeckServerServiceProviderLoader = ref('rundeckServerServiceProviderLoader')
    }

    uiPluginProviderService(UIPluginProviderService,rundeckFramework) {
        rundeckServerServiceProviderLoader = ref('rundeckServerServiceProviderLoader')
    }

    auditEventsService(AuditEventsService) {
        frameworkService = ref('frameworkService')
        metricService = ref('metricService')
    }

    scmJobImporter(ScmJobImporter)

    containerPrincipalRoleSource(ContainerPrincipalRoleSource){
        enabled=grailsApplication.config.getProperty("rundeck.security.authorization.containerPrincipal.enabled", Boolean.class, false)
        delimiter=grailsApplication.config.getProperty("rundeck.security.authorization.preauthenticated.delimiter", String.class, ',')
    }
    containerRoleSource(ContainerRoleSource){
        enabled=grailsApplication.config.getProperty("rundeck.security.authorization.container.enabled", Boolean.class, false)
        delimiter=grailsApplication.config.getProperty("rundeck.security.authorization.preauthenticated.delimiter", String.class, ',')
    }
    preauthenticatedAttributeRoleSource(PreauthenticatedAttributeRoleSource){
        enabled=grailsApplication.config.getProperty("rundeck.security.authorization.preauthenticated.enabled", Boolean.class,false)
        attributeName=grailsApplication.config.getProperty("rundeck.security.authorization.preauthenticated.attributeName", String.class)
        delimiter=grailsApplication.config.getProperty("rundeck.security.authorization.preauthenticated.delimiter", String.class, ',')
    }

    def storageDir= new File(varDir, 'storage')

    rundeckStorageTreeCreator(StorageTreeCreator){
        frameworkPropertyLookup=ref('frameworkPropertyLookup')
        pluginRegistry=ref("rundeckPluginRegistry")
        storagePluginProviderService=ref('storagePluginProviderService')
        storageConverterPluginProviderService=ref('storageConverterPluginProviderService')
        storageConfigPrefix='provider'
        startupConfiguration = application.config.rundeck?.storage?.toFlatConfig()
        appConfigString = 'storage'
        converterConfigPrefix='converter'
        baseStorageType='file'
        baseStorageConfig=['baseDir':storageDir.getAbsolutePath()]
        defaultConverters=['StorageTimestamperConverter','KeyStorageLayer']
        loggerName='org.rundeck.storage.events'
    }
    rundeckStorageTree(DelegateStorageTree){
        creator=ref('rundeckStorageTreeCreator')
        refreshable=true
    }
    if(grailsApplication.config.getProperty("rundeck.feature.projectKeyStorage.enabled", Boolean.class, false)) {
        rundeckKeyStorageContextProvider(ProjectKeyStorageContextProvider)
    }else{
        rundeckKeyStorageContextProvider(KeyStorageContextProvider)
    }

    authRundeckStorageTree(AuthRundeckStorageTree, rundeckStorageTree, rundeckKeyStorageContextProvider)

    rundeckConfigStorageTreeCreator(StorageTreeCreator){
        frameworkPropertyLookup=ref('frameworkPropertyLookup')
        pluginRegistry=ref("rundeckPluginRegistry")
        storagePluginProviderService=ref('storagePluginProviderService')
        storageConverterPluginProviderService=ref('storageConverterPluginProviderService')
        startupConfiguration = application.config.rundeck?.config?.storage?.toFlatConfig()
        appConfigString = 'config.storage'
        storageConfigPrefix='provider'
        converterConfigPrefix='converter'
        baseStorageType='db'
        baseStorageConfig=[namespace:'config']
        defaultConverters=['StorageTimestamperConverter']
        loggerName='org.rundeck.config.storage.events'
    }
    rundeckConfigStorageTree(DelegateStorageTree){
        creator = ref('rundeckConfigStorageTreeCreator')
        refreshable = false
    }

    rundeckConfigStorageManager(TreeStorageManager, ref('rundeckConfigStorageTree')){ bean->
        bean.factoryMethod='createFromStorageTree'
    }

    /**
     * Define groovy-based plugins as Spring beans, registered in a hash map
     */
    pluginCustomizer(PluginCustomizer){
        pluginRegistry = ref("rundeckPluginRegistryMap")
    }
    xmlns lang: 'http://www.springframework.org/schema/lang'

    appContextEmbeddedPluginFileSource(ApplicationContextPluginFileSource, '/WEB-INF/rundeck/plugins/')

    rundeckEmbeddedPluginExtractor(RundeckEmbeddedPluginExtractor) {
        pluginTargetDir = pluginDir
        rundeckPluginBlocklist = ref("rundeckPluginBlocklist")
    }

    def pluginRegistry=[:]
    if (pluginDir.exists()) {
        pluginDir.eachFileMatch(FileType.FILES, ~/.*\.groovy/) { File plugin ->
            String beanName = plugin.name.replace('.groovy', '')
            lang.groovy(id: beanName, 'script-source': "file:${pluginDir}/${plugin.name}",
                    'refresh-check-delay': application.config.getProperty("plugin.refreshDelay",Integer.class, null) ?: -1,
                    'customizer-ref':'pluginCustomizer'
            )
        }
    }
    dbStoragePluginFactory(DbStoragePluginFactory)
    pluginRegistry[ServiceNameConstants.Storage + ':' + DbStoragePlugin.PROVIDER_NAME]='dbStoragePluginFactory'
    storageTreeExecutionFileStoragePluginFactory(TreeExecutionFileStoragePluginFactory)
    pluginRegistry[ServiceNameConstants.ExecutionFileStorage + ":" + TreeExecutionFileStoragePlugin.PROVIDER_NAME] = 'storageTreeExecutionFileStoragePluginFactory'

    def uploadsDir = new File(varDir, 'upload')
    fsFileUploadPlugin(FSFileUploadPlugin) {
        basePath = uploadsDir.absolutePath
    }
    pluginRegistry[ServiceNameConstants.FileUpload + ":" +FSFileUploadPlugin.PROVIDER_NAME] = 'fsFileUploadPlugin'

    //list of plugin classes to generate factory beans for
    [
            //Job reference plugins
            JobReferenceNodeStepExecutor,
            JobReferenceStepExecutor,
            SubWorkflowWorkflowStepExecutor
    ].each {
        "rundeckAppPlugin_${it.simpleName}"(JobReferencePluginFactoryBean, it)
    }

    //list of plugin classes to generate factory beans for
    [
        //log converters
        JsonConverterPlugin,
        PropertiesConverterPlugin,
        HTMLTableViewConverterPlugin,
        MarkdownConverterPlugin,
        TabularDataConverterPlugin,
        HTMLViewConverterPlugin,
        //log filters
        MaskPasswordsFilterPlugin,
        MaskLogOutputByRegexPlugin,
        KeyValueDataLogFilterPlugin,
        RenderDatatypeFilterPlugin,
        QuietFilterPlugin,
        HighlightFilterPlugin
    ].each {
        "rundeckAppPlugin_${it.simpleName}"(PluginFactoryBean, it)
    }

    //enable dummy notification plugins for new Notifications UI
    [
        DummyEmailNotificationPlugin,
        DummyWebhookNotificationPlugin,].each {
        "rundeckAppPlugin_${it.simpleName}"(PluginFactoryBean, it)
    }

    //TODO: scan defined plugins:
    //    context.'component-scan'('base-package': "com.dtolabs.rundeck.server.plugins.logging")
    rundeckPluginRegistryMap(MapFactoryBean) {
        sourceMap = pluginRegistry
    }
    rundeckPluginBlocklist(RundeckPluginBlocklist){
        blockListFileName= application.config.getProperty("rundeck.plugins.providerBlockListFile", String.class)
    }
    /**
     * Registry bean contains both kinds of plugin
     */
    rundeckPluginRegistry(RundeckPluginRegistry){
        rundeckEmbeddedPluginExtractor = ref('rundeckEmbeddedPluginExtractor')
        pluginRegistryMap = ref('rundeckPluginRegistryMap')
        rundeckServerServiceProviderLoader=ref('rundeckServerServiceProviderLoader')
        pluginDirectory=pluginDir
        pluginCacheDirectory=cacheDir
        rundeckPluginBlocklist=ref("rundeckPluginBlocklist")
        rundeckPluginAdapter = ref('rundeckPluginAdapter')
    }
    hMacSynchronizerTokensManager(HMacSynchronizerTokensManager){

    }

    /**
     * Track passwords on these plugins
     */
    obscurePasswordFieldsService(PasswordFieldsService)
    pluginGroupPasswordFieldsService(PasswordFieldsService)
    resourcesPasswordFieldsService(PasswordFieldsService)
    execPasswordFieldsService(PasswordFieldsService)
    pluginsPasswordFieldsService(PasswordFieldsService)
    fcopyPasswordFieldsService(PasswordFieldsService)


    /// XML/JSON custom marshaller support

    apiMarshallerRegistrar(ApiMarshallerRegistrar)

    rundeckWebUtil(WebUtil)
    rundeckExceptionHandler(ExceptionHandler)

    //Job List Link Handler
    defaultJobListLinkHandler(GroupedJobListLinkHandler)
    jobListLinkHandlerRegistry(JobListLinkHandlerRegistry) {
        defaultHandlerName = application.config.getProperty("rundeck.gui.defaultJobList", String.class, GroupedJobListLinkHandler.NAME)
    }

    userSummaryMenuItem(UserSummaryMenuItem)
    systemReportMenuItem(SystemReportMenuItem)
    systemConfigMenuItem(SystemConfigMenuItem)

    rundeckUserDetailsService(RundeckUserDetailsService)
    rundeckJaasAuthorityGranter(RundeckJaasAuthorityGranter){
        rolePrefix=grailsApplication.config.getProperty("rundeck.security.jaasRolePrefix", String.class, '')
    }

    if(!grailsApplication.config.getProperty("rundeck.logout.expire.cookies", String.class,'').isEmpty()) {
        cookieClearingLogoutHandler(CookieClearingLogoutHandler,grailsApplication.config.getProperty("rundeck.logout.expire.cookies", String.class,'').split(","))
        SpringSecurityUtils.registerLogoutHandler("cookieClearingLogoutHandler")

    }
    sessionRegistry(SessionRegistryImpl)
    concurrentSessionFilter(ConcurrentSessionFilter, sessionRegistry)
    registerSessionAuthenticationStrategy(RegisterSessionAuthenticationStrategy, ref('sessionRegistry')) {}
    sessionFixationProtectionStrategy(SessionFixationProtectionStrategy) {
        migrateSessionAttributes = grailsApplication.config.getProperty("grails.plugin.springsecurity.sessionFixationPrevention.migrate", String.class,'')
        // true
        alwaysCreateSession = grailsApplication.config.getProperty("grails.plugin.springsecurity.sessionFixationPrevention.alwaysCreateSession", String.class, '')
        // false
    }
    var authenticationStrategies = [sessionFixationProtectionStrategy, registerSessionAuthenticationStrategy]
    if(grailsApplication.config.getProperty("rundeck.security.enforceMaxSessions", Boolean.class,false)) {
            concurrentSessionControlAuthenticationStrategy(
                    ConcurrentSessionControlAuthenticationStrategy,
                    ref('sessionRegistry')
            ) {
                exceptionIfMaximumExceeded = false
                maximumSessions = grailsApplication.config.getProperty("rundeck.security.maxSessions", Integer.class, 1)
            }
            authenticationStrategies.add(0, concurrentSessionControlAuthenticationStrategy)
    }

    sessionAuthenticationStrategy(
            CompositeSessionAuthenticationStrategy,
            authenticationStrategies
    )
            //spring security preauth filter configuration
    if(grailsApplication.config.getProperty("rundeck.security.authorization.preauthenticated.enabled", Boolean.class,false)) {
        rundeckPreauthSuccessEventHandler(RundeckPreauthSuccessEventHandler) {
            configurationService = ref('configurationService')
        }
        rundeckPreauthFilter(RundeckPreauthenticationRequestHeaderFilter) {
            enabled = grailsApplication.config.getProperty("rundeck.security.authorization.preauthenticated.enabled", Boolean.class,false)
            userNameHeader = grailsApplication.config.getProperty("rundeck.security.authorization.preauthenticated.userNameHeader", String.class)
            rolesHeader = grailsApplication.config.getProperty("rundeck.security.authorization.preauthenticated.userRolesHeader", String.class)
            rolesAttribute = grailsApplication.config.getProperty("rundeck.security.authorization.preauthenticated.attributeName", String.class)
            environment = ref('environment')
            authenticationManager = ref('authenticationManager')
            authenticationSuccessHandler = ref("rundeckPreauthSuccessEventHandler")
        }
        rundeckPreauthFilterDeReg(FilterRegistrationBean) {
            filter = ref("rundeckPreauthFilter")
            enabled = false
        }
    }

    if(grailsApplication.config.getProperty("rundeck.security.authorization.preauthenticated.enabled", Boolean.class, false)
            || grailsApplication.config.getProperty("grails.plugin.springsecurity.useX509", Boolean.class, false)) {
        preAuthenticatedAuthProvider(PreAuthenticatedAuthenticationProvider) {
            preAuthenticatedUserDetailsService = ref('rundeckUserDetailsService')
        }
    }

    if(grailsApplication.config.getProperty("rundeck.useJaas", Boolean.class,false)) {
        //spring security jaas configuration
        jaasApiIntegrationFilter(JaasApiIntegrationFilter)

        jaasAuthProvider(RundeckJaasAuthenticationProvider) {
            configuration = Configuration.getConfiguration()
            loginContextName = grailsApplication.config.getProperty("rundeck.security.jaasLoginModuleName")
            authorityGranters = [
                    ref('rundeckJaasAuthorityGranter')
            ]
        }
    } else {
        jettyCompatiblePasswordEncoder(JettyCompatibleSpringSecurityPasswordEncoder)
        Properties realmProperties = new Properties()
        String realmFilePath = grailsApplication.config.getProperty("rundeck.security.fileUserDataSource", String.class)
        File realmFile = realmFilePath ? new File(realmFilePath) : null
        if (realmFile?.exists()) {
            realmProperties.load(realmFile.newInputStream())
        }
        realmPropertyFileDataSource(InMemoryUserDetailsManager, realmProperties)
        // Spring Security 7: DaoAuthenticationProvider takes the UserDetailsService as a
        // constructor argument; the setUserDetailsService setter no longer exists.
        realmAuthProvider(DaoAuthenticationProvider, ref('realmPropertyFileDataSource')) {
            passwordEncoder = ref("jettyCompatiblePasswordEncoder")
        }
    }

    jettyServletCustomizer(JettyServletContainerCustomizer) {
        featureService = ref('featureService')
        def configParams = grailsApplication.config.getProperty("rundeck.web.jetty.servlet.initParams", String.class)
        def useForwardHeadersConfig = grailsApplication.config.getProperty("server.useForwardHeaders",Boolean.class)

        initParams = configParams?.toProperties()?.collectEntries {
            [it.key.toString(), it.value.toString()]
        }
        useForwardHeaders = useForwardHeadersConfig ?: Boolean.getBoolean('rundeck.jetty.connector.forwarded')
        serverUrl = grailsApplication.config.getProperty('grails.serverURL', String.class)
        // 0 leaves the handler chain unchanged. Turn the cap on per instance once RUN-5188
        // has a measured jetty.threads.* baseline. Health probe paths are excluded either way.
        // Requests this instance makes to itself (e.g. remote option URLs pointing back here)
        // compete for permits with their caller, so size maxRequests well above 1.
        Map<String, Object> qos = JettyServletContainerCustomizer.qosProperties(grailsApplication.config)
        qosMaxRequests = qos.qosMaxRequests
        qosMaxSuspendSeconds = qos.qosMaxSuspendSeconds
        qosContextPath = qos.qosContextPath
    }

    // HSTS is only ever added when the connector has a secure port configured (see
    // JettyServletHstsCustomizer#checkSSL), so these properties only take effect for TLS deployments.
    // A negative stsMaxAgeSeconds (the default) disables the Strict-Transport-Security header.
    // For TLS-terminated-at-Rundeck deployments, operators should set:
    //   rundeck.web.jetty.servlet.stsMaxAgeSeconds: 31536000 (1 year)
    //   rundeck.web.jetty.servlet.stsIncludeSubdomains: true (only if all subdomains are also served over HTTPS)
    def stsMaxAgeSeconds = grailsApplication.config.getProperty("rundeck.web.jetty.servlet.stsMaxAgeSeconds",Integer.class,-1)
    def stsIncludeSubdomains = grailsApplication.config.getProperty("rundeck.web.jetty.servlet.stsIncludeSubdomains",Boolean.class,false)
    jettyServletHstsCustomizer(JettyServletHstsCustomizer,stsMaxAgeSeconds,stsIncludeSubdomains)

    rundeckAuthSuccessEventListener(RundeckAuthSuccessEventListener) {
        frameworkService = ref('frameworkService')
    }

    if(grailsApplication.config.getProperty("rundeck.security.syncLdapUser",Boolean.class,false)) {
        rundeckJaasAuthenticationSuccessEventListener(RundeckJaasAuthenticationSuccessEventListener) {
            configurationService = ref('configurationService')
            userService = ref("userService")
        }
    }


    // Activate Spring Actuator DataSourceHealthIndicator with a Rundeck specific bean name `rundeckDataSourceHealthIndicator`
    rundeckDataSourceHealthIndicator(DataSourceHealthIndicator) {
        dataSource = ref("dataSource")
        // Get the validation query from config, if not provided the Spring DataSourceHealthIndicator will use the Connection.isValid() to test the database connection.
        query = grailsApplication.config.getProperty("rundeck.health.databaseValidationQuery")
    }

    rundeckConfig(RundeckConfig)
    if(!Environment.isWarDeployed()) {
        appRestarter(AppRestarter)
    }
    rundeckConfigReloader(RundeckConfigReloader)
    pluginCachePreloader(PluginCachePreloader)
    interceptorHelper(DefaultInterceptorHelper)

    jobOptionUrlExpander(DefaultJobOptionUrlExpander) {
        frameworkService = ref("frameworkService")
        userService = ref("userService")
    }
    remoteJsonOptionRetriever(DefaultRemoteJsonOptionRetriever)
    workflowExecutionItemFactory(WorkflowDataWorkflowExecutionItemFactory){
        featureService = ref('featureService')
    }
    workflowStateDataLoader(DefaultWorkflowStateDataLoader) {
        logFileStorageService = ref('logFileStorageService')
    }
    stateExecutionFileProducer(DefaultStateExecutionFileProducer) {
        workflowService = ref('workflowService')
    }
    quartzJobSpecifier(ExecutionJobQuartzJobSpecifier)

    requestIdProvider(DefaultRequestIdProvider)

    //provider implementations
    tokenDataProvider(GormTokenDataProvider)
    projectDataProvider(GormProjectDataProvider)
    storageDataProvider(GormStorageDataProvider)
    userDataProvider(GormUserDataProvider)
    execReportDataProvider(GormExecReportDataProvider)
    webhookDataProvider(GormWebhookDataProvider)
    jobDataProvider(GormJobDataProvider)
    executionDataProvider(GormExecutionDataProvider)
    pluginMetaDataProvider(GormPluginMetaDataProvider)
    referencedExecutionDataProvider(GormReferencedExecutionDataProvider)
    jobStatsDataProvider(GormJobStatsDataProvider)
    logFileStorageRequestProvider(GormLogFileStorageRequestProvider)
    storedEventProvider(GormStoredEventProvider)

    //job metadata components
    jobScheduleMetadataComponent(JobScheduleMetadataComponent)
    jobAuthorizationMetadataComponent(JobAuthorizationMetadataComponent)
    jobScmMetadataComponent(JobScmMetadataComponent)
    jobStatsMetadataComponent(JobStatsMetadataComponent)
    jobExecutionAclMetadataComponent(JobExecutionAclMetadataComponent)
    projectAuthorizationMetadataComponent(ProjectAuthorizationMetadataComponent)
    projectConfigMetadataComponent(ProjectConfigMetadataComponent)
    projectScmMetadataComponent(ProjectScmMetadataComponent)
    projectExecutionMetadataComponent(ProjectMessageMetadataComponent)

    //defines feature flag metadata for system configuration
    rundeckFeatureFlagConfigurable(FeatureFlagConfigurable)

    rundeckDynamicMailSender(DynamicMailSender) { bean ->
        bean.primary = true
    }
}
