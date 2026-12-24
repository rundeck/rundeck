/*
 * Copyright 2019 Rundeck, Inc. (http://rundeck.com)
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
package com.dtolabs.rundeck.core.config;

import com.google.common.collect.ImmutableMap;
import lombok.Data;

import java.util.List;
import java.util.Map;

@Data
public class RundeckConfigBase {

    String executionMode;
    String primaryServerId;

    Map<String,Object> mail;  //mail is a very dynamic config
    Map<String,Object> storage;  //config for the storage tree
    Map<String,Object> clusterMode;  //config for clustering
    Map<String,Object> pagination; //subproperty contains 'default' which would be an invalid java property name;
    Map<String,Object> option; //option input validation config; subproperty contains 'default' which would be an invalid java property name;

    Config config;

    RundeckSecurityConfig security;
    RundeckNodeServiceConfig nodeService;
    RundeckProjectServiceConfig projectService;
    RundeckProjectManagerServiceConfig projectManagerService;
    RundeckLogFileStorageServiceConfig logFileStorageService;
    RundeckScheduledExecutionServiceConfig scheduledExecutionService;
    FileUploadServiceConfig fileUploadService;
    RundeckAuthorizationServiceConfig authorizationService;
    RundeckReportServiceConfig reportService;
    RepositoryConfig repository;
    RundeckLog4jConfig log4j;
    RundeckProjectConfig project;
    RundeckAsyncImportConfig asyncImportConfig;
    RundeckLogConfig log;
    RundeckGuiConfig gui;
    RundeckLoginConfig login;
    RundeckSsoConfig sso;
    RundeckFeatureConfig feature;
    RundeckWebConfig web;
    RundeckAjaxConfig ajax;
    RundeckMetricsConfig metrics;
    RundeckExecutionConfig execution;
    UserSessionProjectsCache userSessionProjectsCache;
    RundeckNotificationConfig notification;
    RundeckApiConfig api;
    ScmLoader scmLoader;
    ScmConfig scm;
    RundeckHealthIndicatorConfig health;
    RundeckJobsConfig jobs;
    JobsImport jobsImport;
    Startup startup;
    RundeckExecutionCleanupConfig executionCleanupConfig;

    RundeckAwsgateway awsgateway;

    @Data public static class Startup {
        Boolean detectFirstRun;
    }

    @Data public static class JobsImport{
        XmlValueListDelimiter xmlValueListDelimiter;
        @Data public static class XmlValueListDelimiter{
            String xmlValueListDelimiter;
        }
    }

    @Data public static class RundeckJobsConfig{
        JobOptionsConfig options;
    }

    @Data public static class RundeckProjectConfig{

        ProjectConfigDefaults defaults;
        @Data public static class ProjectConfigDefaults{
            String nodeExecutor;
            String fileCopier;
            ProjectKeypath sshKeypath;
        }
        @Data public static class ProjectKeypath{
            Boolean enabled;
        }
    }

    @Data public static class RundeckAsyncImportConfig{
        int maxDistributedExecutions;
    }

    @Data
    public static class JobOptionsConfig{
        int remoteUrlTimeout;
        int remoteUrlConnectionTimeout;
        int remoteUrlRetry;
        /**
         * Destination policy for remote option URLs ({@code rundeck.jobs.options.remoteUrl.*}).
         * A null field means the setting is unset and the built-in default applies.
         */
        RemoteUrlConfig remoteUrl;
    }

    /**
     * Remote job option URL policy bound from {@code rundeck.jobs.options.remoteUrl.*}.
     */
    @Data
    public static class RemoteUrlConfig {
        /**
         * When true (the default), hosts that resolve to internal addresses are rejected.
         */
        Boolean blockInternalAddresses;
        /**
         * Comma separated host names, IP literals or CIDR ranges exempt from the block.
         */
        String allowedHosts;
        /**
         * Directory that {@code file:} URLs must stay under; unset disables {@code file:} URLs.
         */
        String fileBaseDir;
        /**
         * Maximum accepted response size in bytes, a positive integer.
         */
        Integer maxResponseBytes;
    }

    @Data
    public static class UserSessionProjectsCache {
        Long refreshDelay;
    }

    @Data
    public static class RundeckApiConfig {
        ApiTokensConfig tokens;
        PaginateJobs paginatejobs;
        ExecutionQueryConfig executionQueryConfig;

        @Data
        public static class PaginateJobs {
            Boolean enabled;
        }

        @Data
        public static class ApiTokensConfig {
            ApiTokensDuration duration;
        }

        @Data
        public static class ApiTokensDuration {
            String max;
        }

        @Data
        public static class ExecutionQueryConfig {
            CountCache countCache;
            CountPerformance countPerformance;
        }

        @Data
        public static class CountCache {
            Boolean enabled;
            Long ttl;
        }

        @Data
        public static class CountPerformance {
            Boolean enabled;
        }
    }

    @Data
    public static class RundeckExecutionConfig {

        RetryConfig finalize;
        RetryConfig status;
        ExecutionLogs logs;
        /**
         * RUN-4693: opt-in (default false). When true, an execution that provides options not declared
         * on the job is created and then failed at start. Left false by default so undeclared options
         * pass through, preserving the current behavior. Bound from
         * {@code rundeck.execution.rejectUndeclaredOptions} so it is resolvable via ConfigurationService
         * and editable in the System Configuration UI.
         */
        Boolean rejectUndeclaredOptions;

        /**
         * RUN-4579: opt-in (default false). When true, values exported to remote nodes via the node's
         * {@code ssh-variable-export-pattern} are POSIX shell-quoted, preventing command injection
         * through option values. Left false by default to preserve the current behavior. Bound from
         * {@code rundeck.execution.sshExportQuoting} so it is resolvable via ConfigurationService and
         * editable in the System Configuration UI.
         */
        Boolean sshExportQuoting;

        @Data
        public static class RetryConfig {
            Integer retryMax;
            Integer retryDelay;
        }

        @Data
        public static class ExecutionLogs {
            String fileStoragePlugin;
            LogFileStorage fileStorage;
            LogOutput output;
            boolean localFileStorageEnabled;
            String streamingReaderPlugin;
            String streamingWriterPlugins;
            ExecutionLogsPlugins plugins;
        }

        @Data
        public static class ExecutionLogsPlugins {
            boolean streamingWriterStepLabelsEnabled;
        }
        @Data
        public static class LogOutput {
            String limit;
            String limitAction;
        }

        @Data
        public static class LogFileStorage {
            Boolean cancelOnStorageFailure;
            Integer storageRetryDelay;
            Integer storageRetryCount;
            Integer retrievalRetryDelay;
            Integer retrievalRetryCount;
            Integer remotePendingDelay;

            ConcurrencyLimit storageTasks;
            ConcurrencyLimit retrievalTasks;

            Checkpoint checkpoint;
            boolean generateExecutionXml;
            boolean forcePartialChecking;
        }

        @Data
        public static class ConcurrencyLimit {
            Integer concurrencyLimit;
        }
        @Data
        public static class Checkpoint {
            Time time;
            FileSize fileSize;
        }

        @Data
        public static class Time {
            String interval; //time duration e.g. 30s
            String minimum; //time duration e.g. 30s
        }

        @Data
        public static class FileSize {
            Integer minimum;
            Integer increment;
        }
    }

    @Data
    public static class Enabled {
        Boolean enabled;
        Boolean defaultEnabled;

        public Enabled() { this(null); }
        public Enabled(final Boolean enabled) {
            this.enabled = enabled;
        }
    }

    @Data
    public static class RundeckMetricsConfig {
        Boolean enabled;
        Boolean jmxEnabled;
        Boolean requestFilterEnabled;
        String servletUrlPattern;
        Datasource datasource;
        Api api;
        Execution execution;

        // Backs rundeck.metrics.execution.job.dimension.enabled (MicrometerExecutionMetricsService).
        // Without a declared field here, the Spring Binder that populates
        // ConfigurationService.appCfg (see rundeckpro-config's ConfigServiceRefresher.resetAppCfg)
        // has nothing to bind this property into, so it never appears in appCfg regardless of what's
        // set in rundeck-config.properties. There is deliberately no sibling "dimensional.enabled"
        // field: that flag was removed from MicrometerExecutionMetricsService entirely (dimensional
        // counter/timer/running-gauge recording is unconditional), so no config field should exist
        // to bind it either -- a field with no corresponding check would silently do nothing.
        @Data
        public static class Execution {
            Job job;

            @Data
            public static class Job {
                Dimension dimension;

                @Data
                public static class Dimension {
                    Boolean enabled;
                }
            }
        }

        @Data
        public static class Api {
            Boolean enabled;
            Enabled metrics;
            Enabled ping;
            Enabled threads;
            Enabled healthcheck;
            Enabled cpuProfile;
        }


        @Data
        public static class Datasource {
            Timeout health;
            Timeout ping;
        }

        @Data
        public static class Timeout {
            Integer timeout;
        }
    }

    @Data
    public static class RundeckProjectServiceConfig {
        Boolean deferredProjectDelete;
        ProjectExportCache projectExportCache;

        @Data
        public static class ProjectExportCache {
            String spec;
        }
    }

    @Data
    public static class RundeckProjectManagerServiceConfig {
        ProjectCache projectCache;
        FileCache fileCache;

        @Data
        public static class FileCache {
            String spec;
        }
        @Data
        public static class ProjectCache {
            String spec;
        }
    }

    @Data
    public static class RundeckAuthorizationServiceConfig {
        SourceCache sourceCache;

        @Data
        public static class SourceCache {
            String spec;
        }
    }
    @Data
    public static class RundeckLogFileStorageServiceConfig {
        Startup startup;
        ResumeIncomplete resumeIncomplete;

        @Data
        public static class Startup {
            String resumeMode;
        }

        @Data
        public static class ResumeIncomplete {
            String strategy;
        }
    }

    @Data
    public static class RundeckScheduledExecutionServiceConfig {
        Startup startup;
        @Data
        public static class Startup {
            String rescheduleMode;
        }
    }

    @Data
    public static class FileUploadServiceConfig {
        Tempfile tempfile;

        @Data
        public static class Tempfile {
            String maxsize;
            Long expiration;
        }
    }

    @Data
    public static class RundeckReportServiceConfig {
        Startup startup;

        @Data
        public static class Startup {
            Boolean cleanupReports;
        }
    }

    @Data
    public static class RundeckLog4jConfig {

        Log4jConfig config;

        @Data
        public static class Log4jConfig {
            String file;
        }
    }

    @Data
    public static class RundeckLogConfig {
        String dir;
    }

    @Data
    public static class RundeckWebConfig {

        Cookie cookie;
        Jetty jetty;
        WebLogging logging;

        @Data
        public static class Cookie {
            Integer localCookieExpiration;
        }

        @Data
        public static class Jetty {
            Servlet servlet;
        }

        @Data
        public static class Servlet {
            Map<String,Object> initParams;
            Integer stsMaxAgeSeconds;
            Boolean stsIncludeSubdomains;

        }
    }

    @Data
    public static class WebLogging {
        List<String> ignorePrefixes;
    }
    @Data
    public static class RundeckNodeServiceConfig {

        NodeCache nodeCache;

        @Data
        public static class NodeCache {
            Boolean firstLoadAsynch;
            Boolean enabled;
            String spec;
        }
    }

    @Data
    public static class Config {
        String location;  //can contain the customized location of rundeck config dir
        Map<String,Object> storage; //config for the config storage tree
    }

    @Data
    public static class StorageProviderConfig {
        String type;
        String path;
        Boolean removePathPrefix;
        Map<String,Object> config;
    }

    @Data
    public static class RepositoryConfig {

        Artifacts artifacts;
        Plugins plugins;

        @Data
        public static class Artifacts {
            Map<String,StorageProviderConfig> provider;
        }

        @Data
        public static class Plugins {
            Map<String,StorageProviderConfig> provider;
        }

    }

    @Data
    public static class RundeckFeatureConfig {

        Boolean enableAll;
        Repository repository = new Repository();
        Enabled webhooks = new Enabled();
        Enabled enhancedNodes = new Enabled();
        Enabled cleanExecutionsHistoryJob = new Enabled();
        Enabled cleanExecutionsHistoryJobAsyncStart = new Enabled();
        Enabled workflowDynamicStepSummaryGUI = new Enabled(true);
        Enabled jobLifecyclePlugin = new Enabled(true);
        Enabled executionLifecyclePlugin = new Enabled(true);
        Enabled sidebarProjectListing = new Enabled(true);
        Enabled userSessionProjectsCache = new Enabled(true);
        Enabled authorizationServiceBootstrapWarmupCache = new Enabled();
        Enabled projectManagerServiceBootstrapWarmupCache = new Enabled();
        Enabled notificationsOwnThread = new Enabled(true);
        Enabled workflowDesigner = new Enabled(true);
        Enabled pluginSecurity = new Enabled();
        Enabled healthEndpoint = new Enabled(true);
        Enabled fileUploadPlugin = new Enabled(true);
        Enabled legacyUi = new Enabled();
        // XML API support disabled in 6.0 - JSON only
        Enabled legacyXml = new Enabled(false);
        Enabled apiProjectConfigValidation = new Enabled();
        Enabled caseInsensitiveUsername = new Enabled();
        Enabled nodeExecutorSecureInput = new Enabled();
        Enabled alphaUi = new Enabled();
        Enabled enhancedJobTakeoverQuery = new Enabled();
        Enabled publicKeysDownload = new Enabled();
        Enabled multilineJobOptions = new Enabled();
        Enabled guiHideRoiInstructions = new Enabled();
        Enabled defaultExecutionCleanup = new Enabled();
        Enabled earlyAccessJobConditional = new Enabled(true);
        Enabled activityDefaultTimeFilter = new Enabled();
        Enabled nextUiMode = new Enabled();
        Enabled vueKeyStorage = new Enabled(true);
        Enabled pluginGroups = new Enabled(true);
        Enabled adHocStep = new Enabled();
        // Off unless an operator turns it on: enabling it makes Quartz re-check ACTION_RUN
        // for a job's stored user, which stops schedules that have been running until now.
        Enabled scheduledRunAuthorization = new Enabled();
        // On unless an operator turns it off. The field has to exist so a configured false
        // survives ConfigurationService refresh; an unbound property is dropped and the
        // lookup falls back to the default, which would turn the cache back on.
        Enabled webhookTemplateCache = new Enabled(true);
        // RUN-4862: minimum number of visible lines in the ACE code editor. A value of 0
        // (the default) makes the editor manually resizable via drag handle instead of
        // auto-sizing to a fixed number of lines.
        int guiAceEditorMinLines = 0;
        int guiAceEditorMaxLines = 0;

        @Data
        public static class Repository {
            Boolean enabled = true;
            Boolean syncOnBootstrap = false;
            RepositoryInstalledPlugins installedPlugins;
        }

        @Data
        public static class RepositoryInstalledPlugins {
            String storageTreePath;
        }
    }

    @Data
    public static class RundeckSecurityConfig {

        Integer maxSessions;
        Boolean enforceMaxSessions;
        Boolean useHMacRequestTokens;
        Boolean syncLdapUser;
        String requiredRole;
        String jaasRolePrefix;
        Boolean syncOauthUser = false;

        ApiCookieAccess apiCookieAccess;
        Authorization authorization;
        Csrf csrf;
        Ldap ldap;
        HttpHeaders headers;
        HttpFirewall httpFirewall;
        InterceptorHelperConfig interceptor;
        /**
         * Key Storage and Access Control upload size limits.
         * Bound from {@code rundeck.security.upload.*}.
         */
        Upload upload;

        /**
         * Configurable maximum sizes for Key Storage and Access Control uploads.
         */
        @Data
        public static class Upload {
            /** Key Storage limit, for example {@code 2MB}. */
            Keystorage keystorage;
            /** Access Control policy limit, for example {@code 2MB}. */
            Acl acl;

            /**
             * {@code rundeck.security.upload.keystorage.maxsize}
             */
            @Data
            public static class Keystorage {
                String maxsize;
            }

            /**
             * {@code rundeck.security.upload.acl.maxsize}
             */
            @Data
            public static class Acl {
                String maxsize;
            }
        }

        @Data
        public static class InterceptorHelperConfig {
            AllowedAssets allowed;
        }

        @Data
        public static class AllowedAssets {
            List<String> controllers;
            List<String> paths;
        }

        @Data
        public static class Ldap {
            String bindPassword;
        }

        @Data
        public static class Authorization {
            ContainerPrinciple containerPrinciple;
            Container container;
            Preauthenticated preauthenticated;
        }
        @Data
        public static class ApiCookieAccess {
            private Boolean enabled;
        }
        @Data
        public static class ContainerPrinciple {
            private Boolean enabled;
        }
        @Data
        public static class Container {
            private Boolean enabled;
        }
        @Data
        public static class Preauthenticated {
            private Boolean enabled;
            private String attributeName;
            private String userNameHeader;
            private String userRolesHeader;
            private String delimiter;
            private String redirectUrl;
            private Boolean redirectLogout;
            private Boolean userSyncEnabled;
            private String userFirstNameHeader;
            private String userLastNameHeader;
            private String userEmailHeader;
            private String trustedProxies;
        }
        @Data
        public static class Csrf {
            CsrfReferer referer;
        }
        @Data
        public static class CsrfReferer {
            String filterMethod;
            Boolean allowApi;
            Boolean requireHttps;
        }
        @Data
        public static class HttpHeaders {
            Boolean enabled;
            Map<String,Object> provider; //very complex structure
        }

        /**
         * Configuration for HttpFirewall which is a spring security feature to counter HTTP related attacks.
         */
        @Data
        public static class HttpFirewall {
            // A flag let system admin turn on/off this HttpFirewall feature
            Boolean enabled;
            // A comma separated list of host names. E.g. "localhost, example.com, 127.0.0.1, 192.168.0.1"
            String allowedHostnames;
        }

    }

    @Data
    public static class RundeckLoginConfig {
        LocalLogin localLogin;
        String redirectUri;
    }

    @Data
    public static class RundeckSsoConfig {
        LoginButton loginButton;
    }

    @Data
    public static class LoginButton {
        LoginButtonImage image;
        Boolean enabled;
        String title;
        String url;
    }

    @Data
    public static class LoginButtonImage {
        Boolean enabled;
    }

    @Data
    public static class LocalLogin {
        Boolean enabled;
    }

    @Data
    public static class RundeckGuiConfig {
        String instanceName;
        String startpage;
        String logo;
        String svglogo;
        String favicon;
        String logocss;
        String logoHires;
        Boolean clusterIdentityInHeader;
        Boolean clusterIdentityInFooter;
        Boolean userSummaryShowLoginStatus;
        Boolean userSummaryShowLoggedUsersDefault;
        Execution execution;
        PaginateJobs paginatejobs;
        StaticUserResources staticUserResources;
        Login login;
        Job job;
        Home home;
        GuiSystemConfig system;
        String title;
        String sidebarColor;
        String sidebarTextColor;
        String sidebarTextActiveColor;
        String instanceNameLabelColor;
        String instanceNameLabelTextColor;
        String titleLink;
        String helpLink;
        String helpLinkName;
        Boolean workflowGraph;
        Boolean realJobTree;
        String logoSmall;
        Integer matchedNodesMaxCount;
        Keystorage keystorage;
        Activity activity;

        @Data
        public static class GuiSystemConfig{
            AclList aclList;
        }
        @Data
        public static class AclList{
            Boolean pagingEnabled;
            int pagingMax;
        }
        @Data
        public static class Home {
            ProjectList projectList;
        }
        @Data
        public static class ProjectList {
            int detailBatchMax;
            boolean summaryRefresh;
            int summaryRefreshDelay;
            int detailBatchDelay;
            boolean pagingEnabled;
            int pagingMax;
        }
        @Data
        public static class Job {
            Description description;

        }
        @Data
        public static class Description {
            Boolean disableHTML;
        }
        @Data
        public static class Execution {
            Tail tail;
            Logs logs;
        }
        @Data
        public static class Logs {
            Compacted compacted;
        }
        @Data
        public static class Compacted {
            Boolean disabled;
        }
        @Data
        public static class Tail {
            Map<String,Integer> lines;
        }

        @Data
        public static class PaginateJobs {
            Boolean enabled;
            Max max;
            @Data
            public static class Max {
                Per per;
                @Data
                public static class Per {
                    Integer page;
                }
            }
        }

        @Data
        public static class StaticUserResources {
            Boolean enabled;
        }
        @Data
        public static class Login {
            String welcome;
            String welcomeHtml;
            String footerMessageHtml;
            String disclaimer;
        }

        @Data
        public static class Keystorage{
            Boolean downloadenabled;
        }

        @Data
        public static class Activity {
            /** Default time filter for the activity/executions page when no filters are active.
             *  Accepted values: 1h, 1d, 1w, 1m. Default: 1m */
            String defaultTimeFilter;
        }
    }

    @Data
    public static class RundeckAjaxConfig {
        String compression;
        ExecutionState executionState;

        @Data
        public static class ExecutionState {
            Compression compression;
        }
        @Data
        public static class Compression {
            Integer nodeThreshold;
        }
    }

    @Data
    public static class RundeckNotificationConfig {
        Long threadTimeOut;
    }

    @Data
    public static class ScmConfig {
        ScmStartup startup;
        /**
         * Git remote URL controls ({@code rundeck.scm.git.*}).
         * A null field means the control is unset.
         */
        ScmGit git;
    }

    /**
     * Git SCM remote URL controls bound from {@code rundeck.scm.git.*}.
     * Blank or null values stay unset so framework.properties can still apply.
     */
    @Data
    public static class ScmGit {
        /**
         * Comma-separated URL schemes. Blank means every scheme is allowed.
         */
        String allowedSchemes;
        /**
         * When true, Git hosts that resolve to an internal address are rejected.
         * Null means unset.
         */
        Boolean blockInternalAddresses;
    }

    @Data
    public static class ScmStartup{
        boolean initDeferred;
    }

    @Data
    public static class ScmLoader {
        Long delay;
        Long interval;
        Init init;

        @Data
        public static class Init {
            Long retry;
            Long delay;
        }
    }

    /**
     * This is a configuration proxy for Spring boot health indicator configurations.
     * Configuration parameters here are used to manually configure Spring Boot Health endpoints.
     */
    @Data
    public static class RundeckHealthIndicatorConfig {
        // The validation SQL Query to check if the database is still in good status
        // This is a parameter necessary to configure Spring DataSourceHealthIndicator bean.
        String databaseValidationQuery;
    }

    public static final Map<String,String> DEPRECATED_PROPS = ImmutableMap.of(
            "feature.enhancedNodes.enabled","feature.enhanced-nodes.enabled",
            "feature.enableAll","feature.*.enabled"
    );

    @Data
    public static class RundeckAwsgateway {
        String url;
    }

    @Data
    public static class RundeckExecutionCleanupConfig {
        Integer defaultExecutionDaysToKeep;
        Integer defaultExecutionMinimumToKeep;
        Integer defaultExecutionMaximumDeletionSize;
        String defaultExecutionCleanupScheduleCron;
    }

}
